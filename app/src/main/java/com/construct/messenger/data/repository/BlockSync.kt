package com.construct.messenger.data.repository

import com.construct.messenger.data.api.GrpcClient
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.SessionBlobStore
import com.construct.messenger.diagnostics.Log
import io.grpc.StatusException
import io.grpc.StatusRuntimeException
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import shared.proto.services.v1.UserServiceOuterClass.BlockUserRequest
import shared.proto.services.v1.UserServiceOuterClass.GetBlockedUsersRequest
import shared.proto.services.v1.UserServiceOuterClass.UnblockUserRequest
import uniffi.construct_core.BlockWish
import uniffi.construct_core.BlockSyncDisposition
import uniffi.construct_core.BlockWishes
import uniffi.construct_core.SendFailureKind
import uniffi.construct_core.blockSyncBackoffMs
import uniffi.construct_core.blockSyncDisposition

/** Reads the platform error; retry/refusal policy belongs to construct-rules `block_sync`. */
internal object BlockSync {
    fun disposition(error: Throwable): BlockSyncDisposition {
        val status = when (error) {
            is StatusException -> error.status
            is StatusRuntimeException -> error.status
            else -> null
        }
        return blockSyncDisposition(status?.let { SendFailureKind.Status(it.code.value().toUInt()) } ?: SendFailureKind.NoAnswer)
    }
}

/**
 * The core owns wishes, settlement and adoption (vault TODO 378 B4). Android serializes access
 * and keeps the core's CFE bytes in the encrypted store. Reload each time: no in-memory state
 * survives a failed write or a change of account.
 */
@Singleton
class BlockSyncQueue @Inject constructor(private val store: SessionBlobStore) {
    private val lock = Mutex()

    internal suspend fun record(userId: String, blocked: Boolean, reason: String? = null) {
        lock.withLock {
            load().use { wishes ->
                wishes.record(userId, blocked, reason)
                save(wishes)
            }
        }
    }

    internal suspend fun pending(): List<BlockWish> = lock.withLock { load().use { it.pending() } }

    internal suspend fun confirm(sent: BlockWish) {
        lock.withLock {
            load().use { wishes ->
                wishes.settled(sent)
                save(wishes)
            }
        }
    }

    internal suspend fun toAdopt(serverBlocked: List<String>, blockedHere: List<String>): List<String> =
        lock.withLock { load().use { it.toAdopt(serverBlocked, blockedHere) } }

    private suspend fun load(): BlockWishes {
        val kept = store.get(KEY)
        if (kept != null) {
            // A crash after writing CFE can leave the old JSON. CFE always wins, even when empty.
            if (store.get(LegacyBlockWishes.KEY) != null) store.remove(LegacyBlockWishes.KEY)
            // Malformed CFE starts empty, logged by the core; IO errors never do.
            return BlockWishes.fromBytes(kept)
        }
        val earlier = store.get(LegacyBlockWishes.KEY) ?: return BlockWishes()
        val wishes = LegacyBlockWishes.read(earlier)
        try {
            save(wishes)
            store.remove(LegacyBlockWishes.KEY)
            return wishes
        } catch (e: Exception) {
            wishes.close()
            throw e
        }
    }

    private suspend fun save(wishes: BlockWishes) {
        // Keep the empty CFE too: an earlier JSON copy must never resurrect a settled wish.
        store.put(KEY, wishes.toBytes())
    }

    private companion object {
        const val KEY = "block-sync:pending"
    }
}

/** Read the former Android JSON once, until [LAST_DAY]; the deadline test forces its removal. */
internal object LegacyBlockWishes {
    const val KEY = "block-sync:pending.v1"
    const val LAST_DAY = "2027-03-01"

    fun read(bytes: ByteArray): BlockWishes {
        check(LocalDate.now().isBefore(LocalDate.parse(LAST_DAY))) { "Remove the expired block-wish JSON reader" }
        val old = JSONObject(bytes.toString(Charsets.UTF_8))
        val wishes = BlockWishes()
        try {
            for (id in old.keys()) {
                val entry = old.getJSONObject(id)
                wishes.record(id, entry.getBoolean("blocked"), entry.optString("reason").ifEmpty { null })
            }
            return wishes
        } catch (e: Exception) {
            wishes.close()
            throw e
        }
    }
}

