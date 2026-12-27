package com.construct.messenger.history

import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import uniffi.construct_core.HistoryExport
import uniffi.construct_core.HistoryExportStep
import uniffi.construct_core.HistoryExportSummary
import uniffi.construct_core.HistoryImport
import uniffi.construct_core.HistoryImportSummary
import uniffi.construct_core.HistoryStatus
import uniffi.construct_core.OfferedPeerDevice

/** Where the other device's bytes come from. */
fun interface HistoryInput {
    /** The next bytes, at most [max] of them and at least one; null at the end. */
    suspend fun read(max: Int): ByteArray?
}

/** Where ours go. */
fun interface HistoryOutput {
    suspend fun write(bytes: ByteArray)
}

/**
 * Feeds [input] to the core's import until the core says it is over. What is read, how much of it and
 * whether it is believed is the core's; this moves bytes. An input that ends early is the core's error.
 *
 * Cancelled, it still tells the core the input is over, so the half of a file it was writing goes.
 */
suspend fun HistoryImport.run(
    input: HistoryInput,
    /** Every device of our account the directory lists. */
    account: suspend () -> List<OfferedPeerDevice>,
    onProgress: (HistoryImportSummary) -> Unit = {},
): HistoryImportSummary {
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            val need = need().toInt()
            val bytes = if (need == 0) ByteArray(0) else input.read(need) ?: break
            when (feed(bytes)) {
                HistoryStatus.NeedMore -> onProgress(summary())
                is HistoryStatus.AwaitKeys -> check(acceptSender(account()) == null) { "a file has nobody to answer" }
                HistoryStatus.Skipped, HistoryStatus.Done -> break
            }
        }
    } catch (e: Exception) {
        runCatching { endOfInput() }
        throw e
    }
    return endOfInput()
}

/** Writes the core's export to [output] until it is done. */
suspend fun HistoryExport.run(
    output: HistoryOutput,
    /** One of the files only this app can read, in the clear; null when it is gone. */
    media: suspend (mediaId: String) -> ByteArray?,
    onProgress: (HistoryExportSummary) -> Unit = {},
): HistoryExportSummary {
    while (true) {
        currentCoroutineContext().ensureActive()
        when (val step = next()) {
            is HistoryExportStep.Write -> {
                if (step.data.isNotEmpty()) output.write(step.data)
                onProgress(summary())
            }
            HistoryExportStep.AwaitReply -> error("a file has nobody to answer")
            is HistoryExportStep.NeedMedia -> supplyMedia(media(step.mediaId))
            HistoryExportStep.Done -> return summary()
        }
    }
}

/** The account id as a transfer carries it: the UUID's 16 bytes. */
fun historyAccountBytes(accountId: String): ByteArray = UUID.fromString(accountId).let {
    ByteBuffer.allocate(16).putLong(it.mostSignificantBits).putLong(it.leastSignificantBits).array()
}
