package com.construct.messenger.data.auth

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dagger.hilt.android.EntryPointAccessors
import io.grpc.Status
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import shared.proto.services.v1.AuthServiceOuterClass.GetSenderCertificateRequest
import uniffi.construct_core.sessionTokenClaims

/**
 * Stand for the 2026-12-02 outage: the server refuses an access token that the client still
 * holds as valid by its own clock. Server #202 did that to every token signed before it; Android
 * never reacted to the refusal, because `withAuthRetry` had no callers (fixed by #279). Vault
 * `decisions/access-renews-by-device-signature.md`, "Выкат 2026-12-02". **Canon:** iOS
 * `RefusedAccessTokenStandTests`.
 *
 * The refused token is the stored one with one signature byte flipped: its claims read as before,
 * and its stated expiry is untouched, so the client sees a valid session; the server's
 * `verify_access` refuses it on the same path as a token without a kind. Against the real server,
 * on an emulator whose debug app has an account:
 * ```
 * ./gradlew connectedDebugAndroidTest \
 *   -Pandroid.testInstrumentationRunnerArguments.class=com.construct.messenger.data.auth.RefusedAccessTokenStandTest \
 *   -Pandroid.testInstrumentationRunnerArguments.authStand=true
 * ```
 * Without `authStand=true` the test is skipped, and reported as skipped.
 */
@RunWith(AndroidJUnit4::class)
class RefusedAccessTokenStandTest {

    @Test
    fun aRefusedButLocallyValidTokenIsRenewedByTheDeviceKey(): Unit = runBlocking {
        assumeTrue("opt in with authStand=true on an emulator with an account", InstrumentationRegistry.getArguments().getString("authStand") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val access = EntryPointAccessors.fromApplication(context.applicationContext, AuthStandAccess::class.java)
        val keystore = access.keystore()
        val deviceId = requireNotNull(keystore.getDeviceId()) { "the stand's app has no account" }
        // The core the sign-in signs with, loaded from the stored keys as `restoreSession` does.
        // Not by starting the app: its start renews the token with the device key, and a second
        // sign-in within the minute after is held back on purpose (`DeviceReauth`).
        access.crypto().loadOrCreate(requireNotNull(keystore.getPrivateKeys()))
        // Start from a token the server accepts, whatever an earlier run left: tokens are saved
        // with `apply()`, and a red run's process can end before what it put back reaches disk.
        // The bare call, so `DeviceReauth` has made no attempt yet when the refusal comes.
        keystore.saveTokens(authenticateDevice(access.crypto(), access.grpc(), deviceId), deviceId)
        val held = requireNotNull(keystore.getAccessToken())
        val now = System.currentTimeMillis() / 1000
        assertFalse("the held token is current", AuthSessionManager.needsRefresh(keystore.getAccessTokenExpiresAt(), now))
        senderCertificateWithoutRenewal(access) // the held token works

        val refused = requireNotNull(withFlippedSignatureByte(held)) { "the held token is not v4.public" }
        keystore.saveAccessToken(refused)
        // The outage's condition: to the client, nothing is wrong with this token.
        assertNotNull(sessionTokenClaims(refused))
        assertFalse(AuthSessionManager.needsRefresh(keystore.getAccessTokenExpiresAt(), now))
        // And the server refuses it — without this the rest proves nothing.
        try {
            senderCertificateWithoutRenewal(access)
            fail("the server accepted a token with a broken signature")
        } catch (e: Exception) {
            assertEquals(Status.Code.UNAUTHENTICATED, Status.fromThrowable(e).code)
        }

        // What the app does with it: a call wired to the refusal, as the send path makes it.
        val sender = access.stealthSender()
        sender.clearCertCache()
        val certificate = sender.getSenderCertificate()

        assertTrue(certificate.isNotEmpty())
        val renewed = requireNotNull(keystore.getAccessToken())
        assertNotEquals("the call succeeded on a new token, from the device key", refused, renewed)
    }

    @Test
    fun theFlipKeepsTheClaimsAndChangesTheSignature() {
        // A real token's shape: 32-byte nonce, JSON claims, 64-byte signature.
        val body = ByteArray(32) { 7 } + """{"sub":"u"}""".toByteArray() + ByteArray(64) { 9 }
        val token = "v4.public." + Base64.encodeToString(body, URL_SAFE)
        val flipped = requireNotNull(withFlippedSignatureByte(token))
        val after = Base64.decode(flipped.removePrefix("v4.public."), URL_SAFE)
        assertEquals(body.size, after.size)
        assertTrue(after.copyOf(body.size - 1).contentEquals(body.copyOf(body.size - 1)))
        assertNotEquals(body.last(), after.last())
    }

    /** `GetSenderCertificate` presented with the stored token as is: no renewal. */
    private suspend fun senderCertificateWithoutRenewal(access: AuthStandAccess) {
        access.grpc().auth.getSenderCertificate(GetSenderCertificateRequest.getDefaultInstance())
    }

    private companion object {
        const val URL_SAFE = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP

        /** `v4.public.<base64url(message ‖ signature)>[.footer]` with the last signature byte flipped. */
        fun withFlippedSignatureByte(token: String): String? {
            val parts = token.split(".").toMutableList()
            if (parts.size < 3 || parts[0] != "v4" || parts[1] != "public") return null
            val bytes = Base64.decode(parts[2], URL_SAFE).takeIf { it.isNotEmpty() } ?: return null
            bytes[bytes.size - 1] = (bytes.last().toInt() xor 1).toByte()
            parts[2] = Base64.encodeToString(bytes, URL_SAFE)
            return parts.joinToString(".")
        }
    }
}
