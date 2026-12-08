package com.construct.messenger.stealth

import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton
import uniffi.construct_core.privacyPassUnitCovers

/**
 * One logical message to one account pays once (`SealedInner.token_spend_id`): every envelope of
 * it to that account names the same spend id, and once one carried a token the others ride on it
 * while the server's unit still covers them (the core's `privacyPassUnitCovers`). **Canon:** iOS
 * `TokenSpendUnit`, construct-client `tokens::SpendUnits`. Until core 0.89 Android paid for every
 * envelope: a long message in 30 frames cost 30 tokens, the whole hourly cap of a young account.
 *
 * Kept in memory: after a restart a message's next envelope opens a new unit and pays once more.
 */
@Singleton
class SpendUnits internal constructor(private val now: () -> Long) {
    @Inject constructor() : this(System::currentTimeMillis)

    private class Held(val id: ByteArray, var paidAtMs: Long? = null)

    private val random = SecureRandom()
    private val units = object : LinkedHashMap<Pair<String, String>, Held>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, Held>) = size > KEPT
    }

    /** The spend id of [messageId] to [accountId], and whether a paid envelope of it still covers one sent now. */
    @Synchronized
    fun unit(accountId: String, messageId: String): Pair<ByteArray, Boolean> {
        val unit = units.getOrPut(accountId to messageId) { Held(ByteArray(ID_LEN).also(random::nextBytes)) }
        val covered = unit.paidAtMs?.let { privacyPassUnitCovers(it, now()) } ?: false
        return unit.id.copyOf() to covered
    }

    /** An envelope of [messageId] to [accountId] carried a token just now. */
    @Synchronized
    fun paid(accountId: String, messageId: String) {
        units[accountId to messageId]?.paidAtMs = now()
    }

    private companion object {
        const val ID_LEN = 32
        /** A message's envelopes are sent together, long before this many others. */
        const val KEPT = 1024
    }
}
