package com.construct.messenger.recovery

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.construct.messenger.R
import com.construct.messenger.diagnostics.Log
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** What came of saving the phrase to the place the person chose. */
enum class PhraseFileResult {
    /** Written, and read back byte for byte. */
    SAVED,
    /** The place is this phone's own storage: nothing was written there. */
    ON_THIS_PHONE,
    /** Not written, or it did not read back the same. */
    FAILED,
}

/** The account a phrase opens, as the restore screen asks for it. */
data class PhraseAccount(val id: String, val username: String?) {
    /** The username when there is one; it is optional, and without it only the id finds the account. */
    val identifier: String get() = username ?: id
}

/** Puts the phrase into a file. An interface so the flow runs in JVM tests. */
interface RecoveryPhraseFiles {
    suspend fun save(words: List<String>, account: PhraseAccount, to: Uri): PhraseFileResult
}

/**
 * The copy of the recovery phrase that goes into a file the person puts where they choose
 * (`decisions/recovery-key-backup-is-deferred-not-skipped.md` §6). **Canon:** iOS
 * `RecoveryPhraseFile`.
 *
 * Plain text, on purpose: it must open years later, on any device, without this app. The words
 * stand on one line of their own, so the line pastes whole into the restore screen.
 */
object RecoveryPhraseFile {
    const val NAME = "konstruct-recovery-key.txt"
    const val MIME = "text/plain"

    fun text(
        words: List<String>,
        account: PhraseAccount,
        heading: String,
        usernameLabel: String,
        idLabel: String,
        how: String,
        warning: String,
    ): String = buildList {
        add(heading)
        add("")
        add(words.joinToString(" "))
        add("")
        account.username?.let { add("$usernameLabel: $it") }
        add("$idLabel: ${account.id}")
        add("")
        add(how)
        add(warning)
        add("")
    }.joinToString("\n")

    /**
     * Whether a document the system picker returned lies on the phone itself: the copy would go
     * with the phone it is meant to outlive (a tester lost an account so, 2026-12-24). A memory
     * card or a USB drive is another volume of the same provider, and passes. A provider we do not
     * know passes too: the screen after it says what to do if the file is here. iOS cannot tell
     * the places apart and only says it.
     */
    fun isOnThisPhone(authority: String?, documentId: String?): Boolean = when (authority) {
        "com.android.providers.downloads.documents", "com.android.providers.media.documents" -> true
        "com.android.externalstorage.documents" ->
            documentId?.substringBefore(':') in setOf(null, "primary", "home")
        else -> false
    }
}

class SystemRecoveryPhraseFiles @Inject constructor(
    @ApplicationContext private val context: Context,
) : RecoveryPhraseFiles {
    override suspend fun save(words: List<String>, account: PhraseAccount, to: Uri): PhraseFileResult =
        // A cloud's provider may take its time to answer.
        withContext(Dispatchers.IO) { saveNow(words, account, to) }

    private fun saveNow(words: List<String>, account: PhraseAccount, to: Uri): PhraseFileResult {
        val documentId = runCatching { DocumentsContract.getDocumentId(to) }.getOrNull()
        if (RecoveryPhraseFile.isOnThisPhone(to.authority, documentId)) {
            discard(to)
            return PhraseFileResult.ON_THIS_PHONE
        }
        val bytes = RecoveryPhraseFile.text(
            words = words,
            account = account,
            heading = context.getString(R.string.recovery_file_heading),
            usernameLabel = context.getString(R.string.profile_username),
            idLabel = context.getString(R.string.recovery_account_id),
            how = context.getString(R.string.recovery_file_how),
            warning = context.getString(R.string.recovery_file_warning),
        ).encodeToByteArray()
        val readBack = try {
            context.contentResolver.openOutputStream(to, "wt")?.use { it.write(bytes) }
            context.contentResolver.openInputStream(to)?.use { it.readBytes() }
        } catch (e: Exception) {
            // The kind only: a provider's message can name the file's place.
            Log.w(TAG, "recovery phrase file: ${e.javaClass.simpleName}")
            null
        }
        if (readBack == null || !readBack.contentEquals(bytes)) return PhraseFileResult.FAILED
        return PhraseFileResult.SAVED
    }

    /** The picker has made an empty document already; it holds nothing and is not left behind. */
    private fun discard(uri: Uri) {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
    }

    private companion object {
        const val TAG = "Recovery"
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class RecoveryPhraseFilesModule {
    @Binds
    abstract fun bindFiles(files: SystemRecoveryPhraseFiles): RecoveryPhraseFiles
}
