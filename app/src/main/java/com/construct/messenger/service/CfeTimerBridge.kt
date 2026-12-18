package com.construct.messenger.service

import com.construct.messenger.diagnostics.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.construct_core.CfeAction
import uniffi.construct_core.CfeIncomingEvent

/** The outbox copies that waited for an open with a device (todo 305): [FanoutRetries]. */
fun interface WaitingCopies {
    /** The core has its answer to the open with [deviceId]: send what waited for it. */
    fun openAnswered(deviceId: String)
}

/**
 * Executes the platform half of Rust CFE scheduling.
 *
 * Rust owns timer meaning and emits ScheduleTimer/CancelTimer. Android owns only the wake-up,
 * then feeds TimerFired back through the same OrchestratorCore event API. This mirrors iOS
 * OutboundSessionService.scheduleRustTimer without introducing a second protocol scheduler.
 */
@Singleton
class CfeTimerBridge @Inject constructor(
    private val orchestrator: OrchestratorGateway,
    private val effects: ProcessorEffects,
    private val held: HeldEnvelopes,
    private val sessionManager: SessionManager,
    /** The outbox copies that wait for an open; walked once the core has its answer. */
    private val waiting: WaitingCopies = WaitingCopies {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val eventMutex = Mutex()
    private val jobs = mutableMapOf<String, Job>()

    @Volatile
    private var started = false

    fun start() {
        if (started) return
        started = true
        dispatch(CfeIncomingEvent.AppLaunched)
    }

    fun stop() {
        started = false
        synchronized(jobs) {
            jobs.values.forEach(Job::cancel)
            jobs.clear()
        }
    }

    fun onNetworkReconnected() {
        if (started) dispatch(CfeIncomingEvent.NetworkReconnected)
    }

    fun schedule(timerId: String, delayMs: ULong) {
        cancel(timerId)
        if (!started) return
        val job = scope.launch {
            // Core timers are bounded to practical delays (milliseconds to hours); avoid a
            // Long.MAX_VALUE ULong conversion because K2's constant evaluator mishandles it.
            delay(delayMs.toLong())
            if (!started) return@launch
            synchronized(jobs) { jobs.remove(timerId) }
            dispatch(CfeIncomingEvent.TimerFired(timerId))
        }
        synchronized(jobs) { jobs[timerId] = job }
        Log.d(TAG, "CFE timer scheduled $timerId in ${delayMs}ms")
    }

    fun cancel(timerId: String) {
        synchronized(jobs) { jobs.remove(timerId)?.cancel() }
        Log.d(TAG, "CFE timer cancelled $timerId")
    }

    private fun dispatch(event: CfeIncomingEvent) {
        scope.launch {
            val actions = runCatching {
                eventMutex.withLock { orchestrator.handleEvent(event) }
            }.onFailure { error ->
                Log.e(TAG, "CFE timer event failed: ${event::class.simpleName}", error)
            }.getOrNull() ?: return@launch
            runCatching { execute(actions) }
                .onFailure { error ->
                    Log.e(TAG, "CFE timer actions failed: ${event::class.simpleName}", error)
                }
        }
    }

    /**
     * The answer to the core's `OpenSession` (the PQXDH v2 upgrade sweep): fetch that device's
     * bundle and hand it over as `SessionBundleFetched`, or `SessionBundleUnavailable` when there
     * is none. The core reopens inside the event and answers with the save of the record, what
     * waited behind the open and the end of it — executed here like any other answer.
     *
     * Until 2026-09-28 this called `reopen_session` directly: it returns an id and nothing else,
     * so the record went unsaved until the next send and nothing drained the queue.
     */
    suspend fun answerOpenSession(deviceId: String): Boolean {
        val short = deviceId.take(8)
        val event = try {
            CfeIncomingEvent.SessionBundleFetched(deviceId, sessionManager.bundleForOpenSession(deviceId))
        } catch (e: Exception) {
            Log.w(TAG, "session open for $short… unavailable: ${e.message}")
            CfeIncomingEvent.SessionBundleUnavailable(deviceId)
        }
        val answer = runCatching { eventMutex.withLock { orchestrator.handleEvent(event) } }
            .onFailure { Log.e(TAG, "OpenSession answer not delivered to the core for $short…", it) }
            .getOrNull() ?: return false
        val refusal = answer.filterIsInstance<CfeAction.NotifyError>().firstOrNull { it.code == OPEN_SESSION_REFUSED }
        val atRisk = answer.any { it is CfeAction.SessionOpenedAtRisk }
        val opened = event is CfeIncomingEvent.SessionBundleFetched && refusal == null
        if (event is CfeIncomingEvent.SessionBundleFetched) {
            // Counted by scripts/verify.sh --device.
            if (refusal != null) Log.w(TAG, "session open for $short… refused — ${refusal.message}")
            else {
                Log.i(TAG, "session open for $short… done — PQXDH v2${if (atRisk) ", at risk" else ""}")
                // A stale bundle the core opened anyway is marked by its own action below.
                if (!atRisk) sessionManager.openedCleanly(deviceId)
            }
        }
        execute(answer)
        // What waited for this open goes now, over the session it opened. After a failed open it
        // keeps its place in the retry, at the retry's pace: walking it now would ask for another
        // open at once, and one that keeps failing would never stop.
        if (opened) waiting.openAnswered(deviceId)
        return opened
    }

    /** What the core answered a send that needs a session with a device ([needSession]). */
    enum class SessionNeed {
        /** Opened meanwhile: send now. */
        HELD,
        /** This send was granted the open, and it opened. */
        OPENED,
        /** Another send's open is running: wait for it in the outbox. */
        WAITING,
        /** Granted, but no session came of it: no bundle, or the core refused it. */
        NOT_OPENED,
    }

    /**
     * A send needs a session with [deviceId] and none is held: ask the core's machine
     * (`SessionNeeded`, 0.77, todo 305). It grants one open per device — this call carries it
     * out at once, as for any `OpenSession` — and tells a send that comes meanwhile to wait.
     */
    suspend fun needSession(deviceId: String): SessionNeed {
        val answer = eventMutex.withLock { orchestrator.handleEvent(CfeIncomingEvent.SessionNeeded(deviceId)) }
        var need = SessionNeed.NOT_OPENED
        for (action in answer) {
            when (action) {
                is CfeAction.SessionHeld -> need = SessionNeed.HELD
                is CfeAction.OpenInFlight -> need = SessionNeed.WAITING
                is CfeAction.OpenSession ->
                    need = if (answerOpenSession(action.contactId)) SessionNeed.OPENED else SessionNeed.NOT_OPENED
                else -> execute(listOf(action))
            }
        }
        return need
    }

    /**
     * Executes core actions that arrive off the message path — from an alarm, a reconnect, or a
     * receiving open (`open_receiving` returns the opener's decrypt and whatever drained behind
     * it). One executor, so a drained message is persisted exactly as a timer-driven one is.
     */
    suspend fun execute(actions: List<CfeAction>) {
        for (action in actions.marksLast()) {
            when (action) {
                is CfeAction.ScheduleTimer -> schedule(action.timerId, action.delayMs)
                is CfeAction.SaveToSecureStore -> effects.saveSecureStore(action.slot, action.data)
                // A failed open answers the messages it gave up, and a decryption error received
                // is answered with a retire and a resend: all three can reach this executor.
                is CfeAction.SendDecryptionError ->
                    effects.sendDecryptionError(action.contactId, action.messageId, action.payload, action.enveloped)
                is CfeAction.SessionRetired ->
                    effects.sessionRetired(action.contactId, action.withoutOneTimePrekey)
                is CfeAction.ResendMessage -> effects.resendMessage(action.contactId, action.messageId)
                is CfeAction.PersistAck -> effects.markProcessed(action.messageId, "")
                is CfeAction.PruneAckStore -> effects.pruneAckStore(action.cutoffTs.toLong())
                // Routed by the envelope kept while it waited: a drained SENDER_SYNC is our own
                // copy, and `MessageDecrypted` does not say so.
                is CfeAction.MessageDecrypted -> effects.deliverDecrypted(action, held.take(action.messageId))
                is CfeAction.CallSignalDecrypted -> {
                    held.take(action.messageId)
                    effects.onCallSignal(action.contactId, action.messageId, action.protoBytes)
                }
                // A message this version cannot show, drained behind an open: routed by its envelope.
                is CfeAction.UnsupportedMessage -> effects.deliverUnsupported(action, held.take(action.messageId))
                // A control frame that waited behind an open: handled like one that did not.
                is CfeAction.ControlFrameDecrypted -> {
                    held.take(action.messageId)
                    effects.onControlFrame(action.contactId, action.messageId, action.control, action.body)
                }
                // A message drained behind a receiving open, asked about before it is routed —
                // always after a launch, when the core remembers no processed id. Answered as the
                // live path answers its own (MessageProcessor), and the core's decision carried
                // out. Until 2026-11-30 this was a debug line, and the message was read by nobody
                // (todo 324; iOS #559).
                is CfeAction.CheckAckInDb -> answerAckCheck(action.messageId)
                is CfeAction.DuplicateDropped -> {
                    held.take(action.messageId)
                    effects.recordDuplicate(action.messageId, "")
                }
                is CfeAction.MalformedDropped -> effects.markProcessed(action.messageId, "")
                is CfeAction.MarkMessageDelivered -> effects.markDelivered(action.messageId)
                is CfeAction.NotifyNewMessage -> effects.notifyNewMessage(action.chatId, action.preview)
                is CfeAction.NotifySessionCreated -> Log.i(TAG, "session created ${action.contactId.take(8)}…")
                is CfeAction.NotifyError -> Log.e(TAG, "CFE ${action.code}: ${action.message}")
                is CfeAction.MessageQueuedPendingInit,
                -> Log.i(TAG, "CFE deferred action ${action::class.simpleName}")
                // Granted in answer to a message, which is where it is acted on; no alarm pays it.
                is CfeAction.OpenReceiving,
                is CfeAction.SendEncryptedMessage,
                -> Log.d(TAG, "CFE routing action on timer path: ${action::class.simpleName}")
                is CfeAction.OpenSession -> answerOpenSession(action.contactId)
                // Answers to a send's `SessionNeeded`, read where it was asked ([needSession]).
                is CfeAction.OpenInFlight,
                is CfeAction.SessionHeld,
                -> Log.d(TAG, "CFE send answer off its send: ${action::class.simpleName}")
                // The core opened from a stale bundle (no session held, the peer away longer
                // than a rotation takes): marked until the peer is heard from.
                is CfeAction.SessionOpenedAtRisk -> sessionManager.openedAtRisk(action.contactId)
            }
        }
    }

    /**
     * The core's question about a drained message, answered from this app's record; its follow-up
     * is carried out here. An empty follow-up is a verdict read by our answer, as on the live
     * path: handled before (released), or no decision (held for the redelivery, and said).
     */
    private suspend fun answerAckCheck(messageId: String) {
        val processed = effects.isAckedInDb(messageId)
        val followup = runCatching {
            eventMutex.withLock { orchestrator.handleEvent(CfeIncomingEvent.AckDbResult(messageId, processed)) }
        }.getOrElse {
            Log.e(TAG, "ackDbResult for drained ${messageId.take(8)}… failed — held for redelivery", it)
            return
        }
        if (followup.isEmpty()) {
            if (processed) {
                held.take(messageId)
            } else {
                Log.e(TAG, "no decision for drained ${messageId.take(8)}… after the ACK question — held for redelivery")
            }
            return
        }
        execute(followup)
    }

    private companion object {
        const val TAG = "CfeTimerBridge"

        /** The core's code for a refused answer to `OpenSession` (`handle_session_bundle_fetched`). */
        const val OPEN_SESSION_REFUSED = "OPEN_SESSION_REFUSED"
    }
}
