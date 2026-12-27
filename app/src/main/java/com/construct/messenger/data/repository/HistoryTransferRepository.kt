package com.construct.messenger.data.repository

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.construct.messenger.calls.CallTranscript
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.CoreMessageStore
import com.construct.messenger.data.local.HistoryPinStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.LocalStores
import com.construct.messenger.data.local.TransferredMedia
import com.construct.messenger.data.local.refreshChatPreview
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.history.HistoryInput
import com.construct.messenger.history.HistoryOutput
import com.construct.messenger.history.HistoryTargetException
import com.construct.messenger.history.HistoryTransferFailure
import com.construct.messenger.history.historyAccountBytes
import com.construct.messenger.history.historyFailureOf
import com.construct.messenger.history.run
import com.construct.messenger.media.OwnOriginals
import com.construct.messenger.security.PeerDeviceVetting
import com.construct.messenger.service.MediaPreviewText
import com.construct.messenger.service.SessionManager
import com.construct.messenger.service.SessionManager.PeerBundle
import com.construct.messenger.service.of
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileNotFoundException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.construct_core.HistoryContents
import uniffi.construct_core.HistoryExportSummary
import uniffi.construct_core.HistoryImportSummary
import uniffi.construct_core.HistoryMediaElsewhere
import uniffi.construct_core.HistoryPin
import uniffi.construct_core.HistoryTarget

sealed interface HistoryTransferState {
    data object Idle : HistoryTransferState

    /** [mediaBytes] is 0 until the transfer says how much it carries. */
    data class Running(
        val sending: Boolean,
        val messages: Long = 0,
        val mediaBytesDone: Long = 0,
        val mediaBytes: Long = 0,
    ) : HistoryTransferState

    /** The file is written. [unsent]: our messages nobody has yet; they stay here and go from here. */
    data class Sent(val messages: Long, val media: Long, val unsent: Long, val mediaMissing: Long) : HistoryTransferState

    /** [messages] were not here before; [kept] were. */
    data class Received(val messages: Long, val kept: Long, val media: Long, val mediaLeftOut: Long) : HistoryTransferState

    /** [partly]: some of the history is here already, and the same file again adds the rest. */
    data class Failed(val sending: Boolean, val failure: HistoryTransferFailure, val partly: Boolean = false) : HistoryTransferState
}

/**
 * The account's history from one of its devices to another, as a file (vault
 * `client/android/ANDROID_HISTORY_TRANSFER.md`). One transfer at a time, in the app's scope: it goes
 * on when the screen that started it is gone.
 */
interface HistoryTransferRepository {
    val state: StateFlow<HistoryTransferState>

    /** Writes the whole history to [place], for [deviceId] alone to open. */
    fun send(deviceId: String, place: Uri)

    /** Adds what the file at [place] carries to this device. The file is left where it is. */
    fun receive(place: Uri)

    /** Stops the transfer; a file being written is deleted, and what was received stays. */
    fun cancel()

    /** The outcome was seen. */
    fun dismiss()
}

/** The directory's answer about [deviceId], as the core's export takes it. */
internal fun historyTarget(deviceId: String, bundles: List<PeerBundle>, pin: HistoryPin): HistoryTarget {
    val device = bundles.firstOrNull { it.deviceId == deviceId } ?: throw HistoryTargetException(HistoryTransferFailure.DEVICE_GONE)
    val b = device.bundle
    val signature = b.kyberPreKeyHybridSignature
    val public = b.kyberPreKeyPublic
    val id = b.kyberPreKeyId
    val createdAt = b.kyberPreKeyCreatedAt
    if (signature == null || public == null || id == null || createdAt == null || PeerDeviceVetting.subjectKeys(device) == null) {
        throw HistoryTargetException(HistoryTransferFailure.DEVICE_NOT_READY)
    }
    return HistoryTarget(
        deviceId = deviceId,
        account = PeerDeviceVetting.offered(bundles),
        // The directory's word is enough to receive on, never to send the whole history on.
        pin = if (pin is HistoryPin.Fingerprint) pin else HistoryPin.Absent,
        kyberPrekeyId = id,
        kyberPrekeyPublic = public,
        kyberPrekeyCreatedAt = createdAt,
        kyberPrekeyHybridSignature = signature,
    )
}