/**
 * Runs the queue, then reads the server's list. One pass at a time; a request during a pass
 * starts another after it, so a wish recorded mid-pass is never overtaken by the read-back.
 * Triggered by every local block or unblock, by the start after login or a restored session, and
 * by the app coming to the foreground.
 */
@Singleton
class BlockSyncService internal constructor(
    private val queue: BlockSyncQueue,
    private val grpcClient: GrpcClient,
    private val keystoreManager: KeystoreManager,
    private val contacts: ContactStore,
    private val scope: CoroutineScope,
    private val pause: suspend (Long) -> Unit,
) {
    @Inject
    constructor(queue: BlockSyncQueue, grpcClient: GrpcClient, keystoreManager: KeystoreManager, contacts: ContactStore) : this(
        queue, grpcClient, keystoreManager, contacts, CoroutineScope(SupervisorJob() + Dispatchers.IO), { delay(it) },
    )

    private var running = false
    private var again = false

    /** Records the wish and sends it. The caller has already set the local flag. */
    suspend fun request(userId: String, blocked: Boolean, reason: String? = null) {
        try {
            queue.record(userId, blocked, reason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The caller must still rotate its intake key after a local block.
            Log.e(TAG, "block wish not recorded — sync not started", e)
            return
        }
        sync()
    }

    fun sync() {
        synchronized(this) {
            if (running) {
                again = true
                return
            }
            running = true
        }
        scope.launch {
            do {
                try {
                    pass()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "block sync pass failed", e)
                }
            } while (takeAgain())
        }
    }

    private fun takeAgain(): Boolean = synchronized(this) {
        if (again) {
            again = false
            true
        } else {
            running = false
            false
        }
    }

    internal suspend fun pass() {
        val myId = keystoreManager.getUserId() ?: return
        var attempt = 0u
        while (true) {
            val failure = flush(myId) ?: return readBack()
            val waitMs = blockSyncBackoffMs(attempt++) ?: break
            Log.i(TAG, "block sync: path not ready (${failure.message}) — again in ${waitMs / 1000}s")
            pause(waitMs)
        }
        Log.i(TAG, "block sync: ${queue.pending().size} still queued — next foreground")
    }

    /** Null when the queue is empty; otherwise the failure that stopped it. */
    private suspend fun flush(myId: String): Throwable? {
        for (intent in queue.pending()) {
            val userId = intent.accountId
            try {
                if (intent.blocked) {
                    grpcClient.user.blockUser(
                        BlockUserRequest.newBuilder().setBlockerUserId(myId).setUserId(userId)
                            .apply { intent.reason?.let { setReason(it) } }.build(),
                    )
                } else {
                    grpcClient.user.unblockUser(UnblockUserRequest.newBuilder().setBlockerUserId(myId).setUserId(userId).build())
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                when (BlockSync.disposition(e)) {
                    BlockSyncDisposition.RETRY -> return e
                    BlockSyncDisposition.DROP -> {
                        Log.e(TAG, "block sync refused for ${userId.take(8)}… (blocked=${intent.blocked})", e)
                    }
                }
            }
            // Storage failures stop the pass, rather than being classified as RPC failures.
            queue.confirm(intent)
        }
        return null
    }

    private suspend fun readBack() {
        // An empty user id is the caller; the server answers with the whole list.
        val serverBlocked = try {
            grpcClient.user.getBlockedUsers(GetBlockedUsersRequest.getDefaultInstance()).blockedUsersList.map { it.userId }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i(TAG, "block sync: server list not read (${e.message})")
            return
        }
        val local = serverBlocked.associateWith { contacts.get(it) }
        val adopt = queue.toAdopt(serverBlocked, local.filterValues { it?.isBlocked == true }.keys.toList())
        var shown = 0
        for (userId in adopt) {
            if (local[userId] == null) continue // nobody here to show it on
            contacts.setBlocked(userId, true)
            shown++
        }
        if (shown > 0) Log.i(TAG, "block sync: $shown server block(s) were not shown here — now shown")
    }

    private companion object {
        const val TAG = "BlockSync"
    }
}
