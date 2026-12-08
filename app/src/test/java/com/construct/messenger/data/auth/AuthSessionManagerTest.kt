package com.construct.messenger.data.auth

import com.construct.messenger.data.local.KeystoreManager
import io.grpc.Status
import io.grpc.StatusRuntimeException
import java.util.Base64
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import uniffi.construct_core.accessRetrySecs

class AuthSessionManagerTest {

    private val keystoreManager: KeystoreManager = mock()
    private val deviceReauth: DeviceReauth = mock()
    private val generations = kotlinx.coroutines.flow.MutableStateFlow(1L)
    private val grpcClient: com.construct.messenger.data.api.GrpcClient = mock {
        on { generation } doAnswer { generations.value }
        on { generations } doReturn generations
    }

    private lateinit var manager: AuthSessionManager

    @Before
    fun setUp() {
        manager = AuthSessionManager(keystoreManager, deviceReauth, grpcClient)
    }

    // ── keepFresh (TODO 173) ─────────────────────────────────────────────────

    /**
     * A renewal that failed for want of a path is tried again the moment the channels change —
     * VEIL coming up at start-up — not a minute later. Mutation: wait out the minute only — reddens.
     */
    @Test
    fun `a failed renewal is tried again as soon as the channels change`() = runTest {
        whenever(keystoreManager.getAccessToken()).thenReturn("v4.public.old")
        whenever(keystoreManager.getAccessTokenExpiresAt()).thenReturn(0L)
        whenever(deviceReauth.recover("v4.public.old")).thenReturn(false)
        backgroundScope.launch { manager.keepFresh() }
        runCurrent()
        verify(deviceReauth, times(1)).recover("v4.public.old")

        advanceTimeBy(1_000)
        generations.value = 2L
        runCurrent()

        verify(deviceReauth, times(2)).recover("v4.public.old")
    }

    /**
     * The start's forced renewal, which failed before the VEIL tunnel was up, is made when the
     * channels change — though the token has hours left — and only once. Mutation: `ensureFresh()`
     * without `force` in the loop — no second sign-in; `force` never cleared — a third.
     */
    @Test
    fun `a forced renewal that did not get through is made once the channels change`() = runTest {
        whenever(keystoreManager.getAccessToken()).thenReturn("v4.public.current")
        whenever(keystoreManager.getAccessTokenExpiresAt()).thenReturn(System.currentTimeMillis() / 1000 + 20 * 3600)
        whenever(deviceReauth.recover("v4.public.current")).thenReturn(false)
        backgroundScope.launch { manager.keepFresh(forceOwed = true) }
        runCurrent()
        verify(deviceReauth, times(1)).recover("v4.public.current")

        whenever(deviceReauth.recover("v4.public.current")).thenReturn(true)
        generations.value = 2L
        runCurrent()
        verify(deviceReauth, times(2)).recover("v4.public.current")

        // Past the loop's next wake: the token still has hours left, so nothing more is owed.
        advanceTimeBy(21 * 3600 * 1000L)
        verify(deviceReauth, times(2)).recover("v4.public.current")
    }

    /** With nothing changing, the retry still comes after the core's `accessRetrySecs()`. */
    @Test
    fun `a failed renewal with no change of channels waits the minute`() = runTest {
        whenever(keystoreManager.getAccessToken()).thenReturn("v4.public.old")
        whenever(keystoreManager.getAccessTokenExpiresAt()).thenReturn(0L)
        whenever(deviceReauth.recover("v4.public.old")).thenReturn(false)
        backgroundScope.launch { manager.keepFresh() }
        advanceTimeBy(accessRetrySecs() * 1000 - 1)
        verify(deviceReauth, times(1)).recover("v4.public.old")

        advanceTimeBy(2)
        verify(deviceReauth, times(2)).recover("v4.public.old")
    }

    // ── loadSession (format guard, §13.5) ────────────────────────────────────

    @Test
    fun `loadSession returns false when no token is cached`() {
        whenever(keystoreManager.getAccessToken()).thenReturn(null)

        assertFalse(manager.loadSession())

        assertEquals(AuthSessionManager.AuthSessionState.UNKNOWN, manager.state.value)
        verify(keystoreManager, never()).clearTokens()
    }

