package com.construct.messenger.media

import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * A file is read whole — here, then sealed, then sent — so a phone with too little room for it
 * meets the same refusal as a file over the limit, not a crash. `OutOfMemoryError` is not an
 * `Exception`, and every path that reads a file catches those (2026-12-11).
 */
internal inline fun <T> refusingOutOfMemory(bytes: Long, block: () -> T): T = try {
    block()
} catch (e: OutOfMemoryError) {
    throw PickedFiles.TooLarge(bytes)
}

/**
 * The bytes of [input], up to [remaining].
 *
 * A provider that names its size gets one array of exactly that size: a growing stream plus
 * `toByteArray` holds the file twice at the peak, and a 70 MB video from the gallery is a real
 * file (2026-12-11). A provider that names less than it has is read on within the same limit — an
 * inaccurate SIZE column is common, and a file that fits must not be refused for it. More than
 * [remaining] is refused either way.
 */
internal fun readWithinLimit(input: InputStream, declaredSize: Long, remaining: Long, isActive: () -> Boolean = { true }): ByteArray {
    fun check() {
        if (!isActive()) throw kotlinx.coroutines.CancellationException()
    }
    fun grow(already: Long): ByteArray {
        val out = ByteArrayOutputStream(DEFAULT_BUFFER_SIZE)
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            check()
            val n = input.read(buffer)
            if (n < 0) break
            if (already + out.size().toLong() + n > remaining) throw PickedFiles.TooLarge(already + out.size().toLong() + n)
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }
    val expected = declaredSize.toInt().takeIf { declaredSize in 1..remaining } ?: return grow(0)
    val bytes = ByteArray(expected)
    var read = 0
    while (read < expected) {
        check()
        val n = input.read(bytes, read, expected - read)
        if (n < 0) break
        read += n
    }
    if (read < expected) return bytes.copyOf(read)
    val rest = grow(expected.toLong())
    return if (rest.isEmpty()) bytes else bytes + rest
}
