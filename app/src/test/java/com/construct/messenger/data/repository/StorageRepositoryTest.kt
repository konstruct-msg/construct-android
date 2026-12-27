package com.construct.messenger.data.repository

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.construct.messenger.data.local.NoteStore
import com.construct.messenger.data.local.TransferredMedia
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The media store's bounds on real files: what goes, and what is never touched. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class StorageRepositoryTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val dir = File(context.filesDir, StorageRepository.MEDIA_DIR)
    // Real time: setLimit and setKeepDays sweep against the clock.
    private val now = System.currentTimeMillis()
    private val held = mutableSetOf<String>()
    private var storeAnswers = true
    private val notes = mock<NoteStore>().also { store ->
        store.stub {
            onBlocking { heldMediaIds() } doSuspendableAnswer { if (storeAnswers) held else error("closed") }
        }
    }
    private lateinit var repo: StorageRepository
    private val broughtDir = File(context.noBackupFilesDir, "media")
    private val transferred = TransferredMedia(File(context.noBackupFilesDir, "construct.db"), mock(), dir)

    @Before
    fun setUp() {
        dir.deleteRecursively()
        dir.mkdirs()
        broughtDir.deleteRecursively()
        broughtDir.mkdirs()
        context.getSharedPreferences("storage_prefs", 0).edit().clear().commit()
        repo = StorageRepository(context, notes, transferred)
    }

    private fun file(name: String, bytes: Int, daysAgo: Long) = File(dir, name).apply {
        writeBytes(ByteArray(bytes))
        setLastModified(now - daysAgo * DAY)
    }

    @Test
    fun clearRemovesDownloadsButNotOurUnsentMediaOrPartials() = runTest {
        file("aaaa", 100, 1)
        file("bbbb", 100, 20)
        file("local-1234", 100, 1)
        file("cccc.part", 100, 1)
        assertEquals(200L, repo.cachedBytes())
        assertEquals(200L, repo.clear())
        assertEquals(setOf("local-1234", "cccc.part"), dir.list()!!.toSet())
    }

    @Test
    fun theLimitDeletesOnlyWhatTheStoreMayStillHave() = runTest {
        file("fresh", 400, 1)
        file("week-old", 400, 3)
        file("only-copy", 400, 20)
        repo.setLimit(500)
        repo.evictToQuota(now)
        // Both re-downloadable ones go; the only copy stays though the store is still over.
        assertEquals(setOf("only-copy"), dir.list()!!.toSet())
    }

    @Test
    fun keepForRemovesOlderMediaWhenSet() = runTest {
        file("new", 10, 2)
        file("old", 10, 40)
        repo.evictOld(now)
        assertEquals(2, dir.list()!!.size)
        repo.setKeepDays(30)
        repo.evictOld(now)
        assertEquals(setOf("new"), dir.list()!!.toSet())
    }

    @Test
    fun settingsPersistAndDefaultToIos() {
        assertEquals(StorageRepository.DEFAULT_LIMIT_BYTES, repo.settings.value.limitBytes)
        assertEquals(0, repo.settings.value.keepDays)
        runTest { repo.setLimit(0); repo.setKeepDays(7) }
        val again = StorageRepository(context, notes, transferred)
        assertEquals(0L, again.settings.value.limitBytes)
        assertEquals(7, again.settings.value.keepDays)
        assertFalse(again.settings.value.limitBytes > 0)
        assertTrue(dir.exists())
    }

    /**
     * A note's files are not cache: no way of clearing it takes them, and they are counted apart.
     * Mutation: pass an empty set in `clear`, `evictToQuota` or `evictOld`; drop the lowercasing —
     * each reddens.
     */
    @Test
    fun aNotesFilesAreNotCache() = runTest {
        file("aaaa", 100, 5)
        file("bbbb", 300, 6)
        held += "BBBB"
        assertEquals(100L, repo.cachedBytes())
        assertEquals(300L, repo.notesBytes())
        repo.setKeepDays(1)
        assertEquals(setOf("bbbb"), dir.list()!!.toSet())
        file("aaaa", 100, 1)
        repo.setLimit(10)
        assertEquals(setOf("bbbb"), dir.list()!!.toSet())
        file("aaaa", 100, 1)
        assertEquals(100L, repo.clear())
        assertEquals(setOf("bbbb"), dir.list()!!.toSet())
    }

    /**
     * What a history transfer brought is counted, cleared and aged; the limit does not touch it, as
     * its date is not the server's. A note's stays. Mutations: evict it by the limit; leave it out of
     * `cachedBytes`, `clear` or `evictOld`; count the file still being written — each reddens.
     */
    @Test
    fun transferredMediaIsClearedAndAgedButNotEvicted() = runTest {
        fun brought(name: String, bytes: Int, daysAgo: Long) = File(broughtDir, name).apply {
            writeBytes(ByteArray(bytes))
            setLastModified(now - daysAgo * DAY)
        }
        val (one, two, note) = listOf("a", "b", "c").map { "00000000-0000-4000-8000-00000000000$it" }
        brought(one, 100, 1)
        brought(two, 100, 40)
        brought(note, 50, 40)
        brought(".$one.history-part", 1_000, 1)
        file("aaaa", 10, 1)
        held += note
        assertEquals(210L, repo.cachedBytes())
        assertEquals(50L, repo.notesBytes())
        repo.setLimit(50)
        assertEquals(4, broughtDir.list()!!.size)
        assertEquals(setOf("aaaa"), dir.list()!!.toSet())
        repo.setKeepDays(30)
        assertFalse(File(broughtDir, two).exists())
        assertEquals(110L, repo.clear())
        assertEquals(setOf(note, ".$one.history-part"), broughtDir.list()!!.toSet())
        repo.deleteFiles(listOf(note.uppercase()))
        assertFalse(File(broughtDir, note).exists())
    }

    /** Any file might be a note's. Mutation: read a failure as no notes. */
    @Test
    fun nothingIsDeletedWhileTheStoreDoesNotAnswer() = runTest {
        file("aaaa", 100, 5)
        storeAnswers = false
        repo.setKeepDays(1)
        repo.setLimit(10)
        assertEquals(0L, repo.clear())
        assertEquals(setOf("aaaa"), dir.list()!!.toSet())
    }

    /** Mutation: delete by an id that is not a file name. */
    @Test
    fun deletingFilesTakesThoseOnly() = runTest {
        file("aaaa", 1, 1)
        file("bbbb", 1, 1)
        repo.deleteFiles(listOf("AAAA", "../media/bbbb"))
        assertEquals(setOf("bbbb"), dir.list()!!.toSet())
    }

    private companion object {
        const val DAY = 24L * 60 * 60 * 1000
    }
}
