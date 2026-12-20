package com.construct.messenger.veil

import android.util.Base64
import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.auth.AuthSessionManager
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.diagnostics.Log
import com.google.protobuf.ByteString
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import shared.proto.services.v1.VeilServiceOuterClass.IssueBootstrapVoucherRequest
import shared.proto.services.v1.VeilServiceOuterClass.IssueVeilCapabilityRequest
import shared.proto.services.v1.VeilServiceOuterClass.IssueVeilCapabilityResponse
import uniffi.construct_core.FrontTicket

/** What [VeilTicketKeeper] needs of the world, so a test can stand in for the keystore and the server. */
interface VeilTicketSource {
    /** Addresses held, newest first. */
    fun addresses(): List<String>

    /** When each ticket for an address ends, Unix seconds; null when there is none. */
    fun bearerUntil(address: String): Long?
    fun keyBoundUntil(address: String): Long?
    fun isSignedIn(): Boolean

    /** A dial to it met another key than its pin ([VeilFrontStore.isDisputed]). */
    fun isDisputed(address: String): Boolean

    /** Ask by a front's address and store what comes; the addresses tickets were stored for. Throws what the call threw. */
    suspend fun ask(address: String, ticket: FrontTicket): List<String>

    /** Ask for a front without naming one; the addresses learned. */
    suspend fun askUnnamed(): List<String>
}

/**
 * The requests themselves, `VeilService.IssueVeilCapability` and `IssueBootstrapVoucher`, over
 * whatever path works, and what is checked before anything of an answer is kept. When to ask and
 * by which front is [VeilTicketKeeper]'s and the core's. Nothing is bundled ([VeilFrontStore]), so
 * this is how a device that has been online once gets its way out before the direct path closes.
 * **Canon:** iOS `VeilTicketIssue`.
 *
 * - **bearer** — whoever holds the blob may use it. Issued with no key sent.
 * - **key-bound** — issued to this device's `veil_pk` ([VeilAccessKey]) and usable only with its
 *   `veil_sk`, which never leaves the device. Preferred by `veil_start` whenever present.
 */
