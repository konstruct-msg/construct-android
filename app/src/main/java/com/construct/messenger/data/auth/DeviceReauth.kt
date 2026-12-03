package com.construct.messenger.data.auth

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.diagnostics.Log
import com.google.protobuf.ByteString
import io.grpc.StatusRuntimeException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import shared.proto.services.v1.AuthServiceOuterClass.AuthTokensResponse
import shared.proto.services.v1.AuthServiceOuterClass.AuthenticateDeviceRequest
import uniffi.construct_core.AccessRenewal
import uniffi.construct_core.AccessRenewalAsk
import uniffi.construct_core.DeviceRefusalKind
import uniffi.construct_core.deviceSignInMessage

/**
 * A running device signs in again with its device key: every renewal of the access token since
 * 2026-12-02 (there are no refresh tokens), and before that a refresh token the server refused.
 * Until 2026-10-19 nothing did: [AuthSessionManager.ensureFresh] logged `TokenRevoked` and
 * went on, every send was refused with an expired token, and a restart changed nothing — a stored
 * token counts as a session (tester log `construct-logs-1792403647`: ten days, TODO 171).
 *
 * Signs with the core already loaded: `LoginUseCase` would build a new bootstrap core beside the
 * running orchestrator. The stored tokens stay until a new pair arrives, so a refusal a VEIL relay
 * forged costs one sign-in, not the session. Whether a refusal starts a sign-in — one at a time, at
 * most one a minute on the same channels — is the core's `access_renewal` rule ([AccessRenewal]),
 * the same on iOS and construct-client.
 *
 * **Canon:** iOS `DeviceAuthCoordinator`.
 */
@Singleton
class DeviceReauth internal constructor(
    private val cryptoManager: CryptoManager,
    private val grpcClient: GrpcClient,
    private val keystoreManager: KeystoreManager,
    private val removal: DeviceRemoval,
    private val nowMs: () -> Long,
) {
    @Inject
    constructor(cryptoManager: CryptoManager, grpcClient: GrpcClient, keystoreManager: KeystoreManager, removal: DeviceRemoval) :
        this(cryptoManager, grpcClient, keystoreManager, removal, System::currentTimeMillis)

    /** The sign-in itself, one at a time: a caller that finds one running waits here for it. */
    private val lock = Mutex()
    private val renewal = AccessRenewal()

    /**
     * Signs in again unless [refusedToken] — the access token the refused call carried — has been
     * replaced meanwhile. True when the store now holds a token from a sign-in.
     */
    suspend fun recover(refusedToken: String?): Boolean = lock.withLock {
        val heldIsTheRefused = keystoreManager.getAccessToken() == refusedToken
        // New channels (VEIL up at start-up) may try at once: the first sign-in goes before the
        // tunnel is up (TODO 173). The route generation is how the rule tells them apart.
        when (renewal.ask(heldIsTheRefused, nowMs(), grpcClient.generation.toULong())) {
            AccessRenewalAsk.ALREADY_REPLACED -> return true
            AccessRenewalAsk.HOLD -> return false
            // The lock is the join: a sign-in has landed before the next caller gets here.
            AccessRenewalAsk.JOIN -> return false
            AccessRenewalAsk.START -> Unit
        }
        try {
            signIn()
        } finally {
            renewal.landed()
        }
    }

    private suspend fun signIn(): Boolean {
        val deviceId = keystoreManager.getDeviceId() ?: return false

        val tokens = try {
            authenticateDevice(cryptoManager, grpcClient, deviceId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: DeviceAuthRefused) {
            Log.e(TAG, "device re-auth refused (${e.refusal}, direct=${e.overDirectTLS})", e)
            if (e.erasesDevice) removal.heard("device re-auth")
            return false
        } catch (e: Exception) {
            Log.w(TAG, "device re-auth failed — next try in a minute", e)
            return false
        }
        val userId = keystoreManager.getUserId()
        if (userId != null && tokens.userId != userId) {
            Log.e(TAG, "device re-auth answered for another account — tokens not taken")
            return false
        }
        keystoreManager.saveTokens(tokens, deviceId)
        Log.i(TAG, "device re-auth: new tokens from a sign-in with the device key")
        return true
    }

    private companion object {
        const val TAG = "DeviceReauth"
    }
}

/**
 * The `AuthenticateDevice` call alone, signed by whichever core is loaded: the bootstrap one at
 * sign-in (`LoginUseCase`), the orchestrator when a running device signs in again ([DeviceReauth]).
 * Saves nothing. A refusal that names its reason is thrown as [DeviceAuthRefused]; everything else
 * as it came.
 */
internal suspend fun authenticateDevice(
    cryptoManager: CryptoManager,
    grpcClient: GrpcClient,
    deviceId: String,
): AuthTokensResponse {
    val timestamp = System.currentTimeMillis() / 1000
    val signature = cryptoManager.signWithDeviceKey(deviceSignInMessage(deviceId, timestamp))

    val request = AuthenticateDeviceRequest.newBuilder()
        .setDeviceId(deviceId)
        .setTimestamp(timestamp)
        .setSignature(ByteString.copyFrom(signature))
        .build()

    // Direct before and after: an answer that may erase this device counts only off VEIL.
    val directBefore = grpcClient.veilPort == null
    return try {
        grpcClient.auth.authenticateDevice(request).tokens
    } catch (e: Exception) {
        // grpc-kotlin's stubs throw `StatusException`; until 2026-10-13 only
        // `StatusRuntimeException` was caught here, so no refusal was ever read on a device.
        if (e !is io.grpc.StatusException && e !is StatusRuntimeException) throw e
        val refusal = DeviceRefusalReading.refusalOf(e)
        if (refusal == DeviceRefusalKind.UNSPECIFIED) throw e
        throw DeviceAuthRefused(refusal, directBefore && grpcClient.veilPort == null, e)
    }
}
