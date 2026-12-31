package com.construct.messenger.devicelink

import com.construct.messenger.security.PeerDeviceVetting
import com.construct.messenger.service.SessionManager.PeerBundle
import com.google.protobuf.ByteString
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import shared.proto.core.v1.Crypto
import shared.proto.services.v1.AuthServiceOuterClass
import shared.proto.services.v1.KeyServiceOuterClass.AccountKeyHint
import shared.proto.services.v1.KeyServiceOuterClass.GetAccountKeyResponse
import uniffi.construct_core.AccountKeyRoot
import uniffi.construct_core.AccountKeyUpload
import uniffi.construct_core.DeviceCertKeys
import uniffi.construct_core.OfferedAccountDevice
import uniffi.construct_core.OfferedAccountKey
import uniffi.construct_core.OfferedPeerDevice
import uniffi.construct_core.OwnAccountListing

/** The account key an answer with devices names: enough to tell whether it is one already looked at. */
data class NamedAccountKey(val generation: UInt, val fingerprint: ByteString) {
    constructor(hint: AccountKeyHint) : this(hint.generation.toUInt(), hint.fingerprint)
}

/** The devices of an account as the directory lists them, and the key named beside them. */
class AccountBundles(val devices: List<PeerBundle>, val accountKey: NamedAccountKey?)

/** What a device and the account's key say of each other. */
class AccountSignatures(val byAccount: ByteArray?, val overAccount: ByteArray?)

/**
 * What the server lists for an account: its key, its devices, and what each says of the other.
 * Nothing here is believed; the core checks every signature. **Canon:** iOS `AccountKeyListing`.
 */
class AccountKeyListing(
    val bundles: List<PeerBundle>,
    val key: OfferedAccountKey?,
    /** By device id, for the devices that have a signature of theirs or over them. */
    private val signatures: Map<String, AccountSignatures>,
) {
    constructor(bundles: List<PeerBundle>, answer: GetAccountKeyResponse) : this(
        bundles,
        if (answer.hasKey()) answer.key.toOffered() else null,
        answer.devicesList.associate { member ->
            member.deviceId to AccountSignatures(
                byAccount = if (member.hasSignedByAccount()) member.signedByAccount.toByteArray() else null,
                overAccount = if (member.hasSignsAccount()) member.signsAccount.toByteArray() else null,
            )
        },
    )

    /**
     * The devices the way the core reads them, none left out: one with no hybrid key has an app
     * from before it, and goes in with the key empty.
     */
    val devices: List<OfferedAccountDevice>
        get() = bundles.map { entry ->
            val keys = PeerDeviceVetting.subjectKeys(entry)
                ?: DeviceCertKeys(entry.bundle.identityPublic, entry.bundle.verifyingKey, ByteArray(0), ByteArray(0))
            val said = signatures[entry.deviceId]
            OfferedAccountDevice(
                device = OfferedPeerDevice(entry.deviceId, keys, entry.deviceCertificate),
                signedByAccount = said?.byAccount,
                signsAccount = said?.overAccount,
            )
        }

    /**
     * The devices that can be judged as a contact's: one with no hybrid key can open no session
     * yet, and waits for the answer that brings it.
     */
    val judgedDevices: List<OfferedAccountDevice> get() = devices.filter { it.device.keys.hybridPublic.isNotEmpty() }

    fun own(accountId: String, address: ByteArray?, pins: ByteArray?): OwnAccountListing =
        OwnAccountListing(accountId = accountId, address = address, key = key, devices = devices, pins = pins)

    class ChangesWhileRead : Exception("the account's key changes while it is read")

    companion object {
        private const val READS = 3

        /**
         * The devices and the key come in two answers. Devices listed with one key are not read
         * beside another: a key that was replaced in between took devices off with it.
         */
        suspend fun fetch(
            bundles: suspend () -> AccountBundles,
            key: suspend () -> GetAccountKeyResponse,
        ): AccountKeyListing {
            repeat(READS) {
                val (listed, answer) = coroutineScope {
                    val devices = async { bundles() }
                    val named = async { key() }
                    devices.await() to named.await()
                }
                val given = if (answer.hasKey()) answer.key.generation.toUInt() else null
                if (listed.accountKey?.generation == given) return AccountKeyListing(listed.devices, answer)
            }
            throw ChangesWhileRead()
        }
    }
}

private fun Crypto.AccountKey.toOffered() = OfferedAccountKey(
    generation = generation.toUInt(),
    publicKey = publicKey.toByteArray(),
    root = if (hasRoot()) AccountKeyRoot(root.recoveryPublic.toByteArray(), root.signature.toByteArray()) else null,
)

/** What the core gives to upload, on the wire. */
internal fun AccountKeyUpload.toWire(): AuthServiceOuterClass.AccountKeyUpload {
    val made = this
    return AuthServiceOuterClass.AccountKeyUpload.newBuilder().apply {
        key = Crypto.AccountKey.newBuilder().apply {
            generation = made.generation.toInt()
            publicKey = ByteString.copyFrom(made.publicKey)
            made.root?.let {
                root = Crypto.AccountKeyRoot.newBuilder()
                    .setRecoveryPublic(ByteString.copyFrom(it.recoveryPublic))
                    .setSignature(ByteString.copyFrom(it.signature))
                    .build()
            }
        }.build()
        made.devices.forEach {
            addDevices(
                AuthServiceOuterClass.AccountKeySignature.newBuilder()
                    .setDeviceId(it.deviceId)
                    .setSignature(ByteString.copyFrom(it.signature)),
            )
        }
        made.membership?.let { membership = ByteString.copyFrom(it) }
    }.build()
}
