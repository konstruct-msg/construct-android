package com.construct.messenger.stealth

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.construct.messenger.data.local.SessionBlobStore
import com.construct.messenger.diagnostics.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import uniffi.construct_core.SpentToken
import uniffi.construct_core.TokenBatch
import uniffi.construct_core.TokenWallet

/**
 * The Privacy Pass wallet. **The core's** (`TokenWallet`, construct-docs todo 378, B2): a batch is
 * checked against the pinned issuer key inside it, the tokens never cross the FFI, and a spend
 * hands out only the token already sealed to the server key, taken out of the wallet once the seal
 * succeeded. Here: where its CFE is kept (the core's encrypted store) and the one read of what an
 * earlier build kept.
 *
 * Until core 0.89 Android kept the tokens as JSON with base64 in `EncryptedSharedPreferences`, and
 * a token it could not seal went out in the clear.
 */
@Singleton
class TokenWalletService internal constructor(
    private val store: SessionBlobStore,
    /** The earlier build's JSON, once, removed as it is read; `null` when there is none. */
    private val takeEarlier: () -> String?,
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        store: SessionBlobStore,
    ) : this(store, { takeEarlierJson(context) })

    private val lock = Mutex()
    private var held: TokenWallet? = null

    suspend fun balance(): UInt = lock.withLock { wallet().balance() }

    /**
     * The issuer's answer to [batch]: how many tokens the core finalized, once it checked the proof
     * against the pinned key. Throws `TokenBatchException.Refused` for an answer it refuses.
     */
    suspend fun deposit(
        batch: TokenBatch,
        evaluated: List<ByteArray>,
        serverPubkey: ByteArray,
        dleqProof: ByteArray,
        keyVersion: UInt,
    ): UInt = lock.withLock {
        val wallet = wallet()
        wallet.depositBatch(batch, evaluated, serverPubkey, dleqProof, keyVersion).also { save(wallet) }
    }

    /**
     * One token sealed to [serverTokenKey]; `null` when the wallet is empty or the seal failed,
     * and then the token stays in the wallet.
     */
    suspend fun spend(serverTokenKey: ByteArray): SpentToken? = lock.withLock {
        val wallet = wallet()
        runCatching { wallet.spend(serverTokenKey) }
            .onFailure { Log.e(TAG, "token not sealed — kept", it) }
            .getOrNull()
            ?.also { save(wallet) }
    }

    private suspend fun wallet(): TokenWallet {
        held?.let { return it }
        val kept = runCatching { store.get(KEY) }.onFailure { Log.w(TAG, "$KEY not read", it) }.getOrNull()
        val wallet = if (kept != null) {
            // Bytes that are not a wallet start it empty, logged by the core.
            TokenWallet.fromBytes(kept)
        } else {
            TokenWallet().also { fresh ->
                val earlier = takeEarlier() ?: return@also
                val n = fresh.importEarlier(packEarlier(earlier))
                Log.i(TAG, "token wallet read from the earlier format ($n tokens)")
                save(fresh)
            }
        }
        held = wallet
        return wallet
    }

    private suspend fun save(wallet: TokenWallet) {
        runCatching { store.put(KEY, wallet.toBytes()) }
            .onFailure { Log.e(TAG, "$KEY not saved — the tokens will not survive a restart", it) }
    }

    internal companion object {
        const val TAG = "TokenWallet"
        const val KEY = "privacy-pass:wallet"

        /**
         * The earlier JSON is read until 2027-03-01 UTC (the core's `EARLIER_WALLET_READ_UNTIL`);
         * then [takeEarlierJson] and [packEarlier] go, and `TokenWalletServiceTest` says so.
         */
        const val EARLIER_READ_UNTIL_MS = 1_803_859_200_000L
        private const val EARLIER_PREFS = "stealth_token_wallet_prefs"
        private const val EARLIER_KEY = "blind_tokens"
        private const val HALF = 32

        /**
         * The earlier JSON, `[{"n": base64 nonce, "t": base64 token}, …]`, as the records the core
         * imports: 64 bytes each, nonce then token. JSON by rule 6's exception: an earlier build's
         * format, read once. A record that is not 32 + 32 bytes is dropped.
         */
        fun packEarlier(json: String): ByteArray {
            val arr = runCatching { JSONArray(json) }.getOrNull() ?: return ByteArray(0)
            val out = ByteArrayOutputStream()
            for (i in 0 until arr.length()) {
                val record = runCatching {
                    val obj = arr.getJSONObject(i)
                    val nonce = Base64.getDecoder().decode(obj.getString("n"))
                    val token = Base64.getDecoder().decode(obj.getString("t"))
                    if (nonce.size == HALF && token.size == HALF) nonce + token else null
                }.getOrNull() ?: continue
                out.write(record)
            }
            return out.toByteArray()
        }

        private fun takeEarlierJson(context: Context): String? {
            if (System.currentTimeMillis() >= EARLIER_READ_UNTIL_MS) return null
            val file = File(context.applicationInfo.dataDir, "shared_prefs/$EARLIER_PREFS.xml")
            if (!file.exists()) return null
            val json = runCatching {
                val masterKey = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
                EncryptedSharedPreferences.create(
                    context,
                    EARLIER_PREFS,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                ).getString(EARLIER_KEY, null)
            }.onFailure { Log.w(TAG, "earlier token wallet not read — dropped", it) }.getOrNull()
            context.deleteSharedPreferences(EARLIER_PREFS)
            return json
        }
    }
}