    @Test
    fun `loadSession clears session on non-Paseto token`() {
        // A legacy JWT-shaped string must be treated as corruption (§13.5).
        whenever(keystoreManager.getAccessToken()).thenReturn("eyJhbGciOiJSUzI1NiJ9.payload.sig")

        assertFalse(manager.loadSession())

        verify(keystoreManager).clearTokens()
        assertEquals(AuthSessionManager.AuthSessionState.INVALIDATED, manager.state.value)
    }

    @Test
    fun `loadSession accepts a valid Paseto token`() {
        whenever(keystoreManager.getAccessToken()).thenReturn(buildPasetoToken(USER_ID))
        whenever(keystoreManager.getUserId()).thenReturn(USER_ID)
        whenever(keystoreManager.getDeviceId()).thenReturn(DEVICE_ID)

        assertTrue(manager.loadSession())

        assertEquals(AuthSessionManager.AuthSessionState.AUTHENTICATED, manager.state.value)
        assertEquals(USER_ID, manager.userId)
        assertEquals(DEVICE_ID, manager.deviceId)
    }

    @Test
    fun `loadSession recovers userId from sub claim when missing`() {
        whenever(keystoreManager.getAccessToken()).thenReturn(buildPasetoToken(USER_ID))
        whenever(keystoreManager.getUserId()).thenReturn(null)

        assertTrue(manager.loadSession())

        assertEquals(USER_ID, manager.userId)
        verify(keystoreManager).saveUserId(USER_ID)
    }

    // ── withAuthRetry ────────────────────────────────────────────────────────

    @Test
    fun `withAuthRetry returns on first success without renewing`() = runTest {
        val result = manager.withAuthRetry { "ok" }

        assertEquals("ok", result)
        verify(deviceReauth, never()).recover(org.mockito.kotlin.any())
    }

    /**
     * The 2026-12-02 outage: the server refused a token still valid here. The call signs the device
     * in with its key and retries once. Mutation: retry without renewing, or throw — reddens.
     */
    @Test
    fun `withAuthRetry signs in with the device key and retries once`() = runTest {
        whenever(keystoreManager.getAccessToken()).thenReturn("v4.public.x")
        whenever(keystoreManager.getAccessTokenExpiresAt()).thenReturn(Long.MAX_VALUE)
        whenever(deviceReauth.recover("v4.public.x")).thenReturn(true)

        var calls = 0
        val result = manager.withAuthRetry {
            calls++
            if (calls == 1) throw StatusRuntimeException(Status.UNAUTHENTICATED)
            "recovered-ok"
        }

        assertEquals("recovered-ok", result)
        assertEquals("call must be retried exactly once", 2, calls)
        verify(deviceReauth).recover("v4.public.x")
        verify(keystoreManager, never()).clearTokens()
        assertEquals(AuthSessionManager.AuthSessionState.AUTHENTICATED, manager.state.value)
    }

    /**
     * Two calls refused together: the first one's sign-in lands before the second one's refusal is
     * read. The second names the token it carried, so it finds it replaced and goes again with the
     * new one, instead of holding the new token as refused (rule 5). Mutation: read the token after
     * the refusal — `recover("v4.public.new")`, a second sign-in, held within the minute.
     */
    @Test
    fun `withAuthRetry names the token the call carried, not the one held after the refusal`() = runTest {
        var held = "v4.public.old"
        whenever(keystoreManager.getAccessToken()).thenAnswer { held }
        whenever(deviceReauth.recover("v4.public.old")).thenReturn(true)

        var calls = 0
        val result = manager.withAuthRetry {
            calls++
            if (calls == 1) {
                held = "v4.public.new" // a parallel call's sign-in landed meanwhile
                throw StatusRuntimeException(Status.UNAUTHENTICATED)
            }
            "ok"
        }

        assertEquals("ok", result)
        verify(deviceReauth).recover("v4.public.old")
        verify(deviceReauth, never()).recover("v4.public.new")
    }

    @Test
    fun `withAuthRetry rethrows the original error when the sign-in fails`() = runTest {
        whenever(keystoreManager.getAccessToken()).thenReturn("v4.public.x")
        whenever(deviceReauth.recover("v4.public.x")).thenReturn(false)

        val original = StatusRuntimeException(Status.UNAUTHENTICATED)
        var thrown: StatusRuntimeException? = null
        try {
            manager.withAuthRetry<Unit> { throw original }
        } catch (e: StatusRuntimeException) {
            thrown = e
        }

        assertTrue("original error must propagate", thrown === original)
        verify(keystoreManager, never()).clearTokens()
    }

