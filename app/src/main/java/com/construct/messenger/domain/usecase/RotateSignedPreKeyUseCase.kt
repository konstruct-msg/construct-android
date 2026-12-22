package com.construct.messenger.domain.usecase

import android.content.Context
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.crypto.KyberPrekeyService
import com.construct.messenger.crypto.toSignedProto
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.KeystoreManager
import com.google.protobuf.ByteString
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import shared.proto.services.v1.KeyServiceOuterClass.RotateSignedPreKeyRequest
import shared.proto.services.v1.KeyServiceOuterClass.SignedPreKeyRotationReason
import shared.proto.services.v1.KeyServiceOuterClass.SignedPreKeyUpload

/**
 * Weekly SPK rotation: the classic SPK and the Kyber SPK (ML-KEM-1024) together, in one
 * `RotateSignedPreKey`, each with its hybrid signature so the server stores them atomically with
 * the keys — never a rotated key without the signature initiators require.
 *
 * **Canon:** iOS `PreKeyRotationService.performAtomicRotation` (7-day interval).
 *
 * Waits for the first Kyber publish ([KyberPrekeyService.publishIfNeeded]): until the hybrid
 * identity is on the server it cannot verify the hybrid signatures, and a rotation without them
 * would clear the ones the bundle needs.
 *
 * In two steps (vault `decisions/signed-prekey-is-saved-before-it-is-sent.md`): the core offers both
 * keys, they are saved, then sent, and they become current when the server took them. A request that
 * failed or was not answered leaves nothing to undo: the bundle has the old keys, the new ones open
 * whatever is written to them, and the next attempt sends the same ones. Until 2026-12-22 the saved
 * keys were put back under the core here, and a key the server had taken was lost with it (449).
 *
 * A Kyber key the server refused itself is given up: it stored nothing and would refuse it again.
 */
@Singleton
class RotateSignedPreKeyUseCase @Inject constructor(
    @ApplicationContext context: Context,
    private val cryptoManager: CryptoManager,
    private val grpcClient: GrpcClient,
    private val keystoreManager: KeystoreManager,
    private val kyberPrekeys: KyberPrekeyService,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    suspend fun rotateIfNeeded() {
        val deviceId = keystoreManager.getDeviceId() ?: return
        if (!cryptoManager.isMessagingReady) return
        val last = prefs.getLong(KEY_LAST, 0L)
        if (System.currentTimeMillis() - last < INTERVAL_MS) return
        if (!kyberPrekeys.isHybridIdentityPublished(deviceId)) {
            Log.i(TAG, "SPK rotation waits for the first Kyber publish")
            return
        }
        try {
            val rotation = cryptoManager.beginSpkRotation()
            if (!save()) error("new keys not saved — nothing sent")
            val classic = rotation.classic
            val kyber = rotation.kyber
            val request = RotateSignedPreKeyRequest.newBuilder()
                .setDeviceId(deviceId)
                .setNewSignedPreKey(
                    SignedPreKeyUpload.newBuilder()
                        .setKeyId(classic.keyId.toInt())
                        .setPublicKey(ByteString.copyFrom(classic.publicKey))
                        .setSignature(ByteString.copyFrom(classic.signature)),
                )
                .setNewKyberSignedPreKey(kyber.toSignedProto())
                .setSignedPreKeyHybridSignature(ByteString.copyFrom(classic.hybridSignature))
                .setKyberSignedPreKeyHybridSignature(ByteString.copyFrom(kyber.hybridSignature))
                .setReason(SignedPreKeyRotationReason.SIGNED_PRE_KEY_ROTATION_REASON_SCHEDULED)
                .build()
            val response = grpcClient.key.rotateSignedPreKey(request)
            if (!response.success) error("server rejected SPK rotation")
            if (!cryptoManager.commitSpkRotation(classic.keyId, kyber.keyId)) {
                Log.w(TAG, "keyId=${classic.keyId} was not pending any more — confirmed before")
            }
            kyberPrekeys.recordPublished(deviceId, kyber.keyId)
            // Not recorded as done when not saved: a restart comes back with both keys pending, and
            // the next attempt sends them again and confirms them.
            if (!save()) error("rotation confirmed but not saved")
            prefs.edit().putLong(KEY_LAST, System.currentTimeMillis()).apply()
            Log.i(TAG, "SPK rotated classic keyId=${classic.keyId} kyber keyId=${kyber.keyId}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "SPK rotation failed — the next attempt sends the same keys", e)
            if (KyberPrekeyService.isKyberSpkRejection(e) && cryptoManager.isMessagingReady) {
                runCatching {
                    cryptoManager.rollbackKyberSpkRotation()
                    kyberPrekeys.persist()
                }
            }
        }
    }

    /** Both records: the classic key is in the private keys, the Kyber one in its own. */
    private fun save(): Boolean =
        keystoreManager.savePrivateKeys(cryptoManager.exportPrivateKeys()) && kyberPrekeys.persist()

    private companion object {
        const val TAG = "RotateSpk"
        const val PREFS = "construct_spk"
        const val KEY_LAST = "last_rotation_ms"
        const val INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
    }
}
