package com.construct.messenger.data.repository

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.construct.messenger.BuildConfig
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.LocalStores
import com.construct.messenger.data.model.ConfirmedDeviceLink
import dagger.hilt.android.qualifiers.ApplicationContext
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.io.IOException
import java.io.InputStream
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import shared.proto.services.v1.KeyServiceOuterClass.GetPreKeyBundlesRequest
import uniffi.construct_core.HistoryException
import uniffi.construct_core.HistoryFileImportException
import uniffi.construct_core.HistoryFileImportSummary
import uniffi.construct_core.HistoryKnownKeys

/** The QR's pin belongs to this successful link, in memory for the duration of onboarding only. */
internal class HistoryImportLink(val device: ConfirmedDeviceLink, fingerprint: ByteArray) {
    val fingerprint = fingerprint.copyOf()
}

data class HistoryImportCounts(
    val messagesAdded: ULong,
    val messagesKept: ULong,
    val callsAdded: ULong,
    val reactionsAdded: ULong,
    val recordsSkipped: ULong,
)

enum class HistoryImportRefusal { LINK, FILE, SOURCE, INVALID, INCOMPLETE, MEDIA, STORAGE }

sealed interface HistoryImportOutcome {
    data class Complete(val counts: HistoryImportCounts) : HistoryImportOutcome
    data class Failed(val reason: HistoryImportRefusal, val committed: HistoryImportCounts? = null) : HistoryImportOutcome
}

/** The selected file and public directory keys go to the core; only it parses and writes records. */
class HistoryImportRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val stores: LocalStores,
    private val crypto: CryptoManager,
    private val keys: KeystoreManager,
    private val grpc: GrpcClient,
) {
    val enabled: Boolean get() = BuildConfig.HISTORY_FLOW_A_STAND

    internal suspend fun importDocument(link: HistoryImportLink, uri: Uri): HistoryImportOutcome = importFrom(link) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) throw IOException("not a document URI")
        context.contentResolver.openInputStream(uri) ?: throw IOException("cannot open document")
    }

    internal suspend fun importFrom(link: HistoryImportLink, source: () -> InputStream): HistoryImportOutcome =
        withContext(Dispatchers.IO) {
            val (account, device) = link.device
            if (!enabled || keys.getUserId() != account || keys.getDeviceId() != device) {
                return@withContext HistoryImportOutcome.Failed(HistoryImportRefusal.LINK)
            }
            try {
                val store = stores.openStoreForImport()
                crypto.openHistoryImport(store, historyAccountBytes(account), device, link.fingerprint).use { reader ->
                    try {
                        val summary = source().buffered().use { input ->
                            readTranscript(input, reader) { sender -> ownSourceKeys(account, sender) }
                        }
                        HistoryImportOutcome.Complete(summary.counts())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        HistoryImportOutcome.Failed(refusal(e), reader.summary().counts())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                HistoryImportOutcome.Failed(refusal(e))
            }
        }

    private suspend fun ownSourceKeys(account: String, sender: String): HistoryKnownKeys {
        // One lookup of our own account, with no OTPK consumption or registry writes. The server
        // sees the account lookup, not which source the selected file named or which pin we hold.
        val answer = grpc.sealedKey.getPreKeyBundles(
            GetPreKeyBundlesRequest.newBuilder().setUserId(account).setConsumeOneTimePrekey(false).build(),
        )
        val bundle = answer.bundlesList.singleOrNull { it.deviceId == sender }?.bundle ?: throw HistorySourceUnavailable()
        return HistoryKnownKeys(bundle.identityKey.toByteArray(), bundle.hybridIdentityKey.toByteArray())
    }
}

private class HistorySourceUnavailable : Exception()

private fun HistoryFileImportSummary.counts() = HistoryImportCounts(
    messagesAdded, messagesKept, callsAdded, reactionsAdded, recordsSkipped + reactionsMissingMessage,
)

internal fun refusal(error: Exception): HistoryImportRefusal = when (error) {
    is HistoryFileImportException.Protocol -> when (error.reason) {
        is HistoryException.QrPinAbsent,
        is HistoryException.QrPinMismatch,
        is HistoryException.IdentityMismatch,
        is HistoryException.UserMismatch,
        -> HistoryImportRefusal.LINK
        is HistoryException.Truncated -> HistoryImportRefusal.INCOMPLETE
        else -> HistoryImportRefusal.INVALID
    }
    is HistoryFileImportException.MediaUnsupported -> HistoryImportRefusal.MEDIA
    is HistoryFileImportException.UnsupportedRecord -> HistoryImportRefusal.INVALID
    is HistorySourceUnavailable, is StatusException, is StatusRuntimeException -> HistoryImportRefusal.SOURCE
    is SecurityException, is IOException -> HistoryImportRefusal.FILE
    else -> HistoryImportRefusal.STORAGE
}
