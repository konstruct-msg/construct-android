package com.construct.messenger.data.repository

import android.content.Context
import com.construct.messenger.data.api.MediaService
import com.construct.messenger.data.model.MediaItem
import com.construct.messenger.media.OwnOriginals
import io.grpc.Status
import io.grpc.StatusException
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.wheneverBlocking
import org.mockito.kotlin.verifyBlocking

/** A photo a dropped connection cost is asked for again. Each test names its mutation. */
class MediaTransferRetryTest {
    @get:Rule val folder = TemporaryFolder()

    private val service: MediaService = mock()
    private lateinit var media: MediaRepositoryImpl

    @Before
    fun setUp() {
        val context: Context = mock {
            on { filesDir } doReturn folder.newFolder("files")
            on { cacheDir } doReturn folder.newFolder("cache")
            on { packageName } doReturn "test"
        }
        media = MediaRepositoryImpl(context, service, mock(), mock<OwnOriginals>())
        whenever(service.downloadLink()).thenReturn("IDLE")
        whenever(service.uploadLink()).thenReturn("IDLE")
        media.downloadRetryMs = listOf(1, 1, 1)
        media.uploadRetryMs = listOf(1, 1)
    }

    private val item: MediaItem = mock { on { mediaId } doReturn ID }
    private fun gone(code: Status.Code) = StatusException(Status.fromCode(code))

    /**
     * Until 2026-12-10 a download was tried once: one dropped connection, and the bubble said
     * "Failed to load". Mutation: call `mediaService.download` outside `carried` — this reddens.
     */
    @Test
    fun aDownloadTheNetworkCutIsTriedAgain() = runBlocking {
        val answers = ArrayDeque(listOf<Any>(gone(Status.Code.UNAVAILABLE), gone(Status.Code.DEADLINE_EXCEEDED), byteArrayOf(1, 2, 3)))
        wheneverBlocking { service.download(any(), any()) }.thenAnswer { answers.removeFirst().let { if (it is Throwable) throw it else it } }
        media.prefetch(item)
        assertEquals(0, answers.size)
        assertEquals(3L, File(folder.root, "files/${StorageRepository.MEDIA_DIR}/$ID").length())
    }

    /** Not without end. Mutation: `attempt > delays.size` — a fifth call reddens this. */
    @Test
    fun aDownloadGivesUpAfterItsTries() = runBlocking {
        wheneverBlocking { service.download(any(), any()) }.thenAnswer { throw gone(Status.Code.UNAVAILABLE) }
        val failure = runCatching { media.prefetch(item) }.exceptionOrNull()
        assertTrue("$failure", failure is StatusException)
        verifyBlocking(service, times(4)) { download(any(), any()) }
    }

    /** An answer is not a dropped connection. Mutation: retry whatever the status — this reddens. */
    @Test
    fun aRefusalIsNotTriedAgain() = runBlocking {
        wheneverBlocking { service.download(any(), any()) }.thenAnswer { throw gone(Status.Code.PERMISSION_DENIED) }
        runCatching { media.prefetch(item) }
        verifyBlocking(service, times(1)) { download(any(), any()) }
    }

    /** The store no longer has it: said once, remembered. Mutation: as above. */
    @Test
    fun whatIsGoneIsNotAskedForAgain() = runBlocking {
        wheneverBlocking { service.download(any(), any()) }.thenAnswer { throw MediaService.NotFound(ID) }
        repeat(2) { assertTrue(runCatching { media.prefetch(item) }.exceptionOrNull() is MediaUnavailable) }
        verifyBlocking(service, times(1)) { download(any(), any()) }
    }

    /** Uploads keep theirs. Mutation: hand `carried` no delays for an upload — this reddens. */
    @Test
    fun anUploadTheNetworkCutIsTriedAgain() = runBlocking {
        media.stage(LOCAL, byteArrayOf(9))
        val answers = ArrayDeque(listOf<Any>(gone(Status.Code.UNAVAILABLE), MediaService.Uploaded(ID, "")))
        wheneverBlocking { service.upload(any(), any(), any()) }.thenAnswer { answers.removeFirst().let { if (it is Throwable) throw it else it } }
        assertEquals(ID, media.upload(LOCAL, byteArrayOf(1)).mediaId)
        assertTrue(File(folder.root, "files/${StorageRepository.MEDIA_DIR}/$ID").exists())
    }

    private companion object {
        const val ID = "0b1f3f6e-0000-4000-8000-000000000001"
        const val LOCAL = "local-1"
    }
}
