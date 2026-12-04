package com.construct.messenger.service

import com.construct.messenger.data.local.ContactRecord
import uniffi.construct_core.AvatarAction
import uniffi.construct_core.SharedProfile
import uniffi.construct_core.avatarRefEncode
import uniffi.construct_core.sharedProfileChosenName
import uniffi.construct_core.sharedProfileDecision

/**
 * What a contact's profile does to their row. Pure: the caller reads the row, writes the answer
 * and, when [Applied.fetchAvatar], starts the download. **Canon:** iOS
 * `ProfileSharingManager.apply`.
 *
 * Onto an existing row only — a sender must not be able to put a contact in our store by sending
 * to us. The name is theirs to choose; a local name the user gave still outranks it on screen.
 */
internal object ContactProfiles {
    class Applied(val row: ContactRecord, val fetchAvatar: Boolean)

    /** Content type 29, by the core's rule (`shared_profile_decision`). Null: not newer than the profile held — ignored whole. */
    fun typed(row: ContactRecord, profile: SharedProfile, nowMs: Long): Applied? {
        val action = sharedProfileDecision(profile, row.profileEditedAtMs) ?: return null
        val named = row.copy(
            // A profile is the sender's whole state at its version: no chosen name means none, so a
            // name shared earlier goes and the username shows — never the generated name, which
            // until 2026-10-02 replaced the username a QR invite had given.
            displayName = sharedProfileChosenName(profile, row.id).orEmpty(),
            isSharingWithMe = true,
            profileEditedAtMs = profile.editedAtMs.toLong(),
        )
        return when (action) {
            is AvatarAction.Download ->
                Applied(named.copy(pendingAvatarRef = avatarRefEncode(action.avatar), pendingAvatarSinceMs = nowMs), fetchAvatar = true)
            AvatarAction.Clear ->
                Applied(named.copy(avatarData = null, pendingAvatarRef = null, pendingAvatarSinceMs = null), fetchAvatar = false)
            AvatarAction.Keep -> Applied(named, fetchAvatar = false)
        }
    }
}
