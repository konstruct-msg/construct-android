package com.construct.messenger.service

import com.construct.messenger.diagnostics.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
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
    private val sessionManager: SessionManager,
    /** The outbox copies that wait for an open; walked once the core has its answer. */
    private val waiting: WaitingCopies = WaitingCopies {},
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val eventMutex = Mutex()
    private val jobs = mutableMapOf<String, Job>()

    @Volatile
    private var started = false

    /**
     * Tell the core the app launched, before anything is received: its answer hands out what an
     * earlier launch opened and did not handle (todo 428), and asked any later it would hand out
     * again a message being handled right now — counted unread twice. Carried out beside the start,
     * not before it: handling a message may wait for the network.
     */
    suspend fun start() {
        if (started) return
        started = true
        val actions = runCatching { eventMutex.withLock { orchestrator.handleEvent(CfeIncomingEvent.AppLaunched) } }
            .onFailure { Log.e(TAG, "AppLaunched refused — what was left unhandled waits for the next launch", it) }
            .getOrNull() ?: return
        scope.launch { execute(actions) }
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
            execute(actions)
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
     * Carries out what the core answered — to a message, an alarm, a reconnect, a receiving open.
     * The one executor, so a message drained behind an open is stored exactly as one read at once.
     *
     * One action failing costs the others nothing: each is its own. A message whose row was refused
     * stays in the core, which hands it out on the next launch.
     */
    suspend fun execute(actions: List<CfeAction>) {
        for (action in actions) {
            try {
                carryOut(action)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "${action::class.simpleName} not carried out", e)
            }
        }
    }

    private suspend fun carryOut(action: CfeAction) {
        when (action) {
            is CfeAction.ScheduleTimer -> schedule(action.timerId, action.delayMs)
            is CfeAction.SaveToSecureStore -> effects.saveSecureStore(action.slot, action.data)
            // ── What a message said ──
            is CfeAction.MessageDecrypted -> handle(action.messageId) {
                // Read on a session with that device: a session opened at risk with it no longer is.
                effects.heardFrom(action.contactId)
                if (action.envelope.ownCopy) {
                    effects.onSenderSync(action.contactId, action.messageId, action.part, action.envelope)
                } else {
                    effects.onDecrypted(action.contactId, action.messageId, action.part, action.envelope)
                }
            }
            // A receipt, a card, a profile, a heartbeat. Never a bubble, never receipted.
            is CfeAction.ControlFrameDecrypted -> handle(action.messageId) {
                effects.onControlFrame(action.contactId, action.messageId, action.control, action.body, action.envelope)
            }
            // A type this version does not know (core 0.106): a row saying so, never its bytes as text.
            is CfeAction.UnsupportedMessage -> handle(action.messageId) {
                effects.heardFrom(action.contactId)
                effects.onUnsupported(
                    action.contactId, action.messageId, action.e2eMessageId, action.contentType.toInt(), action.envelope,
                )
            }
            // Marked by the core and not kept: by the next launch the call is over.
            is CfeAction.CallSignalDecrypted ->
                effects.onCallSignal(action.contactId, action.messageId, action.protoBytes, action.envelope)
            // ── What could not be read ──
            // A failed open answers the messages it gave up, and a decryption error received is
            // answered with a retire and a resend.
            is CfeAction.SendDecryptionError ->
                effects.sendDecryptionError(action.contactId, action.messageId, action.payload, action.enveloped)
            is CfeAction.SessionRetired -> effects.sessionRetired(action.contactId, action.withoutOneTimePrekey)
            is CfeAction.ResendMessage -> effects.resendMessage(action.contactId, action.messageId)
            // Its key was spent and nothing says what for: the sign of a message lost, or the same
            // payload under another envelope id (todo 428). The line is the counter. No receipt
            // either way: it was not delivered by this copy.
            is CfeAction.DuplicateDropped -> if (!action.recorded) {
                Log.e(TAG, "DUPLICATE_WITHOUT_MARK ${action.messageId.take(8)}… — its key is spent and nothing records it handled: possibly lost")
            }
            is CfeAction.MalformedDropped -> Log.i(TAG, "malformed ${action.messageId.take(8)}… — dropped")
            is CfeAction.MarkMessageDelivered -> effects.markDelivered(action.messageId)
            is CfeAction.NotifyNewMessage -> effects.notifyNewMessage(action.chatId, action.preview)
            is CfeAction.NotifySessionCreated -> Log.i(TAG, "session created ${action.contactId.take(8)}…")
            is CfeAction.NotifyError -> Log.e(TAG, "CFE ${action.code}: ${action.message}")
            // Answers to a message, read where it was asked ([MessageProcessor.route]).
            is CfeAction.MessageQueuedPendingInit,
            is CfeAction.OpenReceiving,
            is CfeAction.SendEncryptedMessage,
            -> Log.d(TAG, "CFE answer for its caller: ${action::class.simpleName}")
            is CfeAction.OpenSession -> answerOpenSession(action.contactId)
            // Answers to a send's `SessionNeeded`, read where it was asked ([needSession]).
            is CfeAction.OpenInFlight,
            is CfeAction.SessionHeld,
            -> Log.d(TAG, "CFE send answer off its send: ${action::class.simpleName}")
            // The core opened from a stale bundle (no session held, the peer away longer
            // than a rotation takes): marked until the peer is heard from.
            is CfeAction.SessionOpenedAtRisk -> sessionManager.openedAtRisk(action.contactId)
            // Between the core and its store since `keepOpenedIn`; here only if that was not called.
            is CfeAction.CheckAckInDb,
            is CfeAction.PersistAck,
            is CfeAction.PruneAckStore,
            -> Log.e(TAG, "${action::class.simpleName} — the core was given no store to keep messages in")
        }
    }

    /** [write] is all that [messageId] asks for; only then does the core let it go. */
    private suspend fun handle(messageId: String, write: suspend () -> Unit) {
        write()
        effects.handled(messageId)
    }

    private companion object {
        const val TAG = "CfeTimerBridge"

        /** The core's code for a refused answer to `OpenSession` (`handle_session_bundle_fetched`). */
        const val OPEN_SESSION_REFUSED = "OPEN_SESSION_REFUSED"
    }
}
