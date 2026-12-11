package com.construct.messenger.share

import android.content.Context
import com.construct.messenger.crypto.CryptoManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.construct.messenger.media.PickedFiles
import com.construct.messenger.media.refusingOutOfMemory
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.app.Application
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

/**
 * What "Share" accepts is what a chat's file picker accepts: the core's own limit. It used to be
 * `minOf(byteLimit, maxMemory() / 8)`, so a 70 MB video from the gallery was refused as "over the
 * safe import size" on an OnePlus while the same file from the chat's picker went through
 * (2026-12-11). Mutation: put the heap back into the budget — this reddens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class IncomingShareBudgetTest {
    @get:Rule val folder = TemporaryFolder()

    private val limit = 100_000_000L

    @Test
    fun theBudgetIsTheCoresLimitNotThePhonesHeap() {
        val crypto: CryptoManager = mock { on { incomingSourceByteLimit } doReturn limit }
        val context: Context = mock { on { noBackupFilesDir } doReturn folder.newFolder("no-backup") }
        val files = IncomingShareFiles(context, crypto)
        assertEquals(limit, files.importBudget)
    }

    /**
     * A phone that cannot hold the file refuses it the same way a file over the limit is refused,
     * instead of dying: the share path catches `Exception`, and `OutOfMemoryError` is not one.
     * Mutation: let the error through — this reddens.
     */
    @Test
    fun notEnoughMemoryIsARefusalNotACrash() {
        val failure = runCatching {
            refusingOutOfMemory(70L * 1024 * 1024) { throw OutOfMemoryError("heap") }
        }.exceptionOrNull()
        assertTrue("$failure", failure is PickedFiles.TooLarge)
        assertEquals(70L * 1024 * 1024, (failure as PickedFiles.TooLarge).bytes)
    }

    @Test
    fun whatFitsIsHandedBack() {
        assertEquals("ok", refusingOutOfMemory(1) { "ok" })
    }

    /**
     * Opening a shared file holds the plaintext while the sender reads it — one more copy than the
     * import. Without room for it, the person gets the same refusal at "send" instead of a crash
     * that leaves the draft behind. Mutation: unwrap `openIncomingSource` — this reddens.
     */
    @Test
    fun openingASharedFileWithoutRoomIsARefusal() {
        val scratch = folder.newFolder("no-backup")
        val context: Context = mock {
            on { noBackupFilesDir } doReturn scratch
            on { packageName } doReturn "test"
        }
        val crypto = mock<CryptoManager> {
            on { incomingSourceByteLimit } doReturn limit
            on { openIncomingSource(any(), any()) } doAnswer { throw OutOfMemoryError("heap") }
        }
        val files = IncomingShareFiles(context, crypto)
        val request = "0b6f5f5a-1111-4222-8333-944455556666"
        val item = "1c7f6f6b-2222-4333-8444-a55566667777"
        files.install(
            com.construct.messenger.data.model.IncomingShare(
                request,
                "",
                listOf(
                    com.construct.messenger.data.model.SharedSource(item, "v.mp4", "video/mp4", 70L * 1024 * 1024, ByteArray(32)),
                ),
                stage = com.construct.messenger.data.model.IncomingShareStage.READY,
            ),
        )
        val blob = File(File(File(scratch, "incoming-share"), request), "$item.blob")
        blob.parentFile!!.mkdirs()
        blob.writeBytes(ByteArray(1024))
        val failure = runCatching { files.open(files.uri(request, item)) }.exceptionOrNull()
        assertTrue("$failure", failure is PickedFiles.TooLarge)
        assertEquals(70L * 1024 * 1024, (failure as PickedFiles.TooLarge).bytes)
    }
}
