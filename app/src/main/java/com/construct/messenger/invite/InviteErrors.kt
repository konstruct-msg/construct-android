package com.construct.messenger.invite

import androidx.annotation.StringRes
import com.construct.messenger.R
import uniffi.construct_core.InviteException as CoreInviteException

/**
 * Why an invite was refused, in the words a person can act on. Set at the throw site — never
 * worked out from [Exception.message], which is English for the log only.
 */
enum class InviteProblem(@StringRes val text: Int) {
    EXPIRED(R.string.invite_error_expired),
    ALREADY_USED(R.string.invite_error_used),
    /** Made by a newer app: updating this one is the fix. */
    NEWER_VERSION(R.string.invite_error_update_app),
    /** Any parse, format, signature or identity mismatch: nothing the person can fix. */
    DAMAGED(R.string.invite_error_damaged),
    /** The inviter's keys could not be fetched. */
    UNREACHABLE(R.string.invite_error_unreachable),
    /** This device does not know its own address yet. */
    NO_RECOVERY_PHRASE(R.string.invite_error_no_recovery_phrase),
    /** The person's own invite, opened on their own account. */
    OWN(R.string.invite_error_own),
    /** Our own side failed while making an invite. */
    FAILED(R.string.error_something_went_wrong),
}

sealed class InviteException(message: String, val problem: InviteProblem) : Exception(message) {
    /** Made by a newer app: updating this one is the fix. */
    data object NewerVersion : InviteException("invite made by a newer app", InviteProblem.NEWER_VERSION)
    /** Not an invite, cut short, a field that cannot be, or minted in the future (the core's word). */
    data class Malformed(val detail: String) : InviteException("malformed invite: $detail", InviteProblem.DAMAGED)
    data object InvalidSignature : InviteException("invalid signature", InviteProblem.DAMAGED)
    data object Expired : InviteException("invite expired", InviteProblem.EXPIRED)
    data object AlreadyUsed : InviteException("invite already used", InviteProblem.ALREADY_USED)
    data object DeviceIdMismatch : InviteException("device id does not match identity key", InviteProblem.DAMAGED)
    data object OwnInvite : InviteException("our own invite", InviteProblem.OWN)
    data object PublicKeyFetchFailed : InviteException("could not fetch inviter keys", InviteProblem.UNREACHABLE)
    data object SigningFailed : InviteException("invite self-verify failed", InviteProblem.FAILED)
    data object MissingIdentityKey : InviteException("signing key not available", InviteProblem.FAILED)
    /** This device does not know the account's address — the recovery phrase is needed. */
    data object NoAccountAddress : InviteException("recovery phrase not set up on this device", InviteProblem.NO_RECOVERY_PHRASE)

    companion object {
        /** The core's refusal (construct-core 0.88 `invite`) as what a person can do about it. */
        fun of(e: CoreInviteException): InviteException = when (e) {
            is CoreInviteException.NewerVersion -> NewerVersion
            is CoreInviteException.Expired -> Expired
            is CoreInviteException.DeviceMismatch -> DeviceIdMismatch
            is CoreInviteException.BadSignature -> InvalidSignature
            is CoreInviteException.Malformed -> Malformed(e.message.orEmpty())
        }
    }
}

/** Runs a core invite call and turns its refusal into this app's [InviteException]. */
internal inline fun <T> fromCore(block: () -> T): T = try {
    block()
} catch (e: CoreInviteException) {
    throw InviteException.of(e)
}
