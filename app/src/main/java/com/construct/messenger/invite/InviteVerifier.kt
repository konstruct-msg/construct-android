package com.construct.messenger.invite

import com.construct.messenger.diagnostics.Log
import com.construct.messenger.data.api.GrpcClient
import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton
import shared.proto.services.v1.KeyServiceOuterClass.GetPreKeyBundleRequest
import uniffi.construct_core.Invite
import uniffi.construct_core.inviteCheckTime
import uniffi.construct_core.inviteParse
import uniffi.construct_core.inviteVerify

data class VerifiedInvite(
    val invite: Invite,
    val identityPublic: ByteArray,
    val verifyingKey: ByteArray,
)

/**
 * Reads and verifies a contact invite. The format and every check — its life, that the device the
 * server names for the inviter is the one that signed, the signature over the address — are the
 * core's (`inviteParse`, `inviteVerify`, construct-core 0.88); this fetches the inviter's keys and
 * keeps a per-process replay guard.
 */
@Singleton
class InviteVerifier @Inject constructor(
    private val grpcClient: GrpcClient,
) {
    private val usedJtis = Collections.synchronizedSet(mutableSetOf<String>())

    fun decode(raw: String): Invite = fromCore { inviteParse(raw) }

    suspend fun verify(invite: Invite): VerifiedInvite {
        val nowEpochSec = System.currentTimeMillis() / 1000
        // Before the bundle fetch: an expired invite costs no round-trip.
        fromCore { inviteCheckTime(invite, nowEpochSec) }
        if (!usedJtis.add(invite.jti)) throw InviteException.AlreadyUsed

        val response = try {
            val req = GetPreKeyBundleRequest.newBuilder()
                .setUserId(invite.uuid)
                .setConsumeOneTimePrekey(false)
                .setDeviceId(invite.deviceId)
            grpcClient.sealedKey.getPreKeyBundle(req.build())
        } catch (e: Exception) {
            usedJtis.remove(invite.jti)
            Log.w(TAG, "public key fetch failed for ${invite.uuid.take(8)}…", e)
            throw InviteException.PublicKeyFetchFailed
        }

        val verifyingKey = response.verifyingKey.toByteArray()
        val identityPublic = response.bundle.identityKey.toByteArray()
        if (verifyingKey.isEmpty() || identityPublic.isEmpty()) {
            usedJtis.remove(invite.jti)
            throw InviteException.PublicKeyFetchFailed
        }
        try {
            fromCore { inviteVerify(invite, verifyingKey, identityPublic, nowEpochSec) }
        } catch (e: InviteException) {
            usedJtis.remove(invite.jti)
            throw e
        }
        return VerifiedInvite(invite, identityPublic, verifyingKey)
    }

    private companion object {
        const val TAG = "InviteVerifier"
    }
}
