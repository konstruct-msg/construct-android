package com.construct.messenger.share

import android.content.Context
import com.construct.messenger.crypto.CryptoManager
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.construct.messenger.media.PickedFiles
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock

/**
 * What "Share" accepts is what a chat's file picker accepts: the core's own limit. It used to be
 * `minOf(byteLimit, maxMemory() / 8)`, so a 70 MB video from the gallery was refused as "over the
 * safe import size" on an OnePlus while the same file from the chat's picker went through
 * (2026-12-11). Mutation: put the heap back into the budget — this reddens.
 */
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
}