    @Test
    fun `withAuthRetry rethrows non-auth grpc errors without renewing`() = runTest {
        try {
            manager.withAuthRetry<Unit> { throw StatusRuntimeException(Status.INTERNAL) }
            fail("expected StatusRuntimeException")
        } catch (_: StatusRuntimeException) {
            // expected
        }

        verify(deviceReauth, never()).recover(org.mockito.kotlin.any())
    }

    // ── onAuthenticated / clearSession ───────────────────────────────────────

    @Test
    fun `onAuthenticated exposes cached ids and state`() {
        manager.onAuthenticated(USER_ID, DEVICE_ID)

        assertEquals(USER_ID, manager.userId)
        assertEquals(DEVICE_ID, manager.deviceId)
        assertEquals(AuthSessionManager.AuthSessionState.AUTHENTICATED, manager.state.value)
    }

    @Test
    fun `clearSession wipes tokens and drops cached userId`() {
        manager.onAuthenticated(USER_ID, DEVICE_ID)

        manager.clearSession()

        verify(keystoreManager).clearTokens()
        assertNull(manager.userId)
        assertEquals(AuthSessionManager.AuthSessionState.INVALIDATED, manager.state.value)
    }

    // ── ensureFresh (nothing refreshed a token before 2026-09-29) ───────────

    /** The device-log case: a token that expired overnight. Mutation: return true early. */
    @Test
    fun `an expired token is renewed before anything uses it`() = runTest {
        whenever(keystoreManager.getAccessToken()).thenReturn("v4.public.x")
        whenever(keystoreManager.getAccessTokenExpiresAt()).thenReturn(900L)
        whenever(deviceReauth.recover("v4.public.x")).thenReturn(true)

        assertTrue(manager.ensureFresh(nowSeconds = 1_000L))
        verify(deviceReauth).recover("v4.public.x")
    }

    @Test
    fun `a fresh token is left alone`() = runTest {
        whenever(keystoreManager.getAccessToken()).thenReturn("v4.public.x")
        whenever(keystoreManager.getAccessTokenExpiresAt()).thenReturn(10_000L)

        assertTrue(manager.ensureFresh(nowSeconds = 1_000L))
        verify(deviceReauth, never()).recover(org.mockito.kotlin.any())
    }

    /**
     * Once per start the token is renewed with time left: it is where a removed device hears it
     * (TODO 126); a 24-hour token otherwise kept it from hearing for a day. Mutation: ignore force — reddens.
     */
    @Test
    fun `a forced renewal goes out with time left`() = runTest {
        whenever(keystoreManager.getAccessToken()).thenReturn("v4.public.x")
        whenever(keystoreManager.getAccessTokenExpiresAt()).thenReturn(10_000L)
        whenever(deviceReauth.recover("v4.public.x")).thenReturn(true)

        assertTrue(manager.ensureFresh(nowSeconds = 1_000L, force = true))
        verify(deviceReauth).recover("v4.public.x")
    }

    /** A background renewal that fails must not wipe the session. Mutation: clear on failure — reddens. */
    @Test
    fun `a failed renewal reports false and clears nothing`() = runTest {
        whenever(keystoreManager.getAccessToken()).thenReturn("v4.public.x")
        whenever(keystoreManager.getAccessTokenExpiresAt()).thenReturn(null)
        whenever(deviceReauth.recover("v4.public.x")).thenReturn(false)

        assertFalse(manager.ensureFresh(nowSeconds = 1_000L))
        verify(keystoreManager, never()).clearTokens()
    }

    private companion object {
        const val USER_ID = "3f6f1c44-2c3a-4f5e-9c7d-1a2b3c4d5e6f"
        const val DEVICE_ID = "0123456789abcdef0123456789abcdef"

        /** Builds a structurally valid `v4.public` token: nonce(32) || JSON claims || signature(64). */
        fun buildPasetoToken(sub: String): String {
            val nonce = ByteArray(32) { 0x01 }
            val message = """{"sub":"$sub","jti":"j","exp":1,"iat":1,"iss":"construct-server"}"""
                .toByteArray(Charsets.UTF_8)
            val signature = ByteArray(64) { 0x02 }
            val payload = nonce + message + signature
            return "v4.public." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload)
        }
    }
}
