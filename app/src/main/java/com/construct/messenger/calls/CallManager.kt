package com.construct.messenger.calls

import com.construct.messenger.data.repository.SuspendedAccount
import com.construct.messenger.diagnostics.Log
import io.grpc.Status
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import shared.proto.signaling.v1.SignalingServiceOuterClass.SignalErrorCode
import shared.proto.signaling.v1.SignalingServiceOuterClass.SignalRequest
import shared.proto.signaling.v1.SignalingServiceOuterClass.SignalResponse
import shared.proto.signaling.v1.Webrtc.CallAnswer
import shared.proto.signaling.v1.Webrtc.CallOffer
import shared.proto.signaling.v1.Webrtc.CallType
import shared.proto.signaling.v1.Webrtc.HangupReason
import shared.proto.signaling.v1.Webrtc.IceCandidate
import shared.proto.signaling.v1.Webrtc.TurnCredentials
import shared.proto.signaling.v1.Webrtc.WebRTCSignal
import uniffi.construct_core.CallAnswerDisposition
import uniffi.construct_core.CallAcceptStep
import uniffi.construct_core.CallDialAction
import uniffi.construct_core.CallDue
import uniffi.construct_core.CallEnded
import uniffi.construct_core.CallFailure
import uniffi.construct_core.CallHangupRoute
import uniffi.construct_core.CallIceStep
import uniffi.construct_core.CallLocalHangup
import uniffi.construct_core.CallMachine
import uniffi.construct_core.CallOfferStep
import uniffi.construct_core.CallRemoteHangupStep
import uniffi.construct_core.CallSnapshot
import uniffi.construct_core.CallStreamStep
import uniffi.construct_core.callTimings

/**
 * One call at a time: its state, its signals, its timers. **Canon:** iOS `CallManager` — the
 * same transitions, the same guards, the same names where Kotlin allows.
 *
 * Everything runs on one thread ([scope] is confined to it), as iOS runs on the main actor: no
 * two handlers interleave except at a suspension, and after every suspension a handler checks
 * that the call it started with is still [active] — a hangup or a glare may have replaced it.
 *
 * Signals in come from [CallSignalInbox], collected from [start] at app start: an offer that
 * arrives before anyone listens is gone (a `SharedFlow` keeps nothing for a late collector).
 * Signals out go through one queue per call, so the server gets them in the order they were
 * made — offer, candidates, hangup.
 *
 * A call reaches every device of the person called and talks to the one that answers
 * ([CallDeviceRouting], vault `decisions/a-call-rings-every-device.md`): every signal out is
 * addressed to devices, never to an account, and every signal in is weighed by the device the
 * core opened it under.
 *
 * Where Android differs, it is because a carrier iOS has does not exist here — there is no VoIP
 * push, so the offer is how a call arrives and busy is decided on it (the core's `callOnOffer`),
 * and an unanswered call ends on the machine's deadline because no CallKit screen does it.
 *
 * The call's state is the core's call machine (construct-rules `call_machine`, todo 295 step 5),
 * shared with iOS and construct-client: phase, devices, the answer, a held offer, media, the
 * stream and ICE-restart budgets, ended ids and deadlines. Every change goes through
 * [withMachine]; [ActiveCall] keeps this platform's resources only.
 */
