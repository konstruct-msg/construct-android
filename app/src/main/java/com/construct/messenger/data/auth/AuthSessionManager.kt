package com.construct.messenger.data.auth

import com.construct.messenger.diagnostics.Log
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import io.grpc.Status
import io.grpc.StatusRuntimeException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import javax.inject.Singleton
import uniffi.construct_core.AccessAfterCallFailure
import uniffi.construct_core.AccessCallFailure
import uniffi.construct_core.accessAfterCallFailure
import uniffi.construct_core.accessRenewInSecs
import uniffi.construct_core.accessRetrySecs
import uniffi.construct_core.sessionTokenClaims

/**
 * Observable auth-session state + the 401 → refresh → retry orchestration.
 *
 * **Canon:** `docs/TOKEN_AUTH.md` §3.3/§3.5 and `docs/ANDROID_ONBOARDING.md` §13.5/§13.8
 * (`AuthSessionManager.kt` checklist item). Mirrors iOS session-state handling.
 *
 * Responsibilities:
 * - **Format guard on launch** ([loadSession]) — a cached token that is not
 *   `v4.public.*` is treated as corruption: wipe and require device re-auth.
 * - **Last-resort userId recovery** (§3.4) — if the cached user id was lost,
 *   re-derive it from the token's `sub` claim (the only permitted client-side
 *   token parsing).
 * - **Single retry on UNAUTHENTICATED** ([withAuthRetry]) — any RPC wrapper may
 *   opt in: on 401 the token is forced fresh ([DeviceReauth], a sign-in with the
 *   device key) and the call is retried exactly once on success. A failed sign-in
 *   rethrows the original error so the caller's own retry/backoff applies.
 *
 * When to renew and what a refused call does are the core's `access_renewal` rule
 * (`accessRenewInSecs`, `accessAfterCallFailure`, `accessRetrySecs`), the same on iOS and
 * construct-client; this class does what it says.
 */
