package com.construct.messenger.data.local

import javax.inject.Inject
import javax.inject.Singleton

/**
 * The account's devices this one was shown, by the link QR or by a code scanned later, kept while it
 * is in the account: a history transfer asks for them, right after the link or a month later. Without
 * them the core has only the directory's word for who the history comes from, and refuses.
 *
 * One blob in the core's store, the core's own list (`src/history/pins.rs`): 32 bytes of
 * `history_qr_fingerprint` per device, or none of them when this device showed the QR and so knows
 * the other one from the directory alone. Not CFE: hashes the core made, with no fields to version.
 */
@Singleton
class HistoryPinStore @Inject constructor(private val blobs: SessionBlobStore) {
    /** As the core reads it; null: nobody is known. */
    suspend fun current(): ByteArray? = blobs.get(KEY)

    /** This device scanned the other one's QR, which named [fingerprint]; an old QR names none. */
    suspend fun holdScanned(fingerprint: ByteArray?) {
        if (fingerprint?.size == FINGERPRINT_SIZE) blobs.put(KEY, fingerprint) else blobs.remove(KEY)
    }

    /** This device showed its own QR: nothing named the other one. */
    suspend fun holdDirectoryOnly() = blobs.put(KEY, ByteArray(0))

    /** The core's list after a transfer or a check by code: it carries what was held. */
    suspend fun keep(pins: ByteArray) = blobs.put(KEY, pins)

    private companion object {
        const val KEY = "history:link-pin"
        const val FINGERPRINT_SIZE = 32
    }
}