@Singleton
class CallManager internal constructor(
    private val signals: CallSignalPort,
    private val signaling: CallSignalingPort,
    private val peers: CallPeers,
    private val mediaFactory: CallMedia.Factory,
    private val inbox: CallSignalInbox,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val history: CallHistoryPort = CallHistoryPort.None,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Inject
    constructor(
        signals: CallSignalPort,
        signaling: CallSignalingPort,
        peers: CallPeers,
        mediaFactory: CallMedia.Factory,
        inbox: CallSignalInbox,
        history: CallHistoryPort,
    ) : this(
        signals, signaling, peers, mediaFactory, inbox,
        CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1)),
        System::currentTimeMillis,
        history,
    )

    private val _state = MutableStateFlow<CallState>(CallState.Idle)
    val state: StateFlow<CallState> = _state.asStateFlow()

    private val _quality = MutableStateFlow(CallQuality.GOOD)
    val quality: StateFlow<CallQuality> = _quality.asStateFlow()

    private val _lastError = MutableStateFlow<CallError?>(null)
    val lastError: StateFlow<CallError?> = _lastError.asStateFlow()

    /** The camera on both sides of the current call. Fresh for every call, like [quality]. */
    private val _video = MutableStateFlow(CallVideoState())
    val video: StateFlow<CallVideoState> = _video.asStateFlow()

    /**
     * Where each side's video is drawn. They outlive a call's media, so the screen adds its view
     * whenever it appears and every new media is handed the same ones.
     */
    private val videoOut = mapOf(CallVideoSide.LOCAL to VideoFanOut(), CallVideoSide.REMOTE to VideoFanOut())

    fun addVideoSink(side: CallVideoSide, sink: org.webrtc.VideoSink) = videoOut.getValue(side).add(sink)

    fun removeVideoSink(side: CallVideoSide, sink: org.webrtc.VideoSink) = videoOut.getValue(side).remove(sink)

    private var active: ActiveCall? = null
    private val machine = CallMachine()
    /** The machine's call as of its last change. */
    private var machineCall: CallSnapshot? = null
    /** The one timer, at the machine's next deadline. */
    private var deadline: Job? = null
    private var started = false

    /**
     * Run [change] on the machine, then bring this side in line: the snapshot, the phase the screen
     * shows, and the one timer.
     */
    private fun <T> withMachine(change: (CallMachine) -> T): T {
        val result = change(machine)
        machineCall = machine.active()
        val snapshot = machineCall
        val call = active
        if (snapshot != null && call != null && call.session.id == snapshot.callId) {
            val next = CallRuleWire.state(snapshot.phase, call.session, snapshot.answeredAtMs ?: nowMs())
            if (next != _state.value) _state.value = next
        }
        rearmDeadline()
        return result
    }

    private fun rearmDeadline() {
        deadline?.cancel()
        deadline = null
        val at = machine.nextDeadline() ?: return
        deadline = scope.launch {
            delay((at - nowMs()).coerceAtLeast(0))
            deadlinePassed()
        }
    }

    private suspend fun deadlinePassed() {
        val due = withMachine { it.tick(nowMs()) } ?: return
        val call = active ?: return
        when (due) {
            is CallDue.Unanswered -> {
                Log.i(TAG, "unanswered for ${callTimings().unansweredMs / 1000}s ${describe(call)}")
                openStream(call)
                sendHangup(call, due.hangup)
                finish(call, CallEndReason.Hangup(CallRuleWire.proto(due.hangup.reason)), due.hangup.ended)
            }
            is CallDue.NoOffer -> failed(call, CallEndReason.Local("No offer received"), due.failure)
            CallDue.RestartIce -> restartIce(call)
        }
    }

    /** Subscribe to incoming signals. Once, from `Application.onCreate` — before anything can deliver one. */
    fun start() {
        if (started) return
        started = true
        scope.launch { inbox.signals.collect { onSignal(it) } }
    }

    // ── What the user does ──────────────────────────────────────────────────

    /** [video]: the video button — the camera comes on as soon as there is a sender. */
    fun startOutgoingCall(peerUserId: String, video: Boolean = false) {
        scope.launch { startOutgoing(peerUserId, video) }
    }

    fun answer() {
        scope.launch {
            val call = active ?: return@launch
            answer(call)
        }
    }

    /** Hang up, or decline a call still ringing. */
    fun end() {
        scope.launch {
            val call = active ?: return@launch
            Log.i(TAG, "end requested ${describe(call)}")
            endLocally(call)
        }
    }

    fun setMuted(muted: Boolean) {
        scope.launch { active?.media?.setMuted(muted) }
    }

    // ── The camera ──────────────────────────────────────────────────────────

    /** The camera button. Without camera access it stays off and [lastError] says why. */
    fun setCameraOn(on: Boolean) {
        scope.launch { turnCamera(on) }
    }

    fun switchCamera() {
        scope.launch {
            if (active == null || !_video.value.localCameraOn) return@launch
            updateCamera { it.copy(facing = it.facing.flipped) }
        }
    }

    /** Nobody sees the app: Android takes the camera away, and the peer is told it is off. */
    fun setInBackground(background: Boolean) {
        scope.launch {
            if (active == null || _video.value.inBackground == background) return@launch
            updateCamera { it.copy(inBackground = background) }
        }
    }

    private fun turnCamera(on: Boolean) {
        if (active == null) return
        if (on && !mediaFactory.cameraAllowed()) {
            Log.i(TAG, "camera on refused — no camera access")
            _lastError.value = CallError.CAMERA_DENIED
            return
        }
        updateCamera { it.copy(localCameraOn = on) }
    }

    /** Bring the sender in line with [video] — after an offer, when the sender may have appeared. */
    private fun applyCamera() = updateCamera { it }

    /**
     * The one way our side of [video] changes: the change ([CallVideoState.apply], which says what
     * the peer must be told), then the sender brought in line, then the peer told. **Canon:** iOS
     * `CallManager.updateCamera`.
     */
    private fun updateCamera(change: (CallVideoState) -> CallVideoState) {
        val call = active ?: return
        val media = call.media
        val result = _video.value.apply(media?.canSendVideo, change)
        _video.value = result.state
        media?.setCameraOn(result.state.capturing && !result.state.inBackground, result.state.facing)
        // Before media connects nothing is sent: onConnected says it then.
        val announce = result.announce ?: return
        if (machineCall?.mediaConnected == true) sendMediaUpdate(call, announce)
    }

    private fun sendMediaUpdate(call: ActiveCall, cameraOn: Boolean) {
        sendE2ee(call, signal(call).setMediaUpdate(CallVideoSignal.mediaUpdate(cameraOn, nowMs())).build())
        Log.i(TAG, "camera ${if (cameraOn) "on" else "off"} announced ${describe(call)}")
    }

    /**
     * A video call is answered with the camera on ([CallVideoSignal.answersWithCamera]). An offer
     * that comes once media exists (a re-offer) turns it on now.
     */
    private fun takeUpVideoCall(call: ActiveCall, callType: CallType) {
        if (!call.session.isIncoming || call.startsWithCamera || !CallVideoSignal.answersWithCamera(callType)) return
        call.startsWithCamera = true
        if (call.media != null) turnCamera(true)
    }

    fun clearLastError() {
        _lastError.value = null
    }

    /** Leave the "ended" screen before the auto-clear does. */
    fun dismissEnded() {
        if (_state.value is CallState.Ended) _state.value = CallState.Idle
    }

    // ── Outgoing ────────────────────────────────────────────────────────────

    private suspend fun startOutgoing(peerUserId: String, video: Boolean) {
        if (!peers.mayCall()) {
            Log.i(TAG, "not calling ${peerUserId.take(8)}… — the account is suspended")
            _lastError.value = CallError.ACCOUNT_SUSPENDED
            return
        }
        if (!peers.isCallable(peerUserId)) {
            Log.i(TAG, "SECURITY[call_gate]: outgoing call to ${peerUserId.take(8)}… — not a contact")
            _lastError.value = CallError.NOT_A_CONTACT
            return
        }
        val callId = UUID.randomUUID().toString()
        when (withMachine { it.dial(callId, peerUserId, nowMs()) }) {
            CallDialAction.ANSWER_INSTEAD -> {
                Log.i(TAG, "glare: calling ${peerUserId.take(8)}… while they call us — answering instead")
                active?.let { answer(it) }
                return
            }
            CallDialAction.BUSY -> {
                Log.i(TAG, "busy — not calling ${peerUserId.take(8)}…")
                _lastError.value = CallError.BUSY
                return
            }
            CallDialAction.START -> Unit
        }

        val session = CallSession(callId, peerUserId, peers.name(peerUserId), CallSession.Direction.OUTGOING, isVideo = video)
        val call = begin(session, CallState.Dialing(session))
        call.startsWithCamera = video
        try {
            // The caller's name stays empty: the callee names us from its own contacts (iOS does
            // the same with the name the push carries), and the server needs no name to route.
            val init = signaling.initiateCall(session.id, peerUserId, callerName = "", video = video)
            if (active !== call) return
            Log.i(TAG, "InitiateCall: calleeOnline=${init.calleeOnline} call=${session.id.take(8)}…")
            val offered = signals.offerDevices(peerUserId)
            if (active !== call) return
            check(offered.isNotEmpty()) { "no device of the callee to ring" }
            withMachine { it.offerSent(offered) }
            Log.i(TAG, "ringing ${offered.size} device(s) ${describe(call)}")
            call.turn = fetchTurn(session.id)
            if (active !== call) return
            openStream(call)
            val media = ensureMedia(call, CallMedia.Role.CALLER)
            val sdp = media.createOffer()
            if (active !== call) return
            if (!sendOffer(call, sdp, isIceRestart = false)) throw IllegalStateException("offer not sent")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "outgoing call setup failed: ${e.message}")
            val status = Status.fromThrowable(e)
            _lastError.value = when {
                SuspendedAccount.isNamedBy(e) -> CallError.ACCOUNT_SUSPENDED
                status.code == Status.Code.PERMISSION_DENIED -> CallError.NOT_A_CONTACT
                status.description?.contains("busy", ignoreCase = true) == true -> CallError.BUSY
                else -> CallError.SETUP_FAILED
            }
            // InitiateCall may already have made the callee ring; the failure's hangup tells them
            // and the server ([endActive]), on the stream too once it is open.
            if (active !== call) return
            openStream(call)
            endActive(CallEndReason.Local("Call setup failed"))
        }
    }

    /**
     * TURN, three tries, then STUN only — which on a mobile or symmetric NAT rarely connects, so a
     * transient failure is worth retrying. A rate limit is not: retrying spends the budget faster.
     */
    private suspend fun fetchTurn(callId: String): TurnCredentials? {
        for (attempt in 1..3) {
            try {
                val turn = signaling.turnCredentials(callId)
                if (turn.urlsCount > 0) return turn
                Log.i(TAG, "TURN $attempt/3: no urls")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "TURN $attempt/3 failed: ${e.message}")
                if (Status.fromThrowable(e).code == Status.Code.RESOURCE_EXHAUSTED) break
            }
            if (attempt < 3) delay(400L * attempt)
        }
        Log.i(TAG, "TURN unavailable — STUN only (call=${callId.take(8)}…)")
        return null
    }

    /** Every offer leaves here. An empty one is refused: the far side would wait 45 s on it. */
    private suspend fun sendOffer(call: ActiveCall, sdp: String, isIceRestart: Boolean): Boolean {
        if (!CallRules.offerSdpIsUsable(sdp)) {
            Log.w(TAG, "refusing an offer with no SDP (iceRestart=$isIceRestart) ${describe(call)}")
            return false
        }
        val offer = CallOffer.newBuilder()
            .setSdp(sdp)
            .setCallType(CallVideoSignal.offerCallType(_video.value, call.startsWithCamera))
            .setCallerDeviceId(myDevice())
            .setCallerUserId(peers.myUserId().orEmpty())
            .setOfferedAt(nowMs())
        val sent = sendE2ee(call, signal(call).setOffer(offer).build()).await()
        Log.i(TAG, "${if (isIceRestart) "ICE restart offer" else "offer"} ${if (sent) "sent" else "NOT sent"} sdp=${sdp.length}b ${describe(call)}")
        return sent
    }

    // ── Incoming ────────────────────────────────────────────────────────────

    private suspend fun onSignal(incoming: CallSignalInbox.Incoming) {
        val signal = incoming.signal
        val from = incoming.deviceId
        val call = active?.takeIf { it.session.id == signal.callId }
        // After an answer only the chosen device speaks; a hangup and an answer weigh it themselves.
        if (call != null && signal.signalCase !in WEIGHED_BY_DEVICE && !CallDeviceRouting.admits(from, machineCall?.chosen)) {
            Log.i(TAG, "signal ${signal.signalCase} from ${from.take(8)}…, not this call's device — dropped ${describe(call)}")
            return
        }
        when (signal.signalCase) {
            WebRTCSignal.SignalCase.OFFER -> onOffer(signal.callId, incoming.accountId, from, signal.offer)
            WebRTCSignal.SignalCase.ANSWER -> if (call != null) answerFrom(call, from, signal.answer.sdp)
            WebRTCSignal.SignalCase.ICE_CANDIDATE -> if (call != null) remoteCandidates(call, from, listOf(signal.iceCandidate))
            WebRTCSignal.SignalCase.ICE_CANDIDATES -> if (call != null) remoteCandidates(call, from, signal.iceCandidates.candidatesList)
            WebRTCSignal.SignalCase.HANGUP -> if (call != null) remoteHangup(call, from, signal.hangup.reason)
            WebRTCSignal.SignalCase.BUSY -> if (call != null) remoteHangup(call, from, HangupReason.HANGUP_REASON_BUSY)
            WebRTCSignal.SignalCase.RINGING -> if (call != null) withMachine { it.ringing() }
            WebRTCSignal.SignalCase.MEDIA_UPDATE -> if (call != null) {
                val on = CallVideoSignal.remoteCameraOn(signal.mediaUpdate) ?: return
                _video.value = _video.value.copy(remoteCameraOn = on)
                Log.i(TAG, "peer camera ${if (on) "on" else "off"} ${describe(call)}")
            }
            else -> Unit
        }
        if (call == null && signal.signalCase != WebRTCSignal.SignalCase.OFFER) {
            Log.i(TAG, "signal ${signal.signalCase} for no current call (${signal.callId.take(8)}…) — dropped")
        }
    }

    /**
     * An SDP offer, out of the Double Ratchet. What it means is the core's rule (`callOnOffer`,
     * todo 295), shared with iOS and construct-client; this reads the call held here into it and
     * does what it says. [callerDevice]: the device the core opened the offer under — the call it
     * starts or completes talks to that device and no other.
     */
    private suspend fun onOffer(callId: String, callerId: String, callerDevice: String, offer: CallOffer) {
        // The server gives a suspended account neither relay nor signalling, so the call could not
        // be taken. One already up when the suspension came goes on.
        if (active?.session?.id != callId && !peers.mayCall()) {
            Log.i(TAG, "offer not rung — the account is suspended (call=${callId.take(8)}…)")
            return
        }
        val recentlyEnded = machine.recentlyEnded(callId, nowMs())
        val step = withMachine {
            it.offer(callId, callerId, callerDevice, CallRules.offerSdpIsUsable(offer.sdp), peers.myUserId().orEmpty(), nowMs())
        }
        when (step) {
            CallOfferStep.Ignore ->
                if (recentlyEnded) {
                    Log.i(TAG, "offer for ended call ${callId.take(8)}… — not ringing again")
                } else {
                    // An offer that cannot be negotiated would ring for a call that cannot connect.
                    Log.w(TAG, "offer from ${callerId.take(8)}… carries no SDP — not ringing (call=${callId.take(8)}…)")
                }
            CallOfferStep.Busy -> {
                Log.i(TAG, "busy — refusing call ${callId.take(8)}… from ${callerId.take(8)}…")
                scope.launch { signals.send(callerId, callerDevice, CallSignalWire.hangup(callId, myDevice(), HangupReason.HANGUP_REASON_BUSY, nowMs())) }
            }
            CallOfferStep.KeepOurs -> Log.i(TAG, "glare: keeping our call to ${callerId.take(8)}… — ignoring theirs")
            // RESUME_ANSWER is not reached here: a call starts only from its offer. Were it, holding
            // the offer is where the answer would find it.
            CallOfferStep.Hold, CallOfferStep.ResumeAnswer -> {
                val call = active?.takeIf { it.session.id == callId } ?: return
                takeUpVideoCall(call, offer.callType)
                holdOffer(call, offer.sdp)
            }
            CallOfferStep.Renegotiate -> {
                val call = active?.takeIf { it.session.id == callId } ?: return
                renegotiate(call, offer.sdp)
            }
            is CallOfferStep.Fail -> {
                val call = active ?: return
                Log.w(TAG, "offer for the call in progress carries no SDP — ending rather than waiting on it ${describe(call)}")
                failed(call, CallEndReason.Local("Offer handling failed"), step.failure)
            }
            is CallOfferStep.ReplaceOutgoing -> {
                Log.i(TAG, "glare: yielding our call to ${callerId.take(8)}… — taking theirs")
                ringNewCall(callId, callerId, offer.sdp, offer.callType)
            }
            CallOfferStep.Ring -> ringNewCall(callId, callerId, offer.sdp, offer.callType)
        }
    }

    /** A call this device first hears of from its offer. */
    private suspend fun ringNewCall(callId: String, callerId: String, sdp: String, callType: CallType) {
        val session = CallSession(callId, callerId, peers.name(callerId), CallSession.Direction.INCOMING, isVideo = CallVideoSignal.answersWithCamera(callType))
        val call = begin(session, CallState.Incoming(session))
        takeUpVideoCall(call, callType)
        call.pendingOfferSdp = sdp
        Log.i(TAG, "incoming call ${callId.take(8)}… from ${callerId.take(8)}… sdp=${sdp.length}b")
    }

    /**
     * Another offer for a call that is ringing here — the caller re-offered before we answered.
     * It replaces the held one; consent, not the offer, starts negotiation.
     */
    private fun holdOffer(call: ActiveCall, sdp: String) {
        // An offer without SDP never gets here: the machine ends the call over it.
        call.pendingOfferSdp = sdp
        Log.i(TAG, "holding the offer until the user answers ${describe(call)}")
    }

    /**
     * The user answered. The offer is always held by now: on Android a call starts ringing only
     * from its offer (there is no VoIP push to outrun it), so iOS's "answered before the offer"
     * wait has no order that reaches it here.
     */
    private suspend fun answer(call: ActiveCall) {
        // The machine moves a ringing call to connecting; anything else is not an answer.
        if (withMachine { it.accept(nowMs()) } == CallAcceptStep.IGNORE) return
        try {
            call.turn = fetchTurn(call.session.id)
            if (active !== call) return
            ensureMedia(call, CallMedia.Role.CALLEE)
            val held = call.pendingOfferSdp?.takeIf(CallRules::offerSdpIsUsable) ?: error("no offer held")
            applyOfferAndAnswer(call, held)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "accept failed: ${e.message}")
            if (active === call) endActive(CallEndReason.Local("Accept failed"))
        }
    }

    /** Apply the held offer and answer it — with the candidates that waited for it in between. */
    private suspend fun applyOfferAndAnswer(call: ActiveCall, sdp: String) {
        val media = call.media ?: error("no media after ensureMedia")
        media.setRemoteOffer(sdp)
        call.pendingOfferSdp = null
        applyCamera()
        drainCandidates(call)
        val answer = media.createAnswer()
        check(answer.isNotEmpty()) { "createAnswer returned no SDP" }
        if (active !== call) return
        sendAnswer(call, answer)
        withMachine { it.answered(nowMs()) }
        // The stream carries our presence; without a ringing on it the server reaps the call
        // as callee-offline seconds after media is up.
        openStream(call)
        sendStream(call, CallSignalWire.ringing(call.session.id, myDevice(), nowMs()))
    }

    /** An offer for a call under way: the caller restarting ICE. */
    private suspend fun renegotiate(call: ActiveCall, sdp: String) {
        try {
            check(CallRules.offerSdpIsUsable(sdp)) { "remote offer carries no SDP" }
            val media = ensureMedia(call, if (call.session.isIncoming) CallMedia.Role.CALLEE else CallMedia.Role.CALLER)
            media.setRemoteOffer(sdp)
            applyCamera()
            val answer = media.createAnswer()
            check(answer.isNotEmpty()) { "createAnswer returned no SDP" }
            if (active !== call) return
            sendAnswer(call, answer)
            // The machine stamps the answer once: duration is counted from the first.
            withMachine { it.answered(nowMs()) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "offer handling failed: ${e.message}")
            if (active === call) endActive(CallEndReason.Local("Offer handling failed"))
        }
    }

    /**
     * An answer from [from]. The first one picks the device the call talks to, and the other
     * devices that rang are told it was taken elsewhere; a later one from another device is told
     * the same and goes no further.
     */
    private suspend fun answerFrom(call: ActiveCall, from: String, sdp: String) {
        if (call.session.isIncoming) {
            if (CallDeviceRouting.admits(from, machineCall?.chosen)) remoteAnswer(call, sdp)
            return
        }
        when (val decision = withMachine { it.answerFrom(call.session.id, from) }) {
            null -> return
            is CallAnswerDisposition.ReleaseLate -> {
                Log.i(TAG, "late answer from ${from.take(8)}… — taken elsewhere ${describe(call)}")
                release(call, listOf(decision.device))
            }
            is CallAnswerDisposition.Accept -> {
                if (decision.release.isNotEmpty()) {
                    Log.i(TAG, "answered on ${from.take(8)}…, releasing ${decision.release.size} other device(s) ${describe(call)}")
                    release(call, decision.release)
                }
                remoteAnswer(call, sdp)
            }
        }
    }

    /** A hangup or a busy from [from]: a decline anywhere ends the call, busy only takes one device out. */
    private fun remoteHangup(call: ActiveCall, from: String, reason: HangupReason) {
        when (val step = withMachine { it.hangupFrom(call.session.id, from, CallRuleWire.reason(reason), nowMs()) }) {
            CallRemoteHangupStep.Ignore ->
                Log.i(TAG, "hangup from ${from.take(8)}…, not this call's device — ignored ${describe(call)}")
            is CallRemoteHangupStep.DropDevice ->
                Log.i(TAG, "${from.take(8)}… is busy — ringing ${step.remaining.size} other device(s) ${describe(call)}")
            is CallRemoteHangupStep.End -> {
                release(call, step.release)
                // The peer knows; the server does not until our stream says so (AC92380B). Another
                // of our devices taking it goes nowhere: a callee hangup on the stream would end the
                // sibling's call (`remove_call`). The route says which.
                val proto = CallRuleWire.proto(step.reason)
                sendHangup(call, proto, step.route, emptyList())
                finish(call, CallEndReason.Hangup(proto), step.ended)
            }
        }
    }

    /** Tell [devices] the call was taken elsewhere — E2EE, on the call's queue, never on the stream. */
    private fun release(call: ActiveCall, devices: List<String>) {
        if (devices.isEmpty()) return
        val hangup = CallSignalWire.hangup(call.session.id, myDevice(), HangupReason.HANGUP_REASON_ACCEPTED_ELSEWHERE, nowMs())
        enqueue(call) { devices.map { it to hangup } }
    }

    private suspend fun remoteAnswer(call: ActiveCall, sdp: String) {
        val media = call.media ?: return
        try {
            media.setRemoteAnswer(sdp)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "remote answer not applied: ${e.message}")
            return
        }
        if (active !== call) return
        // The machine stamps only the first answer; a later one answers an ICE restart.
        withMachine { it.answered(nowMs()) }
        Log.i(TAG, "answer applied ${describe(call)}")
    }

    private suspend fun remoteCandidates(call: ActiveCall, deviceId: String, candidates: List<IceCandidate>) {
        for (ice in candidates) {
            val line = signals.openCandidate(deviceId, ice)
            if (line == null) {
                Log.w(TAG, "candidate from ${deviceId.take(8)}… did not open — dropped")
                continue
            }
            if (active !== call) return
            val candidate = CallIce(line, ice.sdpMid, ice.sdpMLineIndex)
            val media = call.media
            if (media == null || CallRules.bufferRemoteCandidate(CallRules.offerSdpIsUsable(call.pendingOfferSdp), hasMedia = true)) {
                call.pendingRemoteCandidates += candidate
            } else {
                runCatching { media.addRemoteCandidate(candidate) }.onFailure { Log.w(TAG, "candidate not added: ${it.message}") }
            }
        }
    }

    private suspend fun drainCandidates(call: ActiveCall) {
        val media = call.media ?: return
        val buffered = call.pendingRemoteCandidates.toList()
        call.pendingRemoteCandidates.clear()
        if (buffered.isNotEmpty()) Log.i(TAG, "applying ${buffered.size} buffered candidate(s)")
        buffered.forEach { c -> runCatching { media.addRemoteCandidate(c) }.onFailure { Log.w(TAG, "candidate not added: ${it.message}") } }
    }

    private fun sendAnswer(call: ActiveCall, sdp: String) {
        val answer = CallAnswer.newBuilder()
            .setSdp(sdp)
            .setAnswererDeviceId(myDevice())
            .setAnswererUserId(peers.myUserId().orEmpty())
            .setAnsweredAt(nowMs())
        sendE2ee(call, signal(call).setAnswer(answer).build())
        Log.i(TAG, "answer queued ${describe(call)}")
    }

    // ── Media ───────────────────────────────────────────────────────────────

    private fun ensureMedia(call: ActiveCall, role: CallMedia.Role): CallMedia {
        call.media?.let { return it }
        val media = mediaFactory.create(role, call.turn, listener(call))
        call.media = media
        videoOut.forEach { (side, out) -> media.addVideoSink(side, out) }
        _quality.value = CallQuality.GOOD
        // The caller's sender exists now; the callee's appears with the offer (applyCamera again
        // after setRemoteOffer). Through turnCamera, so a video call is refused without access as the button is.
        if (call.startsWithCamera) turnCamera(true) else applyCamera()
        // Candidates that came before there was anything to give them to.
        if (call.pendingOfferSdp == null) scope.launch { drainCandidates(call) }
        Log.i(TAG, "media created role=$role turn=${if (call.turn != null) "yes" else "STUN only"}")
        return media
    }

    private fun listener(call: ActiveCall) = object : CallMedia.Listener {
        override fun onLocalCandidate(candidate: CallIce) {
            scope.launch { if (active === call) queueLocalCandidate(call, candidate) }
        }

        override fun onConnected() {
            scope.launch {
                if (active !== call) return@launch
                // From here the call outlives its signalling stream; the ICE-restart budget starts over.
                withMachine { it.mediaConnected() }
                // The server never sees the answer (it went by E2EE); this moves the call off the
                // ringing reaper onto the keepalive one.
                sendStream(call, CallSignalWire.connected(call.session.id, myDevice(), nowMs()))
                // The peer has assumed the camera is off; say otherwise. Again on every reconnect,
                // which costs one message and covers one lost on the way.
                if (_video.value.announcedCameraOn) sendMediaUpdate(call, true)
                Log.i(TAG, "media connected ${describe(call)}")
            }
        }

        override fun onFailed() {
            scope.launch {
                if (active !== call) return@launch
                Log.w(TAG, "ICE failed — ending ${describe(call)}")
                endActive(CallEndReason.Local("ICE connection failed"))
            }
        }

        override fun onQuality(quality: CallQuality) {
            scope.launch {
                if (active !== call) return@launch
                _quality.value = quality
                when (quality) {
                    CallQuality.RECONNECTING -> scheduleIceRestart(call)
                    CallQuality.GOOD -> withMachine { it.mediaQuality(false, nowMs()) }
                }
            }
        }
    }

    /**
     * Local candidates go by E2EE — queued and persisted, so they arrive whichever side joined the
     * stream first (the stream relay buffers nothing). Coalesced for 200 ms, sealed one by one,
     * and split so no signal nears the core's padding cap.
     */
    private fun queueLocalCandidate(call: ActiveCall, candidate: CallIce) {
        call.pendingLocalCandidates += candidate
        if (call.iceFlush?.isActive == true) return
        call.iceFlush = scope.launch {
            delay(CallTiming.ICE_FLUSH_MS)
            if (active !== call) return@launch
            val batch = call.pendingLocalCandidates.toList()
            call.pendingLocalCandidates.clear()
            call.iceFlush = null
            if (batch.isEmpty()) return@launch
            // Sealed once per device: a candidate sealed to one device's session opens on no other.
            enqueue(call) {
                targetsOf(call).flatMap { device ->
                    val sealed = batch.map { signals.sealCandidate(device, it.sdpMid, it.sdpMLineIndex, it.sdp) }
                    CallSignalWire.batches(sealed).map { device to CallSignalWire.iceSignal(call.session.id, myDevice(), it, nowMs()) }
                }
            }
            Log.i(TAG, "flushing ${batch.size} candidate(s) ${describe(call)}")
        }
    }

    /**
     * ICE reports `disconnected`. The machine decides: only the caller restarts, after the grace if it
     * has not healed, at most three times per connection — the deadline comes back as [CallDue.RestartIce].
     */
    private fun scheduleIceRestart(call: ActiveCall) {
        val step = withMachine { it.mediaQuality(true, nowMs()) }
        // Media dropping is often the peer hanging up: its HANGUP comes down the message stream,
        // which may itself have died unnoticed. Make the stream prove itself now.
        signals.checkInbound()
        when (step) {
            CallIceStep.CALLEE_WAITS -> Log.i(TAG, "ICE disconnected — the caller restarts")
            CallIceStep.SKIP -> Log.i(TAG, "ICE disconnected — no restart ${describe(call)}")
            CallIceStep.SCHEDULE -> Log.i(TAG, "ICE disconnected — restart after the grace ${describe(call)}")
        }
    }

    /** The grace passed with ICE still down; the machine counted the attempt. */
    private suspend fun restartIce(call: ActiveCall) {
        val media = call.media ?: return
        try {
            openStream(call)
            val sdp = media.restartIce()
            if (active === call) sendOffer(call, sdp, isIceRestart = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failed restart is logged, not fatal: the call may still heal by itself.
            Log.w(TAG, "ICE restart failed: ${e.message}")
        } finally {
            if (active === call) withMachine { it.iceRestartSent() }
        }
    }

    // ── The signalling stream ───────────────────────────────────────────────

    private fun openStream(call: ActiveCall) {
        if (call.outbound != null) return
        val outbound = Channel<SignalRequest>(Channel.UNLIMITED)
        call.outbound = outbound
        call.stream = scope.launch {
            try {
                signaling.stream(outbound).collect { onStream(call, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "signalling stream failed: ${e.message}")
            }
            onStreamClosed(call, outbound)
        }
        Log.i(TAG, "signalling stream opening ${describe(call)}")
    }

    private fun onStream(call: ActiveCall, response: SignalResponse) {
        if (active !== call) return
        when (response.responseCase) {
            SignalResponse.ResponseCase.ERROR -> {
                Log.w(TAG, "signalling error ${response.error.code}: ${response.error.message}")
                // A dropped candidate burst — not the end of the call.
                if (response.error.code != SignalErrorCode.SIGNAL_ERROR_CODE_RATE_LIMITED) endActive(CallEndReason.Error(response.error.code))
            }
            SignalResponse.ResponseCase.SIGNAL -> {
                val signal = response.signal
                if (!CallSignalWire.admittedOnStream(signal)) {
                    Log.w(TAG, "SECURITY[call_gate]: refused ${signal.signalCase} on the signalling stream — SDP arrives E2EE only")
                    return
                }
                when (signal.signalCase) {
                    WebRTCSignal.SignalCase.RINGING -> withMachine { it.ringing() }
                    WebRTCSignal.SignalCase.BUSY -> endActive(CallEndReason.Hangup(HangupReason.HANGUP_REASON_BUSY))
                    WebRTCSignal.SignalCase.HANGUP -> {
                        Log.i(TAG, "hangup on the stream reason=${signal.hangup.reason}")
                        endActive(CallEndReason.Hangup(signal.hangup.reason))
                    }
                    WebRTCSignal.SignalCase.ICE_CANDIDATE, WebRTCSignal.SignalCase.ICE_CANDIDATES -> scope.launch {
                        // Opened on the pinned device when none is chosen yet, but never chosen by it:
                        // choosing is the first answer's.
                        val device = machineCall?.chosen ?: signals.peerDevice(call.session.peerUserId) ?: return@launch
                        val list = if (signal.hasIceCandidate()) listOf(signal.iceCandidate) else signal.iceCandidates.candidatesList
                        remoteCandidates(call, device, list)
                    }
                    else -> Unit
                }
            }
            // The server's "someone calls you" for an idle phone with a stream open. Ours is open
            // only during a call; the offer, which carries the SDP, is how a call arrives here.
            SignalResponse.ResponseCase.INCOMING_CALL -> Log.i(TAG, "incoming-call notice on the stream — the E2EE offer rings, not this")
            else -> Unit
        }
    }

    private fun onStreamClosed(call: ActiveCall, outbound: Channel<SignalRequest>) {
        if (active !== call || call.outbound !== outbound) return
        // The machine decides: reopen within the budget (3 before media, 5 after), then keep the
        // call only while media bounds it — the stream is the only path for the server's own hangup.
        when (val step = withMachine { it.streamClosed(nowMs()) }) {
            CallStreamStep.Reconnect -> {
                call.outbound = null
                Log.i(TAG, "signalling stream closed — reopening ${describe(call)}")
                openStream(call)
            }
            CallStreamStep.KeepOnMessagePath -> {
                call.outbound = null
                Log.i(TAG, "signalling stream closed — call stays on the message path")
            }
            is CallStreamStep.End -> {
                Log.w(TAG, "signalling stream gone before media, nothing else bounds the call — ending")
                failed(call, CallEndReason.Local("Signal stream closed"), step.failure)
            }
            null -> Unit
        }
    }

    private fun sendStream(call: ActiveCall, signal: WebRTCSignal) {
        call.outbound?.trySend(CallSignalWire.routed(signal))
    }

    // ── Signals out, hangup, end ────────────────────────────────────────────

    private fun signal(call: ActiveCall) = WebRTCSignal.newBuilder()
        .setCallId(call.session.id)
        .setSenderDeviceId(myDevice())
        .setTimestamp(nowMs())

    /** To every device the call is talking to now ([targetsOf]), decided in the queue, in order. */
    private fun sendE2ee(call: ActiveCall, signal: WebRTCSignal): CompletableDeferred<Boolean> =
        enqueue(call) { targetsOf(call).map { it to signal } }

    /** The chosen device, else every device that rang, else the pinned one ([CallDeviceRouting.targets]). */
    private suspend fun targetsOf(call: ActiveCall): List<String> {
        // A signal still queued when its call ended goes nowhere: the machine may hold another call
        // by now. A hangup carries its devices with it ([sendHangup]).
        val held = machineCall?.takeIf { it.callId == call.session.id } ?: return emptyList()
        val pinned = if (held.chosen == null && held.offered.isEmpty()) signals.peerDevice(call.session.peerUserId) else null
        return CallDeviceRouting.targets(held.chosen, held.offered, pinned)
    }

    /**
     * Into the call's queue. [build] runs in the queue — candidates are sealed there, in order with
     * everything else that moves the ratchet. Completes true when a device took what it made.
     */
    private fun enqueue(call: ActiveCall, build: suspend () -> List<Pair<String, WebRTCSignal>>): CompletableDeferred<Boolean> {
        val done = CompletableDeferred<Boolean>()
        if (call.outbox.trySend(Outgoing(build, done)).isFailure) done.complete(false)
        return done
    }

    private fun sendHangup(call: ActiveCall, hangup: CallLocalHangup) =
        sendHangup(call, CallRuleWire.proto(hangup.reason), hangup.route, hangup.targets)

    /**
     * A hangup on [route] (the core's `callHangupRoute`): ours goes to the peer and the server; one
     * the peer sent to the server only (iOS AC92380B); "accepted elsewhere" never to the stream,
     * where the server would end the call for the device that took it. End to end to [targets],
     * fixed now — by the time the queue sends it the call has ended — or, when none is known, the
     * pinned device.
     */
    private fun sendHangup(call: ActiveCall, reason: HangupReason, route: CallHangupRoute, targets: List<String>) {
        val hangup = CallSignalWire.hangup(call.session.id, myDevice(), reason, nowMs())
        if (route.e2ee) {
            enqueue(call) {
                val to = targets.ifEmpty { listOfNotNull(signals.peerDevice(call.session.peerUserId)) }
                to.map { it to hangup }
            }
        }
        val onStream = route.stream && call.outbound != null
        if (onStream) sendStream(call, hangup)
        Log.i(TAG, "hangup reason=$reason e2ee=${route.e2ee} stream=$onStream ${describe(call)}")
    }

    /** Our side ends it: open the stream so the server hears too, tell the peer, end. The machine says how. */
    private fun endLocally(call: ActiveCall) {
        openStream(call)
        val hangup = withMachine { it.hangUp(nowMs()) }
        if (hangup == null) {
            endActive(CallEndReason.Local("Ended without a call"))
            return
        }
        sendHangup(call, hangup)
        finish(call, CallEndReason.Hangup(CallRuleWire.proto(hangup.reason)), hangup.ended)
    }

    private fun begin(session: CallSession, initial: CallState): ActiveCall {
        active?.close()
        val call = ActiveCall(session)
        active = call
        _state.value = initial
        _quality.value = CallQuality.GOOD
        _video.value = CallVideoState()
        // The call's own send queue: one at a time, in order, and nothing from an earlier call ahead of it.
        scope.launch {
            for (o in call.outbox) {
                val ok = try {
                    val addressed = o.build()
                    // Taken when one device took it: an offer that reached two of three devices
                    // rings two, and one device the server no longer knows (NOT_FOUND) failed the
                    // whole call while two rang (2026-11-16). `map` sends to every device first.
                    addressed.isNotEmpty() && addressed.map { (device, signal) -> signals.send(session.peerUserId, device, signal) }.any { it }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "call signal not sent: ${e.message}")
                    false
                }
                o.done.complete(ok)
            }
        }
        return call
    }

    /**
     * End the call for [reason] the machine has not decided yet: a server's, or a failure of ours.
     * A failure is the machine's `fail`, which says whether the peer is told — here, so no failure
     * path ends the call alone: until construct-core 0.76.0 none told, and the other side sat in
     * "connecting" or "calling" until a person hung up (2026-11-16, iOS 779 and this build 724).
     */
    private fun endActive(reason: CallEndReason) {
        val call = active ?: return
        if (reason is CallEndReason.Local) {
            withMachine { it.fail(nowMs()) }?.let { return failed(call, reason, it) }
        }
        finish(call, reason, withMachine { CallRuleWire.end(reason, it, nowMs()) })
    }

    /** A failure the machine ended: its hangup (CONNECTION_FAILED) first, while the call's stream is here, then the teardown. */
    private fun failed(call: ActiveCall, reason: CallEndReason, failure: CallFailure) {
        failure.hangup?.let { sendHangup(call, CallRuleWire.proto(it.reason), it.route, it.targets) }
        finish(call, reason, failure.ended)
    }

    /** Tear the call down here. The history row and its length are the machine's [ended]. */
    private fun finish(call: ActiveCall, reason: CallEndReason, ended: CallEnded?) {
        if (active !== call) return
        Log.i(TAG, "call end reason=$reason ${describe(call)}")
        call.close()
        active = null
        _quality.value = CallQuality.GOOD
        _video.value = CallVideoState()
        val endedState = CallState.Ended(call.session, reason)
        _state.value = endedState
        if (ended == null) {
            Log.w(TAG, "call ${call.session.id.take(8)}… ended here but not in the call machine — no history row")
        } else {
            ended.history?.let { status ->
                history.record(
                    call.session, CallRuleWire.record(status), ended.startedAtMs, nowMs(),
                    ended.durationSeconds.toLong().coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                )
            }
        }
        scope.launch {
            delay(CallTiming.ENDED_AUTO_CLEAR_MS)
            if (_state.value == endedState) _state.value = CallState.Idle
        }
    }

    private fun myDevice(): String = peers.myDeviceId().orEmpty()

    private fun describe(call: ActiveCall) =
        "call=${call.session.id.take(8)}… ${call.session.direction} state=${_state.value::class.simpleName} " +
            "answered=${machineCall?.answeredAtMs != null} media=${machineCall?.mediaConnected == true}"

    /** Signals and the device each one is for. */
    private class Outgoing(val build: suspend () -> List<Pair<String, WebRTCSignal>>, val done: CompletableDeferred<Boolean>)

    private inner class ActiveCall(val session: CallSession) {
        val outbox = Channel<Outgoing>(Channel.UNLIMITED)
        var turn: TurnCredentials? = null
        var media: CallMedia? = null
        var outbound: Channel<SignalRequest>? = null
        var stream: Job? = null
        /** Plaintext SDP of an offer not yet applied; read through [CallRules.offerSdpIsUsable]. */
        var pendingOfferSdp: String? = null
        val pendingRemoteCandidates = mutableListOf<CallIce>()
        val pendingLocalCandidates = mutableListOf<CallIce>()
        var iceFlush: Job? = null
        /** Asked for with the video button, or a video call answered: the camera comes on as soon as there is a sender. */
        var startsWithCamera = false

        /**
         * Timers stop and media goes; the send queue is closed, not cancelled, so a hangup already
         * in it still leaves. The stream lives [CallTiming.STREAM_LINGER_MS] longer for the same reason.
         */
        fun close() {
            iceFlush?.cancel()
            media?.close()
            media = null
            outbox.close()
            outbound?.close()
            stream?.let { job -> scope.launch { delay(CallTiming.STREAM_LINGER_MS); job.cancel() } }
        }
    }

    private companion object {
        const val TAG = "Calls"

        /** Signals whose sender is weighed by [CallDeviceRouting] itself, not by the plain admit. */
        val WEIGHED_BY_DEVICE = setOf(WebRTCSignal.SignalCase.ANSWER, WebRTCSignal.SignalCase.HANGUP, WebRTCSignal.SignalCase.BUSY)
    }
}