@Singleton
class AuthSessionManager @Inject constructor(
    private val keystoreManager: KeystoreManager,
    private val deviceReauth: DeviceReauth,
    private val grpcClient: GrpcClient,
) {

    enum class AuthSessionState {
        /** Not loaded yet, or no session has ever existed on this device. */
        UNKNOWN,

        /** Tokens loaded, format guard passed. */
        AUTHENTICATED,

        /** Session wiped (format guard or permanent refresh failure) — device re-auth required. */
        INVALIDATED,
    }

    private val _state = MutableStateFlow(AuthSessionState.UNKNOWN)
    val state: StateFlow<AuthSessionState> = _state.asStateFlow()

    /** Cached user id (ServerUserId UUID) — read once at load, NOT re-parsed per call. */
    @Volatile
    var userId: String? = null
        private set

    @Volatile
    var deviceId: String? = null
        private set

    /**
     * Loads the cached session at app start, applying the §13.5 format guard.
     *
     * @return `true` if a usable session exists (state becomes [AuthSessionState.AUTHENTICATED]).
     */
    fun loadSession(): Boolean {
        val accessToken = keystoreManager.getAccessToken()
        userId = keystoreManager.getUserId()
        deviceId = keystoreManager.getDeviceId()

        if (accessToken == null) {
            // Fresh install or logged out — not an invalidation.
            return false
        }

        val claims = sessionTokenClaims(accessToken)
        if (claims == null) {
            Log.e(TAG, "Unexpected token format in cache — clearing session")
            clearSession()
            return false
        }

        // Last-resort userId recovery (§3.4) — the only hot-path token parsing allowed.
        if (userId == null) {
            userId = claims.userId?.also { recovered ->
                keystoreManager.saveUserId(recovered)
                Log.i(TAG, "userId recovered from token sub claim")
            }
        }

        _state.value = AuthSessionState.AUTHENTICATED
        return true
    }

    /** Marks the session authenticated after Register/Login persisted fresh tokens. */
    fun onAuthenticated(userId: String, deviceId: String) {
        this.userId = userId
        this.deviceId = deviceId
        _state.value = AuthSessionState.AUTHENTICATED
    }

    /**
     * Runs [block], retrying it exactly once after the stored token is made fresh
     * when the first attempt fails with gRPC `UNAUTHENTICATED`.
     *
     * The server just refused the stored token, so the renewal is forced even when
     * the token still looks valid locally (`ensureFresh(force = true)`): a sign-in with
     * the device key, instead of leaving the call refused until the expiry timer wakes.
     *
     * Transient refresh failures rethrow the original error so the caller's own
     * retry/backoff applies; non-401 gRPC errors are rethrown untouched.
     */
    suspend fun <T> withAuthRetry(block: suspend () -> T): T {
        // The token this call carries (`AuthInterceptor` reads the same store): the one a refusal
        // names. Read after the refusal it may already be a newer one a parallel call's sign-in
        // saved, and that one would be held as refused — a second sign-in within the minute, held.
        val carried = keystoreManager.getAccessToken()
        try {
            return block()
        } catch (e: Exception) {
            // grpc-kotlin's stubs throw `StatusException`, plain calls `StatusRuntimeException`.
            if (e !is io.grpc.StatusException && e !is StatusRuntimeException) throw e
            val failure = AccessCallFailure(
                status = Status.fromThrowable(e).code.value().toUInt(),
                carriedToken = carried != null,
                // The sign-in goes through `authenticateDevice`, never through here.
                isSignIn = false,
                retried = false,
            )
            if (accessAfterCallFailure(failure) != AccessAfterCallFailure.RENEW_THEN_RETRY) throw e

            Log.w(TAG, "UNAUTHENTICATED — signing in with the device key")
            if (!renew(carried)) throw e
            Log.i(TAG, "token made fresh — retrying call once")
            return block()
        }
    }

    /**
     * Renew the access token when the core says it is due (five minutes before its expiry, or
     * at once when the expiry is unknown). Returns whether the token in store is usable afterwards, as far as this device
     * can tell. **Canon:** iOS `AuthViewModel.scheduleTokenRefresh` (5 minutes early).
     *
     * A renewal is a sign-in with the device key ([DeviceReauth]): refresh tokens are gone (vault
     * `decisions/access-renews-by-device-signature.md`). Until 2026-12-02 this presented the refresh
     * token, which server #202 refuses, so every renewal was a refusal and then the sign-in; and
     * the server dropping `RefreshToken` would answer `UNIMPLEMENTED`, which nothing read as
     * "sign in". A removed device hears it from the sign-in, as before from the refresh.
     *
     * Without it, nothing on Android ever refreshed: [withAuthRetry] had no callers, and a device
     * left overnight came back with every RPC refused — the pending drain, the intake publish —
     * and a stream that opened and then heard nothing (device log, 2026-09-29).
     *
     * A sign-in that fails wipes nothing: the stored token stays until a new one arrives.
     *
     * [force]: renew even with time left — once per start (TODO 126). A device with a stored
     * session never signs in again, and the access token lives 24 h, so a device removed from
     * another one heard it only near the token's end; the refresh is where the server says so.
     */
    suspend fun ensureFresh(nowSeconds: Long = System.currentTimeMillis() / 1000, force: Boolean = false): Boolean {
        val token = keystoreManager.getAccessToken() ?: return false
        val due = accessRenewInSecs(keystoreManager.getAccessTokenExpiresAt(), nowSeconds) == 0UL
        if (!force && !due) return true
        return renew(token)
    }

    /**
     * The token a stream opened now would carry, or null when there is none or it has ended: a
     * stream opened on an ended token is accepted and then hears nothing.
     */
    fun liveToken(nowSeconds: Long = System.currentTimeMillis() / 1000): String? =
        keystoreManager.getAccessToken()?.takeUnless { (keystoreManager.getAccessTokenExpiresAt() ?: Long.MAX_VALUE) <= nowSeconds }

    /** The server refused a stream that carried [refused], or it had ended; null: the one in store has. */
    suspend fun renewForStream(refused: String?): Boolean {
        val token = refused ?: keystoreManager.getAccessToken()
        return token != null && renew(token)
    }

    /** Sign in with the device key unless [token] was replaced meanwhile ([DeviceReauth]). */
    private suspend fun renew(token: String?): Boolean {
        if (!deviceReauth.recover(token)) {
            Log.w(TAG, "access token renewal failed — tokens kept")
            return false
        }
        Log.i(TAG, "access token renewed with the device key")
        _state.value = AuthSessionState.AUTHENTICATED
        return true
    }

    /**
     * Keep the token fresh for as long as the caller's scope lives: wake when the core says it is
     * due and renew. A failed renewal is tried again after `accessRetrySecs()`, or as soon as the
     * channels change: with VEIL on, the first refresh at start-up goes before the tunnel is up,
     * and until 2026-10-19 the expired token stayed a whole minute after it was (TODO 173).
     *
     * [forceOwed]: the start's forced refresh did not get through, so it is owed — tried with
     * `force` until one does. With VEIL on it never got through: it goes before the tunnel is up,
     * and the token, hours from its end, gave the loop nothing to do (TODO 174).
     */
    suspend fun keepFresh(forceOwed: Boolean = false) {
        var force = forceOwed
        while (true) {
            val generation = grpcClient.generation
            val ok = ensureFresh(force = force)
            if (ok) {
                force = false
                val now = System.currentTimeMillis() / 1000
                // Zero for a token that is due already: the next pass asks the rule, which holds a
                // second sign-in within the minute, so this does not spin.
                val inSecs = accessRenewInSecs(keystoreManager.getAccessTokenExpiresAt(), now)
                kotlinx.coroutines.delay(inSecs.toLong() * 1000)
            } else {
                kotlinx.coroutines.withTimeoutOrNull(accessRetrySecs() * 1000) {
                    grpcClient.generations.first { it != generation }
                }
            }
        }
    }

    /** Wipes tokens and marks the session invalidated. Device id and private keys are kept. */
    fun clearSession() {
        keystoreManager.clearTokens()
        userId = null
        _state.value = AuthSessionState.INVALIDATED
    }

    companion object {
        private const val TAG = "AuthSessionManager"
    }
}

