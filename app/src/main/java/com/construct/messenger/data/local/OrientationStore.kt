package com.construct.messenger.data.local

import kotlinx.coroutines.flow.Flow

/**
 * Persists whether the user has completed the post-registration product
 * orientation (the "How Konstruct works" three-page guide).
 *
 * **Canon:** iOS `OrientationStore.completedKey` (`@AppStorage`). This is
 * non-sensitive UI state, so it lives in a plain DataStore-preferences file,
 * not the Keystore-backed `EncryptedSharedPreferences` used for tokens/keys
 * ([KeystoreManager]).
 */
interface OrientationStore {
    /** Emits `true` once the user has finished (or skipped) orientation at least once. */
    val completed: Flow<Boolean>

    /**
     * Marks orientation as completed. Idempotent. An account that came by a link or a recovery phrase
     * marks it too: the guide is for a new account, and unmarked it came up at the next start
     * (2026-12-27).
     */
    suspend fun setCompleted()
}
