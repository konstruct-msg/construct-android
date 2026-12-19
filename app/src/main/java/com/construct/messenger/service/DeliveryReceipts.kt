package com.construct.messenger.service

import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.api.MessageStreamService
import com.construct.messenger.data.local.ContactStore
import com.construct.messenger.data.local.SessionBlobStore
import com.construct.messenger.data.repository.SecuritySettingsRepository
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.domain.usecase.SendReceiptUseCase
import com.construct.messenger.transport.TransportRoute
import com.construct.messenger.transport.TransportRouter
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.construct_core.OwedReceipt
import uniffi.construct_core.OwedReceiptsState
import uniffi.construct_core.RouteState

/**
 * The delivery receipts this phone owes (todo 426). What goes into one receipt, when it leaves and
 * when one the server refused goes again are the core's ([OwedReceiptsState], construct-rules
 * `owed_receipts`); here are the clock, the disk and the sending.
 *
 * Until now every message had a receipt of its own, sent at once. A phone that had been off read
 * 18 messages from a person with two devices, sent 36 receipts into the server's limit of 30
 * envelopes a minute, and three messages stayed "sent" for good.
 *
 * Kept in the core's encrypted store after every change: the ids say who one talks to, and a
 * receipt whose process died must still go.
 */
@Singleton
class DeliveryReceipts internal constructor(
    private val store: SessionBlobStore,
    private val send: suspend (OwedReceipt) -> List<String>,
    private val enabled: () -> Boolean,
    private val blocked: suspend (accountId: String) -> Boolean,
    /** A pass without a path would only spend attempts on receipts that cannot leave. */
    private val canSend: () -> Boolean,
    /** Receipts leave on a grid here: someone may be watching when this phone answers. */
    private val watchedPath: () -> Boolean,
    private val scope: CoroutineScope,
    private val now: () -> Long,
) {
    @Inject
    constructor(
        store: SessionBlobStore,
        send: SendReceiptUseCase,
        settings: SecuritySettingsRepository,
        contacts: ContactStore,
        crypto: CryptoManager,
        stream: dagger.Lazy<MessageStreamService>,
        router: TransportRouter,
    ) : this(
        store,
        { send.delivered(it.peerId, it.messageIds, it.onlyDevices) },
        { settings.sendsDeliveryReceipts.value },
        { contacts.get(it)?.isBlocked == true },
        { crypto.isMessagingReady && stream.get().isConnected.value },
        { router.route.value is RouteState.VeilActive },
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        System::currentTimeMillis,
    )

    /** Drawn once per launch, so the instants receipts leave on are not the wall clock's. */
    private val gridPhase = Random.nextLong(0, 3_600_000)

    private val lock = Mutex()
    private val timerLock = Mutex()
    private var timer: Job? = null

    /** A message of [accountId] is in the transcript under [messageId]. */
    suspend fun owe(accountId: String, messageId: String) {
        if (!enabled()) return
        if (changing { it.owe(accountId, messageId, now()) }) schedule()
    }

    /** A message of ours just went to [accountId]: beside it a receipt says nothing new. */
    fun goWith(accountId: String) {
        scope.launch { sendAll(changing { it.takeFor(accountId, now()) }) }
    }

    /** The stream is up, also for the first time after a start: what was kept goes when it is due. */
    fun pathIsBack() {
        scope.launch { schedule() }
    }

    internal suspend fun pass() {
        if (!canSend()) return
        sendAll(changing { it.takeDue(now(), grid()) })
        schedule()
    }

    private suspend fun sendAll(receipts: List<OwedReceipt>) {
        for (receipt in receipts) {
            // Switched off or blocked since the message came: not sent, and not kept.
            val missed = if (enabled() && !blocked(receipt.peerId)) send(receipt) else emptyList()
            changing { it.settled(receipt.id, missed) }
            if (missed.isNotEmpty()) {
                Log.i(TAG, "receipt for ${receipt.messageIds.size} message(s) missed ${missed.size} device(s) — kept")
            }
        }
    }

    /** One timer, for the nearest receipt. Without a path there is none: [pathIsBack] sets it. */
    private suspend fun schedule() = timerLock.withLock {
        timer?.cancel()
        timer = null
        if (!canSend()) return@withLock
        val due = lock.withLock { load().nextDue(now(), grid()) } ?: return@withLock
        timer = scope.launch {
            delay(due - now())
            // A pass of its own: the next `schedule` cancels the timer, never a send under way.
            scope.launch { pass() }
        }
    }

    private fun grid(): Long? = gridPhase.takeIf { watchedPath() }

    private suspend fun <T> changing(body: (OwedReceiptsState) -> T): T = lock.withLock {
        val state = load()
        body(state).also { save(state) }
    }

    private suspend fun load(): OwedReceiptsState =
        runCatching { store.get(STORAGE_KEY) }.getOrNull()?.let { OwedReceiptsState.fromBytes(it) } ?: OwedReceiptsState()

    private suspend fun save(state: OwedReceiptsState) {
        runCatching {
            if (state.isEmpty()) store.remove(STORAGE_KEY) else store.put(STORAGE_KEY, state.toBytes())
        }.onFailure { Log.e(TAG, "owed receipts not saved", it) }
    }

    internal companion object {
        const val TAG = "DeliveryReceipts"
        const val STORAGE_KEY = "receipts:owed.v1"
    }
}
