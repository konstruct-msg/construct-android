package com.construct.messenger.service

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.PeerDeviceRecord
import com.construct.messenger.data.local.PeerDeviceRegistry
import com.construct.messenger.security.PeerDeviceVetting
import com.google.protobuf.ByteString
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import shared.proto.services.v1.KeyServiceGrpcKt.KeyServiceCoroutineStub
import shared.proto.services.v1.KeyServiceOuterClass.DevicePreKeyBundle
import shared.proto.services.v1.KeyServiceOuterClass.GetPreKeyBundleResponse
import shared.proto.services.v1.KeyServiceOuterClass.GetPreKeyBundlesResponse
import shared.proto.services.v1.KeyServiceOuterClass.PreKeyBundle

/**
 * Covers [SessionManager.bundleForOpenSession]'s `PreKeyBundle.toBinaryKeyBundle()` mapper
 * indirectly (through the public entry point) since it's the riskiest hand-written part of
 * the gRPC integration: 14 fields, several optional, no compiler help if a field is dropped.
 */
class SessionManagerTest {

    private val cryptoManager: CryptoManager = mock()
    private val grpcClient: GrpcClient = mock()
    private val userDao: ContactStore = mock()
    private val peerDeviceRegistry: PeerDeviceRegistry = mock()
    private val keyStub: KeyServiceCoroutineStub = mock()
    private val atRisk = com.construct.messenger.data.local.InMemoryAtRiskSessionStore()

    private lateinit var sessionManager: SessionManager

    @Before
    fun setUp() {
        // Only the token-free stub: a bundle fetched with a token names who is about to write to
        // whom (BF-1). Mutation that reddens every init test: fetch through `grpcClient.key`.
        whenever(grpcClient.sealedKey).thenReturn(keyStub)
        sessionManager = SessionManager(cryptoManager, grpcClient, userDao, peerDeviceRegistry, mock(), mock(), atRisk, dagger.Lazy { mock() })
    }

    /**
     * The core plans over the whole set, and what it names comes back with its own key.
     * Mutations: plan over one device; return every known device.
     */
    @Test
    fun controlTargets_areTheKnownDevicesTheCoreNames() = runTest {
        val ids = listOf("a", "b", "c").map { it.repeat(32) }
        whenever(peerDeviceRegistry.knownDevices("account")).thenReturn(
            ids.mapIndexed { i, id -> PeerDeviceRecord(deviceId = id, accountId = "account", identityPublic = byteArrayOf(i.toByte()), firstSeenAtMs = 0) },
        )
        whenever(cryptoManager.planControl(ids)).thenReturn(listOf(ids[0], ids[2]))

        val targets = sessionManager.controlTargets("account")

        assertEquals(listOf(ids[0], ids[2]), targets.map { it.deviceId })
        assertEquals(listOf(0, 2), targets.map { it.identityPublic.single().toInt() })
    }

