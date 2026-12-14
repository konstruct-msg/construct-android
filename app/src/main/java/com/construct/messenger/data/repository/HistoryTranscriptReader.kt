package com.construct.messenger.data.repository

import java.io.InputStream
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import uniffi.construct_core.HistoryFileImport
import uniffi.construct_core.HistoryFileImportSummary
import uniffi.construct_core.HistoryKnownKeys
import uniffi.construct_core.HistoryStatus

internal fun historyAccountBytes(account: String): ByteArray = UUID.fromString(account).let {
    ByteBuffer.allocate(16).putLong(it.mostSignificantBits).putLong(it.leastSignificantBits).array()
}

/** Read-only file I/O. Feed bounded blocks and let the core decide what can be written. */
internal suspend fun readTranscript(
    input: InputStream,
    reader: HistoryFileImport,
    keys: suspend (String) -> HistoryKnownKeys,
): HistoryFileImportSummary {
    while (true) {
        currentCoroutineContext().ensureActive()
        val block = ByteArray(reader.need().toInt())
        check(block.isNotEmpty()) { "core requested no bytes before completion" }
        val count = input.read(block)
        if (count == -1) return reader.endOfInput() // core reports truncation
        check(count > 0) { "file made no progress" }
        when (val status = reader.feed(if (count == block.size) block else block.copyOf(count))) {
            HistoryStatus.NeedMore -> Unit
            is HistoryStatus.AwaitKeys -> reader.acceptSource(keys(status.senderDeviceId))
            HistoryStatus.Done -> {
                val extra = input.read()
                if (extra != -1) reader.feed(byteArrayOf(extra.toByte()))
                return reader.endOfInput()
            }
            HistoryStatus.Skipped -> error("a CTHF file cannot be a nearby skip")
        }
    }
}
