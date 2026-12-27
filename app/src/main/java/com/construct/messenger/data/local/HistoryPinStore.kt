package com.construct.messenger.data.local

import javax.inject.Inject
import javax.inject.Singleton
import uniffi.construct_core.HistoryPin

/**
 * What the link QR pinned for the account's other device, kept while this device is in the account:
 * a history transfer asks for it, right after the link or a month later. Without it the core has only
 * the directory's word for who the history comes from, and refuses.
 *
 * One blob in the core's store: the 32 bytes of `history_qr_fingerprint`, or none of them when this
 * device showed the QR and so knows the other one from the directory alone. Not CFE: it is one hash
 * the core made, with no fields to version.
 */
@Singleton
class HistoryPinStore @Inject constructor(private val blobs: SessionBlobStore) {
    suspend fun current(): HistoryPin {
        val held = blobs.get(KEY) ?: return HistoryPin.Absent
        return when (held.size) {
            FINGERPRINT_SIZE -> HistoryPin.Fingerprint(held)
            0 -> HistoryPin.BundleOnly
            else -> HistoryPin.Absent
        }
    }

    /** This device scanned the other one's QR, which named [fingerprint]; an old QR names none. */
    suspend fun holdScanned(fingerprint: ByteArray?) {
        if (fingerprint?.size == FINGERPRINT_SIZE) blobs.put(KEY, fingerprint) else blobs.remove(KEY)
    }

    /** This device showed its own QR: nothing named the other one. */
    suspend fun holdDirectoryOnly() = blobs.put(KEY, ByteArray(0))

    /**
     * The first import names the device it came from; from then on the directory's word is not
     * enough. A fingerprint read from a QR is not replaced: the account's other devices are believed
     * through the certificates that start from it.
     */
    suspend fun settle(sender: ByteArray) {
        if (current() is HistoryPin.BundleOnly && sender.size == FINGERPRINT_SIZE) blobs.put(KEY, sender)
    }

    private companion object {
        const val KEY = "history:link-pin"
        const val FINGERPRINT_SIZE = 32
    }
}