    @Test
    fun bundleForOpenSession_mapsRequiredClassicFields_andLeavesOptionalsNull() = runTest {
        val bundle = PreKeyBundle.newBuilder()
            .setIdentityKey(ByteString.copyFrom(byteArrayOf(1, 2, 3)))
            .setSignedPreKey(ByteString.copyFrom(byteArrayOf(4, 5, 6)))
            .setSignedPreKeySignature(ByteString.copyFrom(byteArrayOf(7, 8)))
            .setCryptoSuiteValue(10) // CRYPTO_SUITE_CLASSIC_X25519_CHACHA20
            .setSpkUploadedAt(1_700_000_000L)
            .setSpkRotationEpoch(3)
            .build()
        val response = GetPreKeyBundleResponse.newBuilder()
            .setBundle(bundle)
            .setVerifyingKey(ByteString.copyFrom(byteArrayOf(9, 9)))
            .build()
        whenever(keyStub.getPreKeyBundle(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(response)
        whenever(cryptoManager.deriveDeviceIdFromIdentity(org.mockito.kotlin.any())).thenReturn("11111111111111111111111111111111")
        whenever(peerDeviceRegistry.accountIdForDevice("11111111111111111111111111111111")).thenReturn("contact-1")

        val mapped = sessionManager.bundleForOpenSession("11111111111111111111111111111111")

        assertArrayEquals(byteArrayOf(1, 2, 3), mapped.identityPublic)
        assertArrayEquals(byteArrayOf(4, 5, 6), mapped.signedPrekeyPublic)
        assertArrayEquals(byteArrayOf(7, 8), mapped.signature)
        assertArrayEquals(byteArrayOf(9, 9), mapped.verifyingKey)
        // Proto CRYPTO_SUITE_CLASSIC_X25519_CHACHA20 (=10) maps to the CORE SuiteID 1
        // (CLASSIC) — the raw proto value would be rejected by SuiteID::new.
        assertEquals(1, mapped.suiteId.toInt())
        assertEquals(1_700_000_000UL, mapped.spkUploadedAt)
        assertEquals(3u, mapped.spkRotationEpoch)

        assertNull(mapped.oneTimePrekeyPublic)
        assertNull(mapped.oneTimePrekeyId)
        // An absent proto field reads as absent — never an empty value the core would verify.
        assertNull(mapped.kyberPreKeyPublic)
        assertNull(mapped.kyberPreKeyId)
        assertNull(mapped.kyberPreKeyCreatedAt)
        assertNull(mapped.kyberPreKeySignature)
        assertNull(mapped.kyberPreKeyHybridSignature)
        assertNull(mapped.kyberOneTimePrekeyPublic)
        assertNull(mapped.kyberOneTimePrekeyId)
        assertNull(mapped.kyberOneTimePrekeyCreatedAt)
        assertNull(mapped.kyberOneTimePrekeySignature)
        assertNull(mapped.kyberOneTimePrekeyHybridSignature)
        assertNull(mapped.hybridIdentityKey)
        assertNull(mapped.hybridIdentitySignature)
        assertEquals(0UL, mapped.kyberSpkUploadedAt)
        assertEquals(0u, mapped.kyberSpkRotationEpoch)
    }

    @Test
    fun bundleForOpenSession_mapsOptionalAndKyberFieldsWhenPresent() = runTest {
        val bundle = PreKeyBundle.newBuilder()
            .setIdentityKey(ByteString.copyFrom(byteArrayOf(1)))
            .setSignedPreKey(ByteString.copyFrom(byteArrayOf(2)))
            .setSignedPreKeySignature(ByteString.copyFrom(byteArrayOf(3)))
            .setCryptoSuiteValue(2) // CRYPTO_SUITE_HYBRID_KYBER768_X25519
            .setOneTimePreKey(ByteString.copyFrom(byteArrayOf(4)))
            .setOneTimePreKeyId(42)
            .setSpkUploadedAt(1L)
            .setSpkRotationEpoch(1)
            .setKyberPreKey(ByteString.copyFrom(byteArrayOf(5)))
            .setKyberPreKeyId(11)
            .setKyberPreKeyCreatedAt(1_800_000_000L)
            .setKyberPreKeySignature(ByteString.copyFrom(byteArrayOf(12)))
            .setKyberPreKeyHybridSignature(ByteString.copyFrom(byteArrayOf(13)))
            .setKyberOneTimePreKey(ByteString.copyFrom(byteArrayOf(6)))
            .setKyberOneTimePreKeyId(7)
            .setKyberOneTimePreKeyCreatedAt(1_800_000_060L)
            .setKyberOneTimePreKeySignature(ByteString.copyFrom(byteArrayOf(14)))
            .setKyberOneTimePreKeyHybridSignature(ByteString.copyFrom(byteArrayOf(15)))
            .setHybridIdentityKey(ByteString.copyFrom(byteArrayOf(16)))
            .setHybridIdentitySignature(ByteString.copyFrom(byteArrayOf(17)))
            .setKyberSpkUploadedAt(2_000L)
            .setKyberSpkRotationEpoch(4)
            .build()
        val response = GetPreKeyBundleResponse.newBuilder()
            .setBundle(bundle)
            .setVerifyingKey(ByteString.copyFrom(byteArrayOf(8)))
            .build()
        whenever(keyStub.getPreKeyBundle(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(response)
        whenever(cryptoManager.deriveDeviceIdFromIdentity(org.mockito.kotlin.any())).thenReturn("22222222222222222222222222222222")
        whenever(peerDeviceRegistry.accountIdForDevice("22222222222222222222222222222222")).thenReturn("contact-2")

        val mapped = sessionManager.bundleForOpenSession("22222222222222222222222222222222")

        assertArrayEquals(byteArrayOf(4), mapped.oneTimePrekeyPublic)
        assertEquals(42u, mapped.oneTimePrekeyId)
        // Every field the PQXDH v2 initiator checks survives the conversion: a dropped one would
        // read as "peer not post-quantum" for every peer.
        assertArrayEquals(byteArrayOf(5), mapped.kyberPreKeyPublic)
        assertEquals(11u, mapped.kyberPreKeyId)
        assertEquals(1_800_000_000UL, mapped.kyberPreKeyCreatedAt)
        assertArrayEquals(byteArrayOf(12), mapped.kyberPreKeySignature)
        assertArrayEquals(byteArrayOf(13), mapped.kyberPreKeyHybridSignature)
        assertArrayEquals(byteArrayOf(6), mapped.kyberOneTimePrekeyPublic)
        assertEquals(7u, mapped.kyberOneTimePrekeyId)
        assertEquals(1_800_000_060UL, mapped.kyberOneTimePrekeyCreatedAt)
        assertArrayEquals(byteArrayOf(14), mapped.kyberOneTimePrekeySignature)
        assertArrayEquals(byteArrayOf(15), mapped.kyberOneTimePrekeyHybridSignature)
        assertArrayEquals(byteArrayOf(16), mapped.hybridIdentityKey)
        assertArrayEquals(byteArrayOf(17), mapped.hybridIdentitySignature)
        assertEquals(2_000UL, mapped.kyberSpkUploadedAt)
        assertEquals(4u, mapped.kyberSpkRotationEpoch)
        // Proto CRYPTO_SUITE_HYBRID_KYBER768_X25519 (=2) → core SuiteID 2 (PQ_HYBRID).
        // NEVER 3: PQ_RATCHET is the core's choice for every session, not declared by a bundle.
        assertEquals(2, mapped.suiteId.toInt())
    }

    /**
     * The devices trusted before the answer go to the vetting, not those after it: once it is
     * recorded every device it names is known and none could ever be new. The certificate is
     * carried from the served bundle, and the key the answer names goes with them. Mutations: read
     * `trusted` after `recordAll` — the newcomer is in the trusted list and the alarm can never
     * fire; the named key left out — a contact who restored their account is an alarm.
     */
    @Test
    fun discoverPeerBundles_vetsAgainstTheDevicesKnownBeforeTheAnswer() = runTest {
        val vetting: PeerDeviceVetting = mock()
        val manager = SessionManager(cryptoManager, grpcClient, userDao, peerDeviceRegistry, mock(), vetting, atRisk, dagger.Lazy { mock() })
        val (old, new) = "a".repeat(32) to "b".repeat(32)
        val known = mutableListOf(PeerDeviceRecord(old, "acct", byteArrayOf(1), 0))
        whenever(peerDeviceRegistry.trusted("acct")).thenAnswer { known.map { it.deviceId } }
        whenever(peerDeviceRegistry.recordAll(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenAnswer {
            known += PeerDeviceRecord(new, "acct", byteArrayOf(2), 0)
            Unit
        }
        whenever(cryptoManager.deriveDeviceIdFromIdentity(org.mockito.kotlin.any())).thenAnswer {
            if (it.getArgument<ByteArray>(0).contentEquals(byteArrayOf(1))) old else new
        }
        fun served(identity: Byte, certificate: ByteArray?) = DevicePreKeyBundle.newBuilder()
            .setBundle(PreKeyBundle.newBuilder().setIdentityKey(ByteString.copyFrom(byteArrayOf(identity))))
            .also { b -> certificate?.let { b.setDeviceCertificate(ByteString.copyFrom(it)) } }
            .build()
        whenever(keyStub.getPreKeyBundles(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(
            GetPreKeyBundlesResponse.newBuilder()
                .addBundles(served(1, null))
                .addBundles(served(2, byteArrayOf(7, 7)))
                .setAccountKey(
                    shared.proto.services.v1.KeyServiceOuterClass.AccountKeyHint.newBuilder()
                        .setGeneration(4).setFingerprint(ByteString.copyFrom(byteArrayOf(5))),
                )
                .build(),
        )

        manager.discoverPeerBundles("acct")

        val bundles = argumentCaptor<List<SessionManager.PeerBundle>>()
        val named = argumentCaptor<com.construct.messenger.devicelink.NamedAccountKey>()
        verify(vetting).vet(eq("acct"), bundles.capture(), named.capture(), eq(listOf(old)))
        assertEquals(com.construct.messenger.devicelink.NamedAccountKey(4u, ByteString.copyFrom(byteArrayOf(5))), named.firstValue)
        assertNull(bundles.firstValue[0].deviceCertificate)
        assertArrayEquals(byteArrayOf(7, 7), bundles.firstValue[1].deviceCertificate)
    }

    /** A read that failed judges nothing. Mutation: treat null as an empty list — a first meeting, no alarm. */
    @Test
    fun discoverPeerBundles_judgesNothingWhenTheTrustedDevicesCannotBeRead() = runTest {
        val vetting: PeerDeviceVetting = mock()
        val manager = SessionManager(cryptoManager, grpcClient, userDao, peerDeviceRegistry, mock(), vetting, atRisk, dagger.Lazy { mock() })
        whenever(peerDeviceRegistry.trusted("acct")).thenReturn(null)
        whenever(keyStub.getPreKeyBundles(org.mockito.kotlin.any(), org.mockito.kotlin.any()))
            .thenReturn(GetPreKeyBundlesResponse.getDefaultInstance())

        manager.discoverPeerBundles("acct")

        verify(vetting, org.mockito.kotlin.never()).vet(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.anyOrNull(), org.mockito.kotlin.any())
    }

    /**
     * The bundle that answers `OpenSession` asks the server for a one-time prekey unless the core
     * says the next open with that device goes without one (core 0.64, todo/282). Mutations, one
     * at a time: always consume (the first test reddens); never consume, or ask about another
     * device (the second reddens).
     */
    @Test
    fun bundleForOpenSession_spendsNoOneTimePrekeyTheCoreWillNotUse() = runTest {
        val device = "33333333333333333333333333333333"
        stubBundleFor(device)
        whenever(cryptoManager.opensWithoutOneTimePrekey(device)).thenReturn(true)

        sessionManager.bundleForOpenSession(device)

        assertEquals(false, fetchedRequest().consumeOneTimePrekey)
    }

    @Test
    fun bundleForOpenSession_spendsOneOtherwise() = runTest {
        val device = "33333333333333333333333333333333"
        stubBundleFor(device)
        whenever(cryptoManager.opensWithoutOneTimePrekey(device)).thenReturn(false)
        whenever(cryptoManager.opensWithoutOneTimePrekey(org.mockito.kotlin.argThat { this != device })).thenReturn(true)

        sessionManager.bundleForOpenSession(device)

        assertEquals(true, fetchedRequest().consumeOneTimePrekey)
    }

    /**
     * A first send to an account whose device the registry does not know learns the device from
     * the non-destructive answer, then asks the core for that device's session: no one-time prekey
     * is spent before the core could say «already opening» (todo 305). Mutation: skip the
     * discovery — the send fails with no device.
     */
    @Test
    fun ensureSession_learnsAnUnknownDeviceWithoutSpendingAPrekey() = runTest {
        val device = "55555555555555555555555555555555"
        val bridge: CfeTimerBridge = mock()
        val manager = SessionManager(cryptoManager, grpcClient, userDao, peerDeviceRegistry, mock(), mock(), atRisk, dagger.Lazy { bridge })
        whenever(peerDeviceRegistry.resolveDeviceId("acct")).thenReturn(null, device)
        whenever(peerDeviceRegistry.identityForDevice(device)).thenReturn(byteArrayOf(1))
        whenever(keyStub.getPreKeyBundles(org.mockito.kotlin.any(), org.mockito.kotlin.any()))
            .thenReturn(GetPreKeyBundlesResponse.getDefaultInstance())
        whenever(bridge.needSession(device)).thenReturn(CfeTimerBridge.SessionNeed.OPENED)

        assertEquals(device, manager.ensureSession("acct").deviceId)

        val asked = argumentCaptor<shared.proto.services.v1.KeyServiceOuterClass.GetPreKeyBundlesRequest>()
        verify(keyStub).getPreKeyBundles(asked.capture(), org.mockito.kotlin.any())
        assertEquals(false, asked.firstValue.consumeOneTimePrekey)
        verify(keyStub, org.mockito.kotlin.never()).getPreKeyBundle(org.mockito.kotlin.any(), org.mockito.kotlin.any())
    }

    /**
     * The core opened from a stale bundle (`SessionOpenedAtRisk`): the session is marked under
     * its device and account — the mark Android set itself until 0.77 (todo/282).
     * Mutation: skip the mark.
     */
    @Test
    fun openedAtRisk_marksTheDeviceUnderItsAccount() = runTest {
        val device = "33333333333333333333333333333333"
        whenever(peerDeviceRegistry.accountIdForDevice(device)).thenReturn("acct")

        sessionManager.openedAtRisk(device)

        assertEquals(mapOf(device to "acct"), atRisk.marked.value)
    }

    /** A clean open ends the mark, and only that device's. Mutation: keep the mark on a clean open. */
    @Test
    fun openedCleanly_endsOnlyThatDevicesMark() = runTest {
        val device = "33333333333333333333333333333333"
        atRisk.mark(device, "acct")
        atRisk.mark("44444444444444444444444444444444", "other")

        sessionManager.openedCleanly(device)

        assertEquals(mapOf("44444444444444444444444444444444" to "other"), atRisk.marked.value)
    }

    private suspend fun stubBundleFor(device: String) {
        whenever(peerDeviceRegistry.accountIdForDevice(device)).thenReturn("acct")
        whenever(cryptoManager.deriveDeviceIdFromIdentity(org.mockito.kotlin.any())).thenReturn(device)
        whenever(keyStub.getPreKeyBundle(org.mockito.kotlin.any(), org.mockito.kotlin.any())).thenReturn(
            GetPreKeyBundleResponse.newBuilder()
                .setBundle(PreKeyBundle.newBuilder().setIdentityKey(ByteString.copyFrom(byteArrayOf(1))))
                .build(),
        )
    }

    private suspend fun fetchedRequest(): shared.proto.services.v1.KeyServiceOuterClass.GetPreKeyBundleRequest {
        val request = argumentCaptor<shared.proto.services.v1.KeyServiceOuterClass.GetPreKeyBundleRequest>()
        verify(keyStub).getPreKeyBundle(request.capture(), org.mockito.kotlin.any())
        return request.firstValue
    }

    /** Our own account is never the subject of a warning, and its first answer marks nothing. */
    @Test
    fun discoverOwnDeviceBundles_judgesNothing() = runTest {
        val vetting: PeerDeviceVetting = mock()
        val manager = SessionManager(cryptoManager, grpcClient, userDao, peerDeviceRegistry, mock(), vetting, atRisk, dagger.Lazy { mock() })
        whenever(keyStub.getPreKeyBundles(org.mockito.kotlin.any(), org.mockito.kotlin.any()))
            .thenReturn(GetPreKeyBundlesResponse.getDefaultInstance())

        manager.discoverOwnDeviceBundles("acct")

        verify(peerDeviceRegistry, org.mockito.kotlin.never()).trusted(org.mockito.kotlin.any())
        verify(vetting, org.mockito.kotlin.never()).vet(org.mockito.kotlin.any(), org.mockito.kotlin.any(), org.mockito.kotlin.anyOrNull(), org.mockito.kotlin.any())
    }
}
