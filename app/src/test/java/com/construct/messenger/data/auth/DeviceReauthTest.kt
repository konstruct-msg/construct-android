package com.construct.messenger.data.auth

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import shared.proto.services.v1.AuthServiceGrpcKt.AuthServiceCoroutineStub
import shared.proto.services.v1.AuthServiceOuterClass.AuthTokensResponse
import shared.proto.services.v1.AuthServiceOuterClass.AuthenticateDeviceResponse

/** TODO 171: a device whose refresh token was refused signs in again with its key. **Canon:** iOS `DeviceAuthCoordinator`. */
class DeviceReauthTest {
    private val cryptoManager: CryptoManager = mock()
    private val grpcClient: GrpcClient = mock()
    private val keystore: KeystoreManager = mock()
    private val authStub: AuthServiceCoroutineStub = mock()
    private val removal = DeviceRemoval()
    private var now = 1_000_000L
    private val reauth = DeviceReauth(cryptoManager, grpcClient, keystore, removal) { now }

    private val tokens = AuthTokensResponse.newBuilder().setUserId(USER).setAccessToken("new").setRefreshToken("r").build()

    @Before
    fun setUp() {
        whenever(grpcClient.auth).thenReturn(authStub)
        whenever(grpcClient.veilPort).thenReturn(null)
        whenever(cryptoManager.signWithDeviceKey(any())).thenReturn(byteArrayOf(1))
        whenever(keystore.getAccessToken()).thenReturn(OLD)
        whenever(keystore.getDeviceId()).thenReturn(DEVICE)
        whenever(keystore.getUserId()).thenReturn(USER)
    }

    private suspend fun answers() {
        whenever(authStub.authenticateDevice(any(), any())).thenReturn(AuthenticateDeviceResponse.newBuilder().setTokens(tokens).build())
    }

    /** The tester's case. Mutation: drop the save — nothing changes on the device. */
    @Test
    fun `a refused refresh is followed by a sign-in that keeps its tokens`() = runTest {
        answers()
        assertTrue(reauth.recover(OLD))
        verify(keystore).saveTokens(tokens, DEVICE)
        // The running core signs; a new bootstrap core beside the orchestrator would be wrong.
        verify(cryptoManager, never()).loadOrCreate(any())
    }

    /** Mutation: skip the check — every racer after the first signs in again. */
    @Test
    fun `a token replaced meanwhile is not signed in again`() = runTest {
        answers()
        whenever(keystore.getAccessToken()).thenReturn("replaced")
        assertTrue(reauth.recover(OLD))
        verify(authStub, never()).authenticateDevice(any(), any())
    }

    /** Mutation: no interval — every stream retry and VEIL start would sign in. */
    @Test
    fun `at most one attempt a minute`() = runTest {
        whenever(authStub.authenticateDevice(any(), any())).thenThrow(io.grpc.Status.UNAVAILABLE.asRuntimeException())
        assertFalse(reauth.recover(OLD))
        now += 59_000
        assertFalse(reauth.recover(OLD))
        verify(authStub, times(1)).authenticateDevice(any(), any())
        now += 1_000
        assertFalse(reauth.recover(OLD))
        verify(authStub, times(2)).authenticateDevice(any(), any())
    }

    /**
     * New channels may try at once: the renewal is this sign-in, and the first one at start-up
     * goes before the VEIL tunnel is up (TODO 173). Mutation: throttle regardless of channels — reddens.
     */
    @Test
    fun `new channels may try again within the minute`() = runTest {
        whenever(authStub.authenticateDevice(any(), any())).thenThrow(io.grpc.Status.UNAVAILABLE.asRuntimeException())
        whenever(grpcClient.generation).thenReturn(1L)
        assertFalse(reauth.recover(OLD))
        now += 5_000
        whenever(grpcClient.generation).thenReturn(2L)
        assertFalse(reauth.recover(OLD))
        verify(authStub, times(2)).authenticateDevice(any(), any())
    }

    /**
     * Nothing builds a `RefreshTokenRequest`: a renewal is this sign-in. Server #202 refuses every
     * refresh token, and the step after it removes the RPC — a call left anywhere would then get
     * UNIMPLEMENTED, which nothing reads as "sign in" (vault decisions/access-renews-by-device-signature,
     * "Выкат 2026-12-02"). Mutation: build one in any main source — reddens.
     */
    @Test
    fun `nothing calls the refresh RPC`() {
        val sources = java.io.File("src/main/java").walkTopDown().filter { it.extension == "kt" }.toList()
        assertTrue("the walk found the app's sources", sources.size > 100)
        val callers = sources.filter { it.readText().contains("RefreshTokenRequest") }.map { it.name }
        org.junit.Assert.assertEquals(emptyList<String>(), callers)
    }

    /** Mutation: wipe before the call — a refusal a relay forged would cost the session. */
    @Test
    fun `a failed sign-in keeps the stored tokens`() = runTest {
        whenever(authStub.authenticateDevice(any(), any())).thenThrow(io.grpc.Status.UNAUTHENTICATED.asRuntimeException())
        assertFalse(reauth.recover(OLD))
        verify(keystore, never()).clearTokens()
        verify(keystore, never()).saveTokens(any(), any())
    }

    @Test
    fun `tokens for another account are not taken`() = runTest {
        answers()
        whenever(keystore.getUserId()).thenReturn("someone-else")
        assertFalse(reauth.recover(OLD))
        verify(keystore, never()).saveTokens(any(), any())
    }

    /** Mutation: drop the `heard` — a removed device lives on with every call refused. */
    @Test
    fun `a removal heard over direct TLS erases the device`() = runTest {
        whenever(authStub.authenticateDevice(any(), any())).thenThrow(refusedWith("1"))
        assertFalse(reauth.recover(OLD))
        assertTrue(removal.removed.value)
    }

    @Test
    fun `a removal heard through VEIL does not`() = runTest {
        whenever(grpcClient.veilPort).thenReturn(40_000)
        whenever(authStub.authenticateDevice(any(), any())).thenThrow(refusedWith("1"))
        assertFalse(reauth.recover(OLD))
        assertFalse(removal.removed.value)
    }

    private fun refusedWith(number: String): io.grpc.StatusRuntimeException =
        io.grpc.Status.UNAUTHENTICATED.withDescription("Device is inactive").asRuntimeException(
            io.grpc.Metadata().apply {
                put(io.grpc.Metadata.Key.of("construct-device-refusal", io.grpc.Metadata.ASCII_STRING_MARSHALLER), number)
            },
        )

    private companion object {
        const val OLD = "v4.public.old"
        const val DEVICE = "device-1"
        const val USER = "user-1"
    }
}
