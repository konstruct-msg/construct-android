package com.construct.messenger.security

import com.construct.messenger.data.local.ChatPresence
import com.construct.messenger.data.model.ContactTrustAlert
import com.construct.messenger.data.model.KtStatus
import com.construct.messenger.data.model.SecurityNotice
import com.construct.messenger.data.local.ContactStore
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * A contact's security event, made visible: stored on their row, where the chat banner reads it
 * until the user has dealt with it, and announced once app-wide unless their chat is the one open
 * (the banner already says it there). **Canon:** iOS `KeyChangeUX`.
 */
@Singleton
class SecurityNotices @Inject constructor(
    private val contacts: ContactStore,
    private val presence: ChatPresence,
) {
    data class Announcement(val userId: String, val notice: SecurityNotice)

    private val announcements = MutableSharedFlow<Announcement>(extraBufferCapacity = 8)
    val announced: SharedFlow<Announcement> = announcements.asSharedFlow()

    /**
     * Record [event] on the contact and tell the user. False: nobody to warn, no row to put it on —
     * the event exists to protect a conversation. Throws when it could not be stored.
     */
    suspend fun raise(userId: String, event: SecurityNotice): Boolean {
        if (event == SecurityNotice.NONE || userId.isEmpty()) return false
        val standing = SecurityNotice.of((contacts.get(userId) ?: return false).securityNotice)
        // Said already, and still on the screen.
        if (standing == SecurityNotice.ACCOUNT_KEY_REPLACED && event != SecurityNotice.ACCOUNT_KEY_REPLACED) return true
        val notice = standing.joined(event)
        contacts.setSecurityNotice(userId, notice.code)
        if (!presence.isVisible(userId)) announcements.tryEmit(Announcement(userId, notice))
        return true
    }

    /**
     * The user saw the warning. Not one about the account's key: only comparing the numbers clears
     * that ([accountKeySettled]).
     */
    suspend fun acknowledge(userId: String) {
        val row = contacts.get(userId) ?: return
        val alert = ContactTrustAlert.of(SecurityNotice.of(row.securityNotice), KtStatus.of(row.ktStatus))
        if (alert?.canBeAcknowledged != true) return
        contacts.setSecurityNotice(userId, SecurityNotice.NONE.code)
        forgetFailedProof(userId, row.ktStatus)
    }

    /** The warning about the key leaves the chat; the card keeps it until the numbers are compared. */
    suspend fun hideInChat(userId: String) {
        if (contacts.get(userId)?.securityNotice != SecurityNotice.ACCOUNT_KEY_REPLACED.code) return
        contacts.setSecurityNotice(userId, SecurityNotice.ACCOUNT_KEY_HIDDEN.code)
    }

    /**
     * The account's key is settled: the numbers were compared, which is what every warning here asks
     * for, or the contact's phrase spoke for it, which answers the one about the key only
     * ([onlyKeyNotice]). [deviceUnvouched]: a device is left that the key does not speak for.
     */
    suspend fun accountKeySettled(userId: String, deviceUnvouched: Boolean, onlyKeyNotice: Boolean = false) {
        val row = contacts.get(userId) ?: return
        if (onlyKeyNotice && !SecurityNotice.of(row.securityNotice).isAboutAccountKey) return
        contacts.setSecurityNotice(userId, (if (deviceUnvouched) SecurityNotice.UNVOUCHED_DEVICE else SecurityNotice.NONE).code)
        if (!onlyKeyNotice) forgetFailedProof(userId, row.ktStatus)
    }

    /**
     * A failed KT proof goes back to "not verified", not to verified: iOS writes `.verified` there,
     * which shows the verified mark for a proof that never passed. The next fetch with a proof
     * writes the real verdict.
     */
    private suspend fun forgetFailedProof(userId: String, ktStatus: Int) {
        if (ktStatus == KtStatus.FAILED.code) contacts.setKtStatus(userId, KtStatus.UNVERIFIED.code)
    }
}
