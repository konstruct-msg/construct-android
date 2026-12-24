package com.construct.messenger.recovery

import android.net.Uri
import com.construct.messenger.R
import com.construct.messenger.data.repository.AccountRepository
import com.construct.messenger.test.MainDispatcherRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

/**
 * The phrase saved to a file. **Canon:** iOS `RecoveryPhraseFileTests`. The phrase leaves the
 * device on the strength of a saved file, so only one that read back whole, and does not lie on
 * this phone, stands in for the quiz. Each test names the mutation that reddens it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecoveryPhraseFileTest {
    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val words = List(12) { "word$it" }
    private val id = "0b9f3c1e-1111-4222-8333-444455556666"

    private fun lines(username: String?) = RecoveryPhraseFile.text(
        words, PhraseAccount(id, username), "heading", "Username", "Account ID", "how", "warning",
    ).lines()

    /** Mutation: one word per line — the line no longer pastes whole into the restore screen. */
    @Test
    fun theWordsStandAloneOnOneLine() {
        assertTrue(words.joinToString(" ") in lines(null))
    }

    /** Mutation: leave the id out — an account without a username cannot be found by its file. */
    @Test
    fun theFileNamesTheAccount() {
        assertTrue("Account ID: $id" in lines(null))
        assertTrue("Account ID: $id" in lines("mira"))
        assertTrue("Username: mira" in lines("mira"))
        assertFalse("no empty username line", lines(null).any { it.startsWith("Username") })
        assertEquals("mira", PhraseAccount(id, "mira").identifier)
        assertEquals(id, PhraseAccount(id, null).identifier)
    }

    /** Mutation: answer false for any of them — the copy lies on the phone it must outlive. */
    @Test
    fun thePhonesOwnStorageIsNotAPlaceForTheCopy() {
        assertTrue(RecoveryPhraseFile.isOnThisPhone("com.android.providers.downloads.documents", "msf:12"))
        assertTrue(RecoveryPhraseFile.isOnThisPhone("com.android.providers.media.documents", "document:9"))
        assertTrue(RecoveryPhraseFile.isOnThisPhone("com.android.externalstorage.documents", "primary:Documents/a.txt"))
        assertTrue(RecoveryPhraseFile.isOnThisPhone("com.android.externalstorage.documents", "home:a.txt"))
    }

    /** Mutation: refuse the whole external storage provider — a USB drive is turned away. */
    @Test
    fun aCloudAndADriveArePlacesForTheCopy() {
        assertFalse(RecoveryPhraseFile.isOnThisPhone("com.google.android.apps.docs.storage", "acc=1;doc=2"))
        assertFalse(RecoveryPhraseFile.isOnThisPhone("com.android.externalstorage.documents", "1A2B-3C4D:a.txt"))
    }

    private val vault = mock<RecoveryPhraseVault> {
        on { held(id) } doReturn HeldPhrase.HELD
        on { open(org.mockito.kotlin.any(), org.mockito.kotlin.any()) } doReturn words.joinToString(" ")
    }

    private fun showingWords(result: PhraseFileResult): RecoveryViewModel {
        val repository = mock<RecoveryRepository> {
            on { hasOwnAddress() } doReturn true
            on { userId() } doReturn id
        }
        val files = object : RecoveryPhraseFiles {
            override suspend fun save(words: List<String>, account: PhraseAccount, to: Uri) = result
        }
        return RecoveryViewModel(repository, vault, mock(), files, mock<AccountRepository>()).also {
            it.openHeld(mock())
        }
    }

    /** Mutation: go on to FileSaved whatever came back — the phrase is dropped for a bad copy. */
    @Test
    fun aFileThatIsNotACopyKeepsTheWordsOnScreen() = runTest {
        mapOf(
            PhraseFileResult.FAILED to R.string.recovery_file_unreadable,
            PhraseFileResult.ON_THIS_PHONE to R.string.recovery_file_on_this_phone,
        ).forEach { (result, message) ->
            val vm = showingWords(result)
            vm.saveFile(mock())
            advanceUntilIdle()
            assertEquals(RecoveryStage.ShowWords(words, backup = true), vm.uiState.value.stage)
            assertEquals(message, vm.uiState.value.errorRes)
        }
        verify(vault, never()).forgetHeld()
    }

    /** Mutation: forget the phrase when the file is saved, before the person says it is elsewhere. */
    @Test
    fun theFileIsTheCopyOnceThePersonSaysItIsNotOnlyHere() = runTest {
        val vm = showingWords(PhraseFileResult.SAVED)
        vm.confirmFileCopy()
        assertEquals("nothing saved yet", RecoveryStage.ShowWords(words, backup = true), vm.uiState.value.stage)
        vm.saveFile(mock())
        advanceUntilIdle()
        assertEquals(RecoveryStage.FileSaved(words, backup = true), vm.uiState.value.stage)
        verify(vault, never()).forgetHeld()

        vm.confirmFileCopy()
        verify(vault).forgetHeld()
        assertEquals(RecoveryStage.Ready, vm.uiState.value.stage)
    }

    /** Mutation: back leads to Ready, or forgets the words. */
    @Test
    fun backFromTheSavedFileShowsTheWords() = runTest {
        val vm = showingWords(PhraseFileResult.SAVED)
        vm.saveFile(mock())
        advanceUntilIdle()
        vm.showWordsAgain()
        assertEquals(RecoveryStage.ShowWords(words, backup = true), vm.uiState.value.stage)
    }
}