@Singleton
class HistoryTransferRepositoryImpl internal constructor(
    private val context: Context,
    private val stores: LocalStores,
    private val crypto: CryptoManager,
    private val keystore: KeystoreManager,
    private val sessions: SessionManager,
    private val pins: HistoryPinStore,
    private val originals: OwnOriginals,
    private val transferred: TransferredMedia,
    private val previews: MediaPreviewText,
    private val scope: CoroutineScope,
) : HistoryTransferRepository {
    @Inject constructor(
        @ApplicationContext context: Context,
        stores: LocalStores,
        crypto: CryptoManager,
        keystore: KeystoreManager,
        sessions: SessionManager,
        pins: HistoryPinStore,
        originals: OwnOriginals,
        transferred: TransferredMedia,
        previews: MediaPreviewText,
    ) : this(context, stores, crypto, keystore, sessions, pins, originals, transferred, previews, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    private val downloads = File(context.filesDir, StorageRepository.MEDIA_DIR)
    private val resolver: ContentResolver get() = context.contentResolver
    private val current = MutableStateFlow<HistoryTransferState>(HistoryTransferState.Idle)
    override val state: StateFlow<HistoryTransferState> = current.asStateFlow()
    private var job: Job? = null

    override fun send(deviceId: String, place: Uri) = start(sending = true) {
        try {
            val sent = writeTo(deviceId, place)
            Log.i(TAG, "history file for ${deviceId.take(8)}…: ${sent.told()}")
            current.value = HistoryTransferState.Sent(
                messages = sent.messages.toLong(),
                media = sent.media.toLong(),
                unsent = sent.messagesUnsent.toLong(),
                mediaMissing = (sent.mediaMissing + sent.mediaTooLarge).toLong(),
            )
        } catch (e: Exception) {
            // Half a file opens nowhere, and looks like a whole one in the person's folder.
            withContext(NonCancellable) { runCatching { DocumentsContract.deleteDocument(resolver, place) } }
            throw e
        }
    }

    override fun receive(place: Uri) = start(sending = false) {
        val got = readFrom(place)
        current.value = HistoryTransferState.Received(
            messages = got.messagesAdded.toLong(),
            kept = got.messagesKept.toLong(),
            media = got.mediaAdded.toLong(),
            mediaLeftOut = got.mediaRefused.toLong(),
        )
    }

    override fun cancel() {
        job?.cancel()
    }

    override fun dismiss() {
        if (current.value !is HistoryTransferState.Running) current.value = HistoryTransferState.Idle
    }

    @Synchronized
    private fun start(sending: Boolean, transfer: suspend () -> Unit) {
        if (job?.isActive == true) return
        current.value = HistoryTransferState.Running(sending)
        job = scope.launch {
            try {
                transfer()
            } catch (e: CancellationException) {
                Log.i(TAG, "history transfer cancelled, sending=$sending")
                current.value = HistoryTransferState.Idle
                throw e
            } catch (e: Exception) {
                val failure = historyFailureOf(e, sending)
                Log.e(TAG, "history transfer stopped, sending=$sending: $failure", e)
                val partly = (current.value as? HistoryTransferState.Running)?.let { !sending && it.messages > 0 } ?: false
                current.value = HistoryTransferState.Failed(sending, failure, partly)
            }
        }
    }

    private fun account(): String =
        keystore.getUserId() ?: throw HistoryTargetException(HistoryTransferFailure.THIS_DEVICE_NOT_READY)

    private suspend fun writeTo(deviceId: String, place: Uri): HistoryExportSummary {
        val account = account()
        val target = historyTarget(deviceId, sessions.discoverOwnDeviceBundles(account), pins.current())
        val export = stores.withKey { backing, key ->
            crypto.historyExport(
                store = backing.core,
                account = historyAccountBytes(account),
                toFile = true,
                contents = HistoryContents.ALL,
                target = target,
                mediaKey = key,
                downloads = downloads.path,
                elsewhere = onlyOriginals(),
            )
        } ?: throw HistoryTargetException(HistoryTransferFailure.THIS_DEVICE_NOT_READY)
        return export.use {
            // "wt": a place that held a longer file must not keep its end.
            val file = resolver.openOutputStream(place, "wt") ?: throw FileNotFoundException("the place does not open")
            file.buffered(BUFFER).use { out ->
                it.run(output = HistoryOutput(out::write), media = originals::read) { sent ->
                    current.value = HistoryTransferState.Running(
                        sending = true,
                        messages = sent.messages.toLong(),
                        mediaBytesDone = sent.mediaBytesSent.toLong(),
                        mediaBytes = sent.mediaBytesTotal.toLong(),
                    )
                }
            }
        }
    }

    /** Files we sent whose own copy was dropped: only [OwnOriginals] reads them (TODO 154). */
    private fun onlyOriginals(): List<HistoryMediaElsewhere> = originals.sizes()
        .filterKeys { id ->
            val name = MediaRepositoryImpl.fileName(id)
            name != null && !File(downloads, name).exists() && transferred.file(id) == null
        }
        .map { (id, size) -> HistoryMediaElsewhere(id, size.toULong()) }

    private suspend fun readFrom(place: Uri): HistoryImportSummary {
        val account = account()
        val pin = pins.current()
        val import = stores.withKey { backing, key ->
            crypto.historyImport(
                store = backing.core,
                account = historyAccountBytes(account),
                fromFile = true,
                pin = pin,
                mediaKey = key,
                downloads = downloads.path,
                nowMs = System.currentTimeMillis(),
            )
        } ?: throw HistoryTargetException(HistoryTransferFailure.THIS_DEVICE_NOT_READY)
        return import.use {
            try {
                val file = resolver.openInputStream(place) ?: throw FileNotFoundException("the file does not open")
                val got = file.use { input ->
                    it.run(
                        input = HistoryInput { max -> ByteArray(max).let { b -> input.read(b).let { n -> if (n < 0) null else b.copyOf(n) } } },
                        account = { PeerDeviceVetting.offered(sessions.discoverOwnDeviceBundles(account)) },
                    ) { so ->
                        current.value = HistoryTransferState.Running(
                            sending = false,
                            messages = (so.messagesAdded + so.messagesKept).toLong(),
                            mediaBytesDone = so.mediaBytesReceived.toLong(),
                            mediaBytes = so.mediaBytesTotal.toLong(),
                        )
                    }
                }
                got.senderFingerprint?.let { sender -> pins.settle(sender) }
                Log.i(TAG, "history received: ${got.told()}")
                got
            } finally {
                // On a stopped import too: what it wrote is in the chats.
                withContext(NonCancellable) { settleChats(it.summary().chats) }
            }
        }
    }

    /** What the import leaves to the app: the words of the calls, the chats' lines, the media index. */
    private suspend fun settleChats(chatIds: List<String>) {
        if (chatIds.isEmpty()) return
        val backing = stores.backing()
        val messages = backing.messages
        (messages as? CoreMessageStore)?.nameCalls(chatIds) { context.getString(CallTranscript.labelRes(it.incoming, it.status)) }
        for (chatId in chatIds) messages.refreshChatPreview(backing.chats, chatId, previews::of)
        (messages as? CoreMessageStore)?.indexUnindexedMedia()
    }

    private fun HistoryExportSummary.told() =
        "$messages messages, $reactions reactions, $calls calls, $media files ($mediaBytesSent B); " +
            "left: $messagesUnsent unsent, $messagesUnreadable unreadable, $rowsInvalid invalid, $mediaMissing files missing, $mediaTooLarge too large"

    private fun HistoryImportSummary.told() =
        "$messagesAdded new messages, $messagesKept held, $reactionsAdded reactions ($reactionsMissingMessage without a message), " +
            "$callsAdded calls, $mediaAdded files ($mediaKept held, $mediaRefused refused, $mediaBytesReceived B), $recordsSkipped records skipped"

    private companion object {
        const val TAG = "HistoryTransfer"
        const val BUFFER = 1 shl 16
    }
}
