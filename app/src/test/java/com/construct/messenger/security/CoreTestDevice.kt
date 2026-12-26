package com.construct.messenger.security

import com.construct.messenger.service.SessionManager.PeerBundle
import uniffi.construct_core.BinaryKeyBundle
import uniffi.construct_core.DeviceLinkEvidence
import uniffi.construct_core.OrchestratorCore
import uniffi.construct_core.SenderCertificate
import uniffi.construct_core.createOrchestratorCoreFromKeys
import uniffi.construct_core.deriveDeviceId
import uniffi.construct_core.generatePrivateKeys
import uniffi.construct_core.historyQrFingerprint
import uniffi.construct_core.registrationBundleFieldsFromKeys
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.Signature

/** A device with real keys from the core, and its bundle as the directory would serve it. */
internal class CoreTestDevice private constructor(val core: OrchestratorCore, val id: String, val bundle: BinaryKeyBundle) {

    fun served(certificate: ByteArray? = null, accountId: String = ACCOUNT) =
        PeerBundle(accountId = accountId, deviceId = id, identityPublic = bundle.identityPublic, bundle = bundle, deviceCertificate = certificate)

    /** `history_qr_fingerprint` of this device's keys — the `fp` its flow B QR carries. */
    val fingerprint: ByteArray get() = historyQrFingerprint(bundle.identityPublic, bundle.hybridIdentityKey!!)

    /** This device vouches for [subject] in flow B: the fingerprint from the QR names the directory's keys. */
    fun vouch(subject: CoreTestDevice): ByteArray =
        core.issueDeviceCertificate(PeerDeviceVetting.subjectKeys(subject.served())!!, DeviceLinkEvidence.QrFingerprint(subject.fingerprint))

    /**
     * [bundle] with the Kyber prekey a session opens on: without one the initiator refuses it
     * (`PQ_REQUIRED`). iOS `pqxdhTestBundle`.
     */
    fun pqxdhBundle(): BinaryKeyBundle {
        val spk = core.currentKyberSpkUpload() ?: run {
            core.beginKyberSpkRotation()
            core.commitKyberSpkRotation()
            core.currentKyberSpkUpload()!!
        }
        val now = (System.currentTimeMillis() / 1000).toULong()
        return bundle.copy(
            spkUploadedAt = now,
            spkRotationEpoch = 1u,
            kyberSpkUploadedAt = now,
            kyberSpkRotationEpoch = 1u,
            kyberPreKeyPublic = spk.publicKey,
            kyberPreKeyId = spk.keyId,
            kyberPreKeyCreatedAt = spk.createdAt,
            kyberPreKeySignature = spk.signature,
            kyberPreKeyHybridSignature = spk.hybridSignature,
        )
    }

    /** A session this device and [peer] have both spoken on: their messages to us carry no handshake. */
    fun openSessionFrom(peer: CoreTestDevice, server: TestCertificateServer) {
        peer.core.reopenSession(id, pqxdhBundle())
        val first = peer.core.encryptToWire(id, "first".toByteArray())
        core.setTrustedServerKeys(listOf(server.verifyingKey))
        core.initReceivingSessionFromWirePayload(server.certificate(peer), first)
        peer.core.decryptWirePayload(id, core.encryptToWire(peer.id, "reply".toByteArray()))
    }

    companion object {
        const val ACCOUNT = "e7a4e3d2-0000-4000-8000-000000000001"

        fun create(): CoreTestDevice {
            val keys = generatePrivateKeys()
            val fields = registrationBundleFieldsFromKeys(keys)
            val id = deriveDeviceId(fields.identityPublic)
            val core = createOrchestratorCoreFromKeys(keys, id)
            val hybrid = core.ensureHybridSignatureKey()
            val binding = core.signWithDeviceKey(core.buildHybridIdentityBindMessage(hybrid))
            val bundle = BinaryKeyBundle(
                identityPublic = fields.identityPublic,
                signedPrekeyPublic = fields.signedPrekeyPublic,
                signature = fields.signature,
                verifyingKey = fields.verifyingKey,
                suiteId = fields.suiteId,
                oneTimePrekeyPublic = null,
                oneTimePrekeyId = null,
                spkUploadedAt = 0uL,
                spkRotationEpoch = 0u,
                kyberSpkUploadedAt = 0uL,
                kyberSpkRotationEpoch = 0u,
                kyberPreKeyPublic = null,
                kyberOneTimePrekeyPublic = null,
                kyberOneTimePrekeyId = null,
                hybridIdentityKey = hybrid,
                hybridIdentitySignature = binding,
            )
            return CoreTestDevice(core, id, bundle)
        }
    }
}

/**
 * Signs sender certificates as `identity-service` does: Ed25519 over account, domain, identity key,
 * device, issued, expires (big-endian). iOS `TestCertificateServer`.
 */
internal class TestCertificateServer {
    private val key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    /** The raw key: the last 32 bytes of its X.509 form. */
    val verifyingKey: ByteArray = key.public.encoded.takeLast(32).toByteArray()

    fun certificate(device: CoreTestDevice, account: String = CoreTestDevice.ACCOUNT): SenderCertificate {
        val issued = System.currentTimeMillis() / 1000
        val expires = issued + 86_400
        val identity = device.bundle.identityPublic
        val payload = account.toByteArray() + DOMAIN.toByteArray() + identity + device.id.toByteArray() +
            ByteBuffer.allocate(16).putLong(issued).putLong(expires).array()
        val signature = Signature.getInstance("Ed25519").run { initSign(key.private); update(payload); sign() }
        return SenderCertificate(account, DOMAIN, identity, device.id, issued, expires, signature, ByteArray(0), ByteArray(0))
    }

    private companion object {
        const val DOMAIN = "test.example"
    }
}