@Singleton
class VeilTicketIssue @Inject constructor(
    private val grpcClient: GrpcClient,
    private val fronts: VeilFrontStore,
    private val keystore: KeystoreManager,
    private val accessKey: VeilAccessKey,
    private val importer: VeilConfigImporter,
    private val authSession: AuthSessionManager,
) : VeilTicketSource {

    override fun addresses(): List<String> = fronts.all().map { it.address }
    override fun bearerUntil(address: String): Long? = keystore.veilCapability(address)?.second
    override fun keyBoundUntil(address: String): Long? = keystore.veilKeyBoundCapability(address)?.second
    override fun isSignedIn(): Boolean = keystore.getAccessToken() != null
    override fun isDisputed(address: String): Boolean = fronts.entry(address)?.let(fronts::isDisputed) ?: false

    /** The spare fronts come with any answer; they are asked for with this device's key, so each arrives with nothing left due. */
    override suspend fun ask(address: String, ticket: FrontTicket): List<String> {
        if (fronts.entry(address) == null) return emptyList()
        val veilPk = if (ticket == FrontTicket.BEARER) null else accessKey.get().publicKey
        val response = issue {
            setRelayAddress(address)
            if (veilPk != null) setVeilPk(ByteString.copyFrom(veilPk)).setRole(ROLE_USER)
        }
        return keep(address, response, veilPk)
    }

    /** What of [response], asked by [address], is kept; the addresses a ticket was stored for. The key and the time are for tests. */
    internal fun keep(
        address: String,
        response: IssueVeilCapabilityResponse,
        veilPk: ByteArray?,
        keyHex: String = VeilCapabilityBlob.ISSUER_KEY_HEX,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): List<String> {
        val relay = fronts.entry(address)?.relay ?: return emptyList()
        val stored = alternatesOf(response).mapNotNull { learn(it, veilPk, keyHex, nowSeconds) }
        // The front asked by, under another key: signed coordinates, judged as any other offer's.
        if (response.relayAddress == relay.address && response.spki.isNotEmpty() && !response.spki.equals(relay.spkiHex, ignoreCase = true)) {
            return stored + listOfNotNull(learn(primaryOf(response), veilPk, keyHex, nowSeconds))
        }
        val key = VeilCapabilityBlob.hex(keyHex)
        val rejection =
            if (veilPk == null) rejectionOf(relay, response, key, nowSeconds) else keyBoundRejectionOf(relay, response, veilPk, key, nowSeconds)
        if (rejection != null) {
            Log.e(TAG, "ticket for $address refused — $rejection; not stored")
            return stored
        }
        store(address, response.capability.toByteArray(), keyBound = veilPk != null, response.notAfter)
        return stored + address
    }

    /**
     * 1. `IssueVeilCapability` naming no front: the server answers with the one it runs (accepted
     *    only while it runs exactly one) and any alternates, each with signed coordinates.
     * 2. Otherwise `IssueBootstrapVoucher`: a signed `konstruct://veil-config` link, redeemed like
     *    a scanned one. Off on servers that have not enabled vouchers.
     */
    override suspend fun askUnnamed(): List<String> {
        val named = runCatching { issue {} }
            .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            .onFailure { Log.w(TAG, "front request (capability) failed: ${it.message}") }
            .getOrNull()
            ?.let { response -> (listOf(primaryOf(response)) + alternatesOf(response)).mapNotNull { learn(it, veilPk = null) } }
            .orEmpty()
        if (named.isNotEmpty()) return named
        val voucher = grpcClient.veil.withDeadlineAfter(DEADLINE_S, TimeUnit.SECONDS)
            .issueBootstrapVoucher(IssueBootstrapVoucherRequest.getDefaultInstance())
        if (importer.redeem(voucher.configUri) != VeilConfigImporter.Outcome.Imported) return emptyList()
        // Just pinned, so it is the newest.
        return listOfNotNull(fronts.preferred()?.address)
    }

    private suspend fun issue(request: IssueVeilCapabilityRequest.Builder.() -> Unit): IssueVeilCapabilityResponse {
        // An expired token would be refused, and the refusal held against the front.
        authSession.ensureFresh()
        return grpcClient.veil.withDeadlineAfter(DEADLINE_S, TimeUnit.SECONDS)
            .issueVeilCapability(IssueVeilCapabilityRequest.newBuilder().apply(request).build())
    }

    private fun primaryOf(r: IssueVeilCapabilityResponse) =
        OfferedFront(r.relayAddress, r.sni, r.spki, r.notAfter, r.signature, r.capability.toByteArray(), r.capabilityVersion)

    private fun alternatesOf(r: IssueVeilCapabilityResponse) = r.alternatesList.map {
        OfferedFront(it.relayAddress, it.sni, it.spki, it.notAfter, it.signature, it.capability.toByteArray(), it.capabilityVersion)
    }

    /** The address of [offer], pinned and its ticket kept; null when it was refused. */
    private fun learn(
        offer: OfferedFront,
        veilPk: ByteArray?,
        keyHex: String = VeilCapabilityBlob.ISSUER_KEY_HEX,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): String? {
        val known = fronts.entry(offer.relay)
        val accepted = VeilEntryPoints.accept(offer, known, known != null && fronts.isDisputed(known), veilPk, keyHex, nowSeconds).getOrElse {
            Log.e(TAG, "offered front refused — ${it.message}")
            return null
        }
        val front = accepted.front
        if (front != known && !fronts.save(front.address, front.sni, front.spki, front.learnedAtMs)) return null
        store(front.address, offer.capability, accepted.keyBound, accepted.notAfter)
        if (front != known) Log.i(TAG, "front learned from the server (signed coordinates${if (known == null) "" else ", its key changed"})")
        return front.address
    }

    private fun store(address: String, capability: ByteArray, keyBound: Boolean, notAfter: Long) {
        val blob = Base64.encodeToString(capability, Base64.NO_WRAP)
        // Zero in a ticket means no end.
        val until = notAfter.takeIf { it != 0L } ?: (Long.MAX_VALUE / 2)
        if (keyBound) keystore.saveVeilKeyBoundCapability(address, blob, until) else keystore.saveVeilCapability(address, blob, until)
        Log.i(TAG, "ticket stored for $address (key-bound $keyBound), ends $notAfter")
    }

    companion object {
        private const val TAG = "VEIL"
        private const val DEADLINE_S = 20L

        /** `IssueVeilCapabilityRequest.role`: 0 = a user; 1 is a chained relay. */
        private const val ROLE_USER = 0

        /**
         * Why the bearer [response] must not be stored for [relay], or null. The server may name
         * the relay it answers for, and pins travel with it; an answer for another front is
         * refused rather than learned, as is a pin other than the one this front was learned with
         * ([VeilFrontStore]) — the answer arrived over a path the censor may sit on. Canon: the pin half of iOS `VeilRelayTrust`. The blob
         * must carry the issuer's signature, as the relay will require.
         */
        internal fun rejectionOf(
            relay: VeilRelay,
            response: IssueVeilCapabilityResponse,
            issuerKey: ByteArray = VeilCapabilityBlob.hex(VeilCapabilityBlob.ISSUER_KEY_HEX),
            nowSeconds: Long = System.currentTimeMillis() / 1000,
        ): String? {
            if (response.capabilityVersion != 1) return "capability_version ${response.capabilityVersion}, B2 expected"
            coordinatesRejection(relay, response)?.let { return it }
            return try {
                VeilCapabilityBlob.parseBearer(response.capability.toByteArray(), issuerKey, nowSeconds)
                null
            } catch (e: VeilCapabilityBlob.Invalid) {
                e.message
            }
        }

        /**
         * As [rejectionOf] for a key-bound answer, which must also be bound to [veilPk]: one bound
         * to any other key is useless here, and storing it would stop the renewal that fixes it.
         */
        internal fun keyBoundRejectionOf(
            relay: VeilRelay,
            response: IssueVeilCapabilityResponse,
            veilPk: ByteArray,
            issuerKey: ByteArray = VeilCapabilityBlob.hex(VeilCapabilityBlob.ISSUER_KEY_HEX),
            nowSeconds: Long = System.currentTimeMillis() / 1000,
        ): String? {
            if (response.capabilityVersion != 2) return "capability_version ${response.capabilityVersion}, B1 expected"
            coordinatesRejection(relay, response)?.let { return it }
            val parsed = try {
                VeilCapabilityBlob.parseKeyBound(response.capability.toByteArray(), issuerKey, nowSeconds)
            } catch (e: VeilCapabilityBlob.Invalid) {
                return e.message
            }
            return if (parsed.veilPk.contentEquals(veilPk)) null else "bound to another veil_pk"
        }

        private fun coordinatesRejection(relay: VeilRelay, response: IssueVeilCapabilityResponse): String? = when {
            response.capability.isEmpty -> "empty capability"
            response.relayAddress.isNotEmpty() && response.relayAddress != relay.address ->
                "answered for ${response.relayAddress}"
            response.spki.isNotEmpty() && !response.spki.equals(relay.spkiHex, ignoreCase = true) ->
                "pin ${response.spki.take(12)}… is not the pinned one"
            response.sni.isNotEmpty() && response.sni != relay.sni -> "SNI ${response.sni}"
            else -> null
        }
    }
}
