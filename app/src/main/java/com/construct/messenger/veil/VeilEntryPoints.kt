package com.construct.messenger.veil

import com.google.crypto.tink.subtle.Ed25519Verify
import java.security.GeneralSecurityException
import org.json.JSONObject
import uniffi.construct_core.FrontHeldPin
import uniffi.construct_core.FrontPinVerdict
import uniffi.construct_core.judgeFrontPin

/**
 * A front offered by the server with its coordinates signed: the primary of an
 * `IssueVeilCapability` answer, or one of its `alternates`. The signature is Ed25519 by the
 * relay-config key over `{"exp","relay","sni","spki"}` — canonical as [VeilConfigLink] writes it —
 * and covers the coordinates only, never the capability, which carries its own issuer signature.
 * **Canon:** iOS `VeilEntryPointSignature` + `VeilRelayTrust.verifyAndLearn`;
 * `backend/VEIL_SIGNED_ENTRYPOINT_SPEC.md`.
 */
data class OfferedFront(
    val relay: String,
    val sni: String,
    val spki: String,
    val notAfter: Long,
    val signature: String,
    val capability: ByteArray,
    val capabilityVersion: Int,
) {
    // Named in the log only as a label, refused or not: it is a front either way (TODO 135).
    init { com.construct.messenger.diagnostics.LogRedaction.register(relay, sni) }
}

object VeilEntryPoints {

    /** True when [signature] is a valid `ed25519:<base64url>` over the canonical tuple. */
    fun verifySignature(relay: String, sni: String, spki: String, exp: Long, signature: String, keyHex: String): Boolean {
        if (!signature.startsWith(PREFIX) || relay.isEmpty() || sni.isEmpty() || spki.isEmpty()) return false
        val sig = runCatching { java.util.Base64.getUrlDecoder().decode(signature.substring(PREFIX.length)) }.getOrNull() ?: return false
        val tuple = JSONObject().put("exp", exp).put("relay", relay).put("sni", sni).put("spki", spki)
        val canonical = VeilConfigLink.canonical(tuple) ?: return false
        return try {
            Ed25519Verify(VeilCapabilityBlob.hex(keyHex)).verify(sig, canonical.toByteArray(Charsets.UTF_8))
            true
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    /**
     * The front to pin and the capability to keep, or why not. [known] is the pin already held
     * for this address. What the offered pin means is the core's rule ([judgeFrontPin]): a signature
     * moves a known front to another key only when it is [disputed], a dial having met another key
     * on it — the server could otherwise move any front by signing a new pin
     * (`decisions/a-front-that-does-not-answer-is-left.md`).
     * [veilPk]: the key the request sent, if any; a key-bound capability must be bound to it.
     */
    fun accept(
        offer: OfferedFront,
        known: LearnedFront?,
        disputed: Boolean = false,
        veilPk: ByteArray? = null,
        keyHex: String = VeilCapabilityBlob.ISSUER_KEY_HEX,
        nowSeconds: Long = System.currentTimeMillis() / 1000,
    ): Result<Accepted> {
        val front = VeilFrontRules.normalize(offer.relay, offer.sni, offer.spki, nowSeconds * 1000)
            ?: return Result.failure(Refused("not a front: address or pin"))
        val vouched = offer.notAfter > nowSeconds &&
            verifySignature(offer.relay, offer.sni, offer.spki, offer.notAfter, offer.signature, keyHex)
        val held = known?.let { FrontHeldPin(it.spki, disputed) }
        val pinned = when (val verdict = judgeFrontPin(null, held, front.spki, vouched)) {
            FrontPinVerdict.SAME -> known ?: front
            FrontPinVerdict.LEARN -> front
            // A front already held keeps its age: the newest is dialled first.
            FrontPinVerdict.REPIN -> front.copy(learnedAtMs = known?.learnedAtMs ?: front.learnedAtMs)
            FrontPinVerdict.DIFFERS_FROM_HELD -> return Result.failure(Refused("pin differs from the one held"))
            FrontPinVerdict.UNSIGNED -> return Result.failure(Refused("no live signature over the coordinates"))
            FrontPinVerdict.MALFORMED, FrontPinVerdict.DIFFERS_FROM_ANCHOR ->
                return Result.failure(Refused("pin refused: $verdict"))
        }
        val key = VeilCapabilityBlob.hex(keyHex)
        val notAfter = try {
            when {
                offer.capabilityVersion == 1 -> VeilCapabilityBlob.parseBearer(offer.capability, key, nowSeconds).notAfter
                offer.capabilityVersion == 2 && veilPk != null -> {
                    val bound = VeilCapabilityBlob.parseKeyBound(offer.capability, key, nowSeconds)
                    if (!bound.veilPk.contentEquals(veilPk)) return Result.failure(Refused("bound to another veil_pk"))
                    bound.notAfter
                }
                else -> return Result.failure(Refused("capability_version ${offer.capabilityVersion}, not asked for"))
            }
        } catch (e: VeilCapabilityBlob.Invalid) {
            return Result.failure(Refused("capability: ${e.message}"))
        }
        return Result.success(Accepted(pinned, keyBound = offer.capabilityVersion == 2, notAfter))
    }

    /** [front] to pin, and the kind of its capability with its end. */
    data class Accepted(val front: LearnedFront, val keyBound: Boolean, val notAfter: Long)

    class Refused(reason: String) : Exception(reason)

    private const val PREFIX = "ed25519:"
}
