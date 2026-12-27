package com.construct.messenger.data.repository

import android.content.Context
import com.construct.messenger.data.api.MediaService
import com.construct.messenger.data.model.MediaItem
import com.construct.messenger.media.OwnOriginals
import com.construct.messenger.transport.TransportRouter
import io.grpc.Status
import io.grpc.StatusException
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import uniffi.construct_core.RouteState

/** A photo a dropped connection cost is asked for again. Each test names its mutation. */
class MediaTransferRetryTest {
    @get:Rule val folder = TemporaryFolder()

    private val service: MediaService = mock()
    private val route = MutableStateFlow<RouteState>(DIRECT)
    private val router: TransportRouter = mock { on { route } doReturn route }
    private lateinit var media: MediaRepositoryImpl

    @Before
    fun setUp() {
        val context: Context = mock {
            on { filesDir } doReturn folder.newFolder("files")
            on { cacheDir } doReturn folder.newFolder("cache")
            on { packageName } doReturn "test"
        }
        media = MediaRepositoryImpl(context, service, mock(), mock<OwnOriginals>(), mock(), router)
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

    /**
     * VEIL is coming up because the direct path froze the first try: the next one waits for the
     * outcome, or it goes on the direct path again and freezes for 35 s (vault todo 443).
     */
    @Test(timeout = 30_000)
    fun theNextTryWaitsForVeilThatIsComingUp() = runBlocking {
        media.stage(LOCAL, byteArrayOf(9))
        var tries = 0
        wheneverBlocking { service.upload(any(), any(), any()) }.thenAnswer {
            if (++tries == 1) { route.value = RouteState.VeilProbing; throw gone(Status.Code.UNAVAILABLE) }
            MediaService.Uploaded(ID, "")
        }
        val sent = async(Dispatchers.IO) { media.upload(LOCAL, byteArrayOf(1)) }
        delay(300)
        assertEquals("went out while VEIL was coming up", 1, tries)
        // It did not come up: the direct path is what there is.
        route.value = DIRECT
        withTimeout(5_000) { sent.await() }
        assertEquals(2, tries)
    }

    /** A download that begins then waits as well. */
    @Test(timeout = 30_000)
    fun aDownloadWaitsForVeilThatIsComingUp() = runBlocking {
        route.value = RouteState.VeilProbing
        wheneverBlocking { service.download(any(), any()) }.thenReturn(byteArrayOf(1))
        val fetched = async(Dispatchers.IO) { media.prefetch(item) }
        delay(300)
        verifyBlocking(service, times(0)) { download(any(), any()) }
        route.value = DIRECT
        withTimeout(5_000) { fetched.await() }
    }

    private companion object {
        const val ID = "0b1f3f6e-0000-4000-8000-000000000001"
        const val LOCAL = "local-1"
        val DIRECT = RouteState.Direct(0u, 0u)
    }
}
