package com.construct.messenger.calls

import com.google.protobuf.ByteString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import shared.proto.signaling.v1.SignalingServiceOuterClass.InitiateCallResponse
import shared.proto.signaling.v1.SignalingServiceOuterClass.SignalRequest
import shared.proto.signaling.v1.SignalingServiceOuterClass.SignalResponse
import shared.proto.signaling.v1.Webrtc.CallAnswer
import shared.proto.signaling.v1.Webrtc.CallHangup
import shared.proto.signaling.v1.Webrtc.CallOffer
import shared.proto.signaling.v1.Webrtc.CallType
import shared.proto.signaling.v1.Webrtc.MediaType
import shared.proto.signaling.v1.Webrtc.HangupReason
import shared.proto.signaling.v1.Webrtc.IceCandidate
import shared.proto.signaling.v1.Webrtc.TurnCredentials
import shared.proto.signaling.v1.Webrtc.WebRTCSignal
import uniffi.construct_core.callTimings

/**
 * The call machine against fakes for the core, the server and WebRTC. Each test is one of the
 * orderings iOS lost a call to, or a rule Android had to decide on its own.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallManagerTest {

    private val me = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    /** The core's call timings: the machine's deadlines and budgets. */
    private val timings = callTimings()
    private val peer = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    private val third = "dddddddd-dddd-dddd-dddd-dddddddddddd"

    private class FakeSignals : CallSignalPort {
        val sent = mutableListOf<Pair<String, WebRTCSignal>>()
        /** Every envelope with the device it went to. */
        val sentTo = mutableListOf<Pair<String, WebRTCSignal>>()
        /** (device, candidate line) for every seal. */
        val sealedFor = mutableListOf<Pair<String, String>>()
        /** The devices an offer to an account goes to; one, `dev-<account>`, unless set. */
        val devices = mutableMapOf<String, List<String>>()
        /** Devices the server no longer knows: a send to one is refused (NOT_FOUND). */
        val unknown = mutableSetOf<String>()
        override suspend fun send(peerAccountId: String, deviceId: String, signal: WebRTCSignal): Boolean {
            if (deviceId in unknown) return false
            sent += peerAccountId to signal
            sentTo += deviceId to signal
            return true
        }
        override suspend fun sealCandidate(deviceId: String, sdpMid: String, sdpMLineIndex: Int, candidate: String): IceCandidate =
            also { sealedFor += deviceId to candidate }.let { IceCandidate.newBuilder() }.setCandidate(ByteString.copyFromUtf8("sealed:$candidate")).setSdpMid(sdpMid).setSdpMLineIndex(sdpMLineIndex).build()
        override suspend fun openCandidate(deviceId: String, ice: IceCandidate): String? =
            ice.candidate.toStringUtf8().takeIf { it.startsWith("sealed:") }?.removePrefix("sealed:")
        override suspend fun peerDevice(peerAccountId: String): String = "dev-$peerAccountId"
        override suspend fun offerDevices(peerAccountId: String): List<String> = devices[peerAccountId] ?: listOf("dev-$peerAccountId")
        var inboundChecks = 0
        override fun checkInbound() {
            inboundChecks += 1
        }
    }

    private class FakeSignaling : CallSignalingPort {
        val initiated = mutableListOf<String>()
        val requests = mutableListOf<SignalRequest>()
        var streams = 0
        var responses: Channel<SignalResponse>? = null
        override suspend fun initiateCall(callId: String, calleeUserId: String, callerName: String, video: Boolean): InitiateCallResponse {
            initiated += callId
            return InitiateCallResponse.getDefaultInstance()
        }
        override suspend fun turnCredentials(callId: String?): TurnCredentials = TurnCredentials.newBuilder().addUrls("turn:example:3478").build()
        override fun stream(outbound: Channel<SignalRequest>): Flow<SignalResponse> = channelFlow {
            streams += 1
            val inbound = Channel<SignalResponse>(Channel.UNLIMITED).also { responses = it }
            // As grpc-kotlin does: the call ends when the server ends it, whatever is still being written.
            val writer = launch { for (r in outbound) requests += r }
            for (r in inbound) send(r)
            writer.cancel()
        }

        /** The server ends the stream. */
        fun close() = responses!!.close()

        fun streamSignals() = requests.filter { it.hasRoutedSignal() }.map { it.routedSignal.signal.signalCase }
    }

    private class FakeMedia(val role: CallMedia.Role, val listener: CallMedia.Listener) : CallMedia {
        val log = mutableListOf<String>()
        override suspend fun createOffer() = "local-offer".also { log += "createOffer" }
        override suspend fun setRemoteOffer(sdp: String) {
            log += "setRemoteOffer:$sdp"
            if (sdp.contains("m=video")) hasVideo = true
        }
        override suspend fun createAnswer() = "local-answer".also { log += "createAnswer" }
        override suspend fun setRemoteAnswer(sdp: String) { log += "setRemoteAnswer:$sdp" }
        override suspend fun addRemoteCandidate(candidate: CallIce) { log += "add:${candidate.sdp}" }
        override suspend fun restartIce() = "restart-offer".also { log += "restartIce" }
        override fun setMuted(muted: Boolean) { log += "muted:$muted" }
        override fun close() { log += "close" }

        /** The caller has a sender from the start; the callee once an offer with video is applied. */
        var hasVideo = role == CallMedia.Role.CALLER
        override val canSendVideo get() = hasVideo
        val camera = mutableListOf<Pair<Boolean, CameraFacing>>()
        override fun setCameraOn(on: Boolean, facing: CameraFacing) { camera += on to facing }
        override fun addVideoSink(side: CallVideoSide, sink: org.webrtc.VideoSink) = Unit
        override fun removeVideoSink(side: CallVideoSide, sink: org.webrtc.VideoSink) = Unit
    }

    private class FakePeers(private val me: String, private val contacts: Set<String>) : CallPeers {
        override fun myUserId() = me
        override fun myDeviceId() = "my-device"
        override suspend fun isCallable(userId: String) = userId in contacts
        var suspended = false
        override suspend fun mayCall() = !suspended
        override suspend fun name(userId: String) = "name-${userId.take(4)}"
    }

    private inner class Rig(val test: TestScope, myId: String = me, cameraAllowed: Boolean = true) {
        val signals = FakeSignals()
        val signaling = FakeSignaling()
        val inbox = CallSignalInbox()
        val media = mutableListOf<FakeMedia>()
        val history = mutableListOf<Triple<String, CallRecordStatus, Int>>()
        val peers = FakePeers(myId, setOf(peer, third))
        val calls = CallManager(
            signals, signaling, peers,
            object : CallMedia.Factory {
                override fun create(role: CallMedia.Role, turn: TurnCredentials?, listener: CallMedia.Listener) =
                    FakeMedia(role, listener).also { media += it }
                override fun cameraAllowed() = cameraAllowed
            },
            inbox, test.backgroundScope, { test.testScheduler.currentTime },
            { session, status, _, _, seconds -> history += Triple(session.id, status, seconds) },
        )

        init {
            calls.start()
            test.runCurrent()
        }

        fun deliver(signal: WebRTCSignal, from: String = peer, device: String = "dev-$from") {
            inbox.deliver(CallSignalInbox.Incoming(from, device, signal))
            test.runCurrent()
        }

        /** What went to [device], in order. */
        fun casesTo(device: String) = signals.sentTo.filter { it.first == device }.map { it.second.signalCase }

        fun sentCases(to: String = peer) = signals.sent.filter { it.first == to }.map { it.second.signalCase }
        val state get() = calls.state.value
    }

    private fun offer(callId: String, sdp: String = "remote-offer") =
        WebRTCSignal.newBuilder().setCallId(callId).setOffer(CallOffer.newBuilder().setSdp(sdp)).build()

    private fun answerSignal(callId: String) =
        WebRTCSignal.newBuilder().setCallId(callId).setAnswer(CallAnswer.newBuilder().setSdp("remote-answer")).build()

    private fun hangup(callId: String) =
        WebRTCSignal.newBuilder().setCallId(callId).setHangup(CallHangup.newBuilder().setReason(HangupReason.HANGUP_REASON_NORMAL)).build()

    private fun candidate(callId: String, line: String) =
        WebRTCSignal.newBuilder().setCallId(callId)
            .setIceCandidate(IceCandidate.newBuilder().setCandidate(ByteString.copyFromUtf8("sealed:$line")).setSdpMid("0")).build()

    private fun Rig.outgoingCallId(): String = (state as? CallState.Dialing ?: state as CallState.Active).let {
        (it as? CallState.Dialing)?.session?.id ?: (it as CallState.Active).session.id
    }

    @Test
    fun `an ended call goes to the history once — declined, or answered with its length`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        rig.calls.end()
        runCurrent()
        assertEquals(listOf(Triple("c1", CallRecordStatus.DECLINED, 0)), rig.history)

        advanceTimeBy(CallTiming.ENDED_AUTO_CLEAR_MS + 1)
        rig.deliver(offer("c2"))
        rig.calls.answer()
        runCurrent()
        advanceTimeBy(65_000)
        rig.deliver(hangup("c2"))
        assertEquals(Triple("c2", CallRecordStatus.COMPLETED, 65), rig.history.last())
        assertEquals(2, rig.history.size)
    }

    /**
     * An end the machine did not decide — a failure of ours — still leaves its row: failed before
     * the answer, completed with its length after.
     *
     * Mutation: `endActive` passes no machine end to `finish` — no row at all.
     */
    @Test
    fun `a call that fails goes to the history too`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        rig.media.single().listener.onFailed()
        runCurrent()
        assertEquals(CallRecordStatus.FAILED, rig.history.single().second)

        advanceTimeBy(CallTiming.ENDED_AUTO_CLEAR_MS + 1)
        rig.deliver(offer("c2"))
        rig.calls.answer()
        runCurrent()
        advanceTimeBy(30_000)
        rig.media.last().listener.onFailed()
        runCurrent()
        assertEquals(Triple("c2", CallRecordStatus.COMPLETED, 30), rig.history.last())
    }

    /** Mutation: drop either `mayCall` check. */
    @Test
    fun `a suspended account neither calls nor is rung`() = runTest {
        val rig = Rig(this)
        rig.peers.suspended = true
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        assertEquals(CallError.ACCOUNT_SUSPENDED, rig.calls.lastError.value)
        rig.deliver(offer("c1"))
        assertEquals(CallState.Idle, rig.state)
        assertTrue("nothing said to the caller", rig.signals.sent.isEmpty())
        assertTrue(rig.history.isEmpty())
    }

    /** The other side restarts ICE or adds a camera: that is the call already up. Mutation: ignore every offer. */
    @Test
    fun `a call already up goes on when the account is suspended`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        rig.calls.answer()
        runCurrent()
        rig.media.single().listener.onConnected()
        runCurrent()
        rig.peers.suspended = true
        rig.deliver(offer("c1", sdp = "second-offer"))
        assertTrue("${rig.media.single().log}", "setRemoteOffer:second-offer" in rig.media.single().log)
    }

    @Test
    fun `an offer rings and negotiates nothing until the user answers`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        assertTrue(rig.state is CallState.Incoming)
        assertTrue("no media before consent", rig.media.isEmpty())
        assertTrue("nothing sent before consent", rig.signals.sent.isEmpty())
    }

    @Test
    fun `answering applies the held offer, then the candidates that waited, then answers`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        rig.deliver(candidate("c1", "cand-1"))
        rig.calls.answer()
        runCurrent()
        val media = rig.media.single()
        assertEquals(CallMedia.Role.CALLEE, media.role)
        assertEquals(listOf("setRemoteOffer:remote-offer", "add:cand-1", "createAnswer"), media.log)
        assertEquals(listOf(WebRTCSignal.SignalCase.ANSWER), rig.sentCases())
        assertTrue(rig.state is CallState.Active)
        // Presence on the stream, or the server reaps the call as callee-offline.
        assertEquals(listOf(WebRTCSignal.SignalCase.RINGING), rig.signaling.streamSignals())
    }

    @Test
    fun `an empty offer never rings, and one for a ringing call ends it`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1", sdp = ""))
        assertEquals(CallState.Idle, rig.state)

        rig.deliver(offer("c2"))
        rig.deliver(offer("c2", sdp = ""))
        assertEquals(CallEndReason.Local("Offer handling failed"), (rig.state as CallState.Ended).reason)
    }

    @Test
    fun `a re-offer before the answer replaces the held one`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1", sdp = "first"))
        rig.deliver(offer("c1", sdp = "second"))
        rig.calls.answer()
        runCurrent()
        assertEquals("setRemoteOffer:second", rig.media.single().log.first())
    }

    @Test
    fun `an offer re-delivered after its call ended does not ring again`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        rig.deliver(hangup("c1"))
        assertTrue(rig.state is CallState.Ended)
        rig.deliver(offer("c1"))
        assertTrue("still ended, not ringing", rig.state is CallState.Ended)
        advanceTimeBy(CallTiming.ENDED_AUTO_CLEAR_MS + 1)
        assertEquals(CallState.Idle, rig.state)
        rig.deliver(offer("c1"))
        assertEquals(CallState.Idle, rig.state)
    }

    @Test
    fun `a remote hangup is not encrypted back, it goes to the server`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        rig.calls.answer()
        runCurrent()
        rig.deliver(hangup("c1"))
        assertEquals(listOf(WebRTCSignal.SignalCase.ANSWER), rig.sentCases())
        assertEquals(listOf(WebRTCSignal.SignalCase.RINGING, WebRTCSignal.SignalCase.HANGUP), rig.signaling.streamSignals())
        assertEquals(CallEndReason.Hangup(HangupReason.HANGUP_REASON_NORMAL), (rig.state as CallState.Ended).reason)
    }

    @Test
    fun `declining tells the peer and the server`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        rig.calls.end()
        runCurrent()
        val sent = rig.signals.sent.single().second
        assertEquals(HangupReason.HANGUP_REASON_DECLINED, sent.hangup.reason)
        assertEquals(listOf(WebRTCSignal.SignalCase.HANGUP), rig.signaling.streamSignals())
        assertTrue(rig.media.isEmpty())
    }

    @Test
    fun `an outgoing call registers, opens the stream and sends one offer`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        val id = rig.outgoingCallId()
        assertEquals(listOf(id), rig.signaling.initiated)
        assertEquals(1, rig.signaling.streams)
        assertEquals(CallMedia.Role.CALLER, rig.media.single().role)
        assertEquals(listOf(WebRTCSignal.SignalCase.OFFER), rig.sentCases())
        assertEquals("local-offer", rig.signals.sent.single().second.offer.sdp)

        rig.deliver(answerSignal(id))
        assertTrue(rig.state is CallState.Active)
        assertEquals("setRemoteAnswer:remote-answer", rig.media.single().log.last())
    }

    @Test
    fun `calling a non-contact sends nothing`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall("eeeeeeee-0000-0000-0000-000000000000")
        runCurrent()
        assertEquals(CallError.NOT_A_CONTACT, rig.calls.lastError.value)
        assertTrue(rig.signaling.initiated.isEmpty())
        assertEquals(CallState.Idle, rig.state)
    }

    @Test
    fun `glare - the smaller id yields to the peer's call`() = runTest {
        val rig = Rig(this, myId = me) // me < peer
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        rig.deliver(offer("theirs"))
        assertEquals("theirs", (rig.state as CallState.Incoming).session.id)
    }

    @Test
    fun `glare - the larger id keeps its call`() = runTest {
        val rig = Rig(this, myId = "cccccccc-cccc-cccc-cccc-cccccccccccc") // > peer
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        val ours = rig.outgoingCallId()
        rig.deliver(offer("theirs"))
        assertEquals(ours, (rig.state as CallState.Dialing).session.id)
    }

    @Test
    fun `a second caller is told busy and the call in progress stays`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        rig.calls.answer()
        runCurrent()
        rig.deliver(offer("c2"), from = third)
        assertEquals("c1", (rig.state as CallState.Active).session.id)
        val refusal = rig.signals.sent.single { it.first == third }.second
        assertEquals("c2", refusal.callId)
        assertEquals(HangupReason.HANGUP_REASON_BUSY, refusal.hangup.reason)
        // And c2's later offers are an ended call's, not a new ring.
        rig.deliver(offer("c2"), from = third)
        assertEquals(1, rig.signals.sent.count { it.first == third })
    }

    @Test
    fun `an offer on the signalling stream is refused`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        val id = rig.outgoingCallId()
        rig.signaling.responses!!.send(SignalResponse.newBuilder().setSignal(answerSignal(id)).build())
        runCurrent()
        assertTrue("an answer from the server is never applied", rig.state is CallState.Dialing)
        assertTrue(rig.media.single().log.none { it.startsWith("setRemoteAnswer") })
    }

    @Test
    fun `before media, the stream closing a fourth time ends the call`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        repeat(timings.maxStreamRetries.toInt()) {
            rig.signaling.close()
            runCurrent()
            assertTrue(rig.state is CallState.Dialing)
        }
        rig.signaling.close()
        runCurrent()
        assertEquals(CallEndReason.Local("Signal stream closed"), (rig.state as CallState.Ended).reason)
        assertEquals(1 + timings.maxStreamRetries.toInt(), rig.signaling.streams)
    }

    @Test
    fun `after media, the call outlives its stream`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        rig.deliver(answerSignal(rig.outgoingCallId()))
        rig.media.single().listener.onConnected()
        runCurrent()
        repeat(timings.maxPostMediaReconnects.toInt() + 2) {
            rig.signaling.close()
            runCurrent()
        }
        assertTrue(rig.state is CallState.Active)
        assertEquals(1 + timings.maxPostMediaReconnects.toInt(), rig.signaling.streams)
    }

    @Test
    fun `an unanswered call ends after the ring timeout and says so`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        advanceTimeBy(timings.unansweredMs - 1)
        assertTrue(rig.state is CallState.Incoming)
        advanceTimeBy(2)
        assertEquals(CallEndReason.Hangup(HangupReason.HANGUP_REASON_TIMEOUT), (rig.state as CallState.Ended).reason)
        assertEquals(HangupReason.HANGUP_REASON_TIMEOUT, rig.signals.sent.single().second.hangup.reason)
    }

    @Test
    fun `local candidates are coalesced, sealed and sent as one signal`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        val listener = rig.media.single().listener
        listOf("a", "b", "c").forEach { listener.onLocalCandidate(CallIce(it, "0", 0)) }
        advanceTimeBy(CallTiming.ICE_FLUSH_MS + 1)
        val ice = rig.signals.sent.last().second
        assertEquals(WebRTCSignal.SignalCase.ICE_CANDIDATES, ice.signalCase)
        assertEquals(listOf("sealed:a", "sealed:b", "sealed:c"), ice.iceCandidates.candidatesList.map { it.candidate.toStringUtf8() })
    }

    @Test
    fun `the caller restarts ICE two seconds after a disconnect, the callee waits`() = runTest {
        val caller = Rig(this)
        caller.calls.startOutgoingCall(peer)
        runCurrent()
        caller.deliver(answerSignal(caller.outgoingCallId()))
        val media = caller.media.single()
        media.listener.onConnected()
        media.listener.onQuality(CallQuality.RECONNECTING)
        advanceTimeBy(timings.iceRestartGraceMs + 1)
        assertTrue("restartIce" in media.log)
        assertEquals("restart-offer", caller.signals.sent.last().second.offer.sdp)

        val callee = Rig(this)
        callee.deliver(offer("c1"))
        callee.calls.answer()
        runCurrent()
        val calleeMedia = callee.media.single()
        calleeMedia.listener.onConnected()
        calleeMedia.listener.onQuality(CallQuality.RECONNECTING)
        advanceTimeBy(timings.iceRestartGraceMs + 1)
        assertTrue("restartIce" !in calleeMedia.log)
    }

    /**
     * Media dropping is often the peer hanging up, and the HANGUP comes down a stream that may
     * have died unnoticed (2026-10-03: 51 s late, the call hung until ICE gave up). Mutation: do
     * not check the stream on a disconnect — reddens.
     */
    @Test
    fun `media dropping makes the signal path prove it is alive`() = runTest {
        val callee = Rig(this)
        callee.deliver(offer("c1"))
        callee.calls.answer()
        runCurrent()
        val media = callee.media.single()
        media.listener.onConnected()
        assertEquals(0, callee.signals.inboundChecks)
        media.listener.onQuality(CallQuality.RECONNECTING)
        runCurrent()
        assertEquals(1, callee.signals.inboundChecks)
    }

    @Test
    fun `a renegotiation answers without re-stamping the call`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        rig.calls.answer()
        runCurrent()
        rig.deliver(offer("c1", sdp = "restart-offer"))
        assertEquals(listOf(WebRTCSignal.SignalCase.ANSWER, WebRTCSignal.SignalCase.ANSWER), rig.sentCases())
        assertTrue(rig.state is CallState.Active)
        assertNull(rig.calls.lastError.value)
    }

    // ── Video (TODO 121; canon iOS CallManager camera, CallVideoTests) ───────

    private fun videoOffer(callId: String, type: CallType = CallType.CALL_TYPE_VIDEO) =
        WebRTCSignal.newBuilder().setCallId(callId)
            .setOffer(CallOffer.newBuilder().setSdp("v=0 m=audio m=video").setCallType(type)).build()

    private fun mediaUpdate(callId: String, on: Boolean, type: MediaType = MediaType.MEDIA_TYPE_VIDEO) =
        WebRTCSignal.newBuilder().setCallId(callId)
            .setMediaUpdate(CallVideoSignal.mediaUpdate(on, 1).toBuilder().setMediaType(type)).build()

    private fun Rig.mediaUpdatesSent() = signals.sent.map { it.second }.filter { it.hasMediaUpdate() }.map { it.mediaUpdate.enabled }

    private fun Rig.connect() {
        media.last().listener.onConnected()
        test.runCurrent()
    }

    /** Mutation: offer CALL_TYPE_AUDIO always — the callee answers a video call without its camera. */
    @Test
    fun `a video call offers video and turns the camera on as soon as there is a sender`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer, video = true)
        runCurrent()
        val offer = rig.signals.sent.single { it.second.hasOffer() }.second.offer
        assertEquals(CallType.CALL_TYPE_VIDEO, offer.callType)
        assertEquals(true to CameraFacing.FRONT, rig.media.single().camera.last())
        assertTrue(rig.calls.video.value.localCameraOn)
    }

    @Test
    fun `an audio call offers audio, with the camera off`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        assertEquals(CallType.CALL_TYPE_AUDIO, rig.signals.sent.single { it.second.hasOffer() }.second.offer.callType)
        assertTrue(rig.media.single().camera.none { it.first })
        assertTrue("the caller can still turn it on", rig.calls.video.value.canSend)
    }

    /**
     * A video call is answered with the camera, once the offer has given the callee its sender.
     * Mutation: drop `applyCamera()` after setRemoteOffer — the callee's camera stays off.
     */
    @Test
    fun `a video call is answered with the camera on`() = runTest {
        val rig = Rig(this)
        rig.deliver(videoOffer("c1"))
        assertTrue((rig.state as CallState.Incoming).session.isVideo)
        rig.calls.answer()
        runCurrent()
        assertEquals(true to CameraFacing.FRONT, rig.media.single().camera.last())
        assertTrue(rig.calls.video.value.announcedCameraOn)
    }

    @Test
    fun `an audio call is answered with the camera off`() = runTest {
        val rig = Rig(this)
        rig.deliver(videoOffer("c1", CallType.CALL_TYPE_AUDIO))
        rig.calls.answer()
        runCurrent()
        assertTrue(rig.media.single().camera.none { it.first })
        assertTrue("a sender all the same: the camera can come on later", rig.calls.video.value.canSend)
    }

    /**
     * Nothing about the camera is sent before media connects; on connecting the peer hears it.
     * Mutation: drop the announcement in onConnected — the peer shows our avatar over our face.
     */
    @Test
    fun `the camera is announced when media connects, not before`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer, video = true)
        runCurrent()
        assertEquals(emptyList<Boolean>(), rig.mediaUpdatesSent())
        rig.connect()
        assertEquals(listOf(true), rig.mediaUpdatesSent())
    }

    /** iOS build 716: the callee turned the camera on and was never announced. */
    @Test
    fun `turning the camera on and off mid-call tells the peer, a flip does not`() = runTest {
        val rig = Rig(this)
        rig.deliver(videoOffer("c1", CallType.CALL_TYPE_AUDIO))
        rig.calls.answer()
        runCurrent()
        rig.connect()
        rig.calls.setCameraOn(true)
        runCurrent()
        rig.calls.switchCamera()
        runCurrent()
        assertEquals(true to CameraFacing.BACK, rig.media.single().camera.last())
        rig.calls.setCameraOn(false)
        runCurrent()
        assertEquals(listOf(true, false), rig.mediaUpdatesSent())
        assertEquals(false to CameraFacing.BACK, rig.media.single().camera.last())
    }

    /** Mutation: drop the MEDIA_TYPE_VIDEO check — a microphone mute would hide the peer's face. */
    @Test
    fun `the peer's camera follows its MediaUpdate, and only the camera's`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        val id = rig.outgoingCallId()
        rig.deliver(mediaUpdate(id, true))
        assertTrue(rig.calls.video.value.remoteCameraOn)
        rig.deliver(mediaUpdate(id, false, MediaType.MEDIA_TYPE_AUDIO))
        assertTrue(rig.calls.video.value.remoteCameraOn)
        rig.deliver(mediaUpdate(id, false))
        assertFalse(rig.calls.video.value.remoteCameraOn)
        rig.deliver(mediaUpdate("another-call", true))
        assertFalse(rig.calls.video.value.remoteCameraOn)
    }

    @Test
    fun `in the background the camera stops and the peer is told, and back again`() = runTest {
        val rig = Rig(this)
        rig.calls.startOutgoingCall(peer, video = true)
        runCurrent()
        rig.connect()
        rig.calls.setInBackground(true)
        runCurrent()
        assertEquals(false to CameraFacing.FRONT, rig.media.single().camera.last())
        rig.calls.setInBackground(false)
        runCurrent()
        assertEquals(true to CameraFacing.FRONT, rig.media.single().camera.last())
        assertEquals(listOf(true, false, true), rig.mediaUpdatesSent())
    }

    @Test
    fun `without camera access the camera stays off and the screen is told`() = runTest {
        val rig = Rig(this, cameraAllowed = false)
        rig.deliver(videoOffer("c1"))
        rig.calls.answer()
        runCurrent()
        assertTrue("the call is answered all the same", rig.state is CallState.Active)
        assertFalse(rig.calls.video.value.localCameraOn)
        assertEquals(CallError.CAMERA_DENIED, rig.calls.lastError.value)
    }

    @Test
    fun `the next call starts with no camera on either side`() = runTest {
        val rig = Rig(this)
        rig.deliver(videoOffer("c1"))
        rig.calls.answer()
        runCurrent()
        rig.deliver(mediaUpdate("c1", true))
        rig.deliver(hangup("c1"))
        assertEquals(CallVideoState(), rig.calls.video.value)
    }

    // ── A call rings every device (vault decisions/a-call-rings-every-device.md) ──

    private fun hangup(callId: String, reason: HangupReason) =
        WebRTCSignal.newBuilder().setCallId(callId).setHangup(CallHangup.newBuilder().setReason(reason)).build()

    private fun Rig.callTwoDevices(): String {
        signals.devices[peer] = listOf("phone", "mac")
        calls.startOutgoingCall(peer)
        test.runCurrent()
        return outgoingCallId()
    }

    @Test
    fun `the offer rings every device, and the first answer takes the call from the rest`() = runTest {
        val rig = Rig(this)
        val id = rig.callTwoDevices()
        assertEquals(listOf(WebRTCSignal.SignalCase.OFFER), rig.casesTo("phone"))
        assertEquals(listOf(WebRTCSignal.SignalCase.OFFER), rig.casesTo("mac"))

        rig.deliver(answerSignal(id), device = "mac")

        assertTrue(rig.state is CallState.Active)
        val released = rig.signals.sentTo.last { it.first == "phone" }.second
        assertEquals(HangupReason.HANGUP_REASON_ACCEPTED_ELSEWHERE, released.hangup.reason)
        assertTrue("the release is E2EE, not on the stream", WebRTCSignal.SignalCase.HANGUP !in rig.signaling.streamSignals())
        // From here only the device that answered hears the call.
        rig.media.single().listener.onLocalCandidate(CallIce("a", "0", 0))
        advanceTimeBy(CallTiming.ICE_FLUSH_MS + 1)
        assertEquals(listOf("mac" to "a"), rig.signals.sealedFor)
        assertEquals(WebRTCSignal.SignalCase.ICE_CANDIDATE, rig.casesTo("mac").last())
        assertEquals(listOf(WebRTCSignal.SignalCase.OFFER, WebRTCSignal.SignalCase.HANGUP), rig.casesTo("phone"))
    }

    /**
     * 2026-11-16, this build 724: one of three devices of the callee was gone from the server
     * (NOT_FOUND), the offer reached the other two, and the call failed "offer not sent" while
     * both rang. An offer one device took is sent.
     *
     * Mutation: `.all { it }` for `.any { it }` — the call ends in setup; this fails.
     */
    @Test
    fun `an offer one device the server forgot refused still rings the others`() = runTest {
        val rig = Rig(this)
        rig.signals.devices[peer] = listOf("phone", "gone", "mac")
        rig.signals.unknown += "gone"
        rig.calls.startOutgoingCall(peer)
        runCurrent()
        assertTrue("the call goes on: ${rig.state}", rig.state is CallState.Dialing)
        assertEquals(listOf(WebRTCSignal.SignalCase.OFFER), rig.casesTo("phone"))
        assertEquals(listOf(WebRTCSignal.SignalCase.OFFER), rig.casesTo("mac"))
    }

    /**
     * A failure of ours tells the peer (construct-core 0.76.0). 2026-11-16: an iPhone's ICE failed
     * and it ended alone; this side sat in "connecting" until a person hung up.
     *
     * Mutation: drop the `Local` branch in `endActive` — nothing goes out; this fails.
     */
    @Test
    fun `our call that fails tells every device that rang, and the server`() = runTest {
        val rig = Rig(this)
        rig.callTwoDevices()
        rig.media.single().listener.onFailed()
        runCurrent()
        assertEquals(HangupReason.HANGUP_REASON_CONNECTION_FAILED, rig.signals.sentTo.last { it.first == "phone" }.second.hangup.reason)
        assertEquals(HangupReason.HANGUP_REASON_CONNECTION_FAILED, rig.signals.sentTo.last { it.first == "mac" }.second.hangup.reason)
        assertTrue("and the server frees the call", WebRTCSignal.SignalCase.HANGUP in rig.signaling.streamSignals())
        assertTrue(rig.state is CallState.Ended)
    }

    /**
     * Their call still ringing here ends quietly when it fails: the caller may be ringing our
     * other devices, and a hangup from this one would end it there too.
     *
     * Mutation: send the hangup whatever the machine says; this fails.
     */
    @Test
    fun `their call that fails while it rings tells nobody`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c2"))
        assertTrue(rig.state is CallState.Incoming)
        // An unusable offer for the ringing call: it fails here.
        rig.deliver(offer("c2", sdp = ""))
        assertTrue(rig.state is CallState.Ended)
        assertTrue("nothing to the caller: ${rig.sentCases()}", WebRTCSignal.SignalCase.HANGUP !in rig.sentCases())
    }

    @Test
    fun `before an answer each candidate is sealed for every device that rang`() = runTest {
        val rig = Rig(this)
        rig.callTwoDevices()
        rig.media.single().listener.onLocalCandidate(CallIce("a", "0", 0))
        advanceTimeBy(CallTiming.ICE_FLUSH_MS + 1)
        assertEquals(listOf("phone" to "a", "mac" to "a"), rig.signals.sealedFor)
    }

    @Test
    fun `a late answer from another device is released and changes nothing`() = runTest {
        val rig = Rig(this)
        val id = rig.callTwoDevices()
        rig.deliver(answerSignal(id), device = "mac")
        rig.deliver(answerSignal(id), device = "phone")

        assertEquals(1, rig.media.single().log.count { it.startsWith("setRemoteAnswer") })
        assertEquals(HangupReason.HANGUP_REASON_ACCEPTED_ELSEWHERE, rig.signals.sentTo.last().second.hangup.reason)
        assertEquals("phone", rig.signals.sentTo.last().first)
        // Its hangup after that is not the call's.
        rig.deliver(hangup(id), device = "phone")
        assertTrue(rig.state is CallState.Active)
    }

    @Test
    fun `a decline on one device ends the call and releases the other`() = runTest {
        val rig = Rig(this)
        val id = rig.callTwoDevices()
        rig.deliver(hangup(id, HangupReason.HANGUP_REASON_DECLINED), device = "phone")

        assertTrue(rig.state is CallState.Ended)
        assertEquals(HangupReason.HANGUP_REASON_ACCEPTED_ELSEWHERE, rig.signals.sentTo.last { it.first == "mac" }.second.hangup.reason)
    }

    @Test
    fun `busy on one device keeps the others ringing until all are busy`() = runTest {
        val rig = Rig(this)
        val id = rig.callTwoDevices()
        rig.deliver(hangup(id, HangupReason.HANGUP_REASON_BUSY), device = "phone")
        assertTrue(rig.state is CallState.Dialing)

        // Hanging up now reaches only the device still ringing.
        rig.calls.end()
        runCurrent()
        assertEquals(listOf(WebRTCSignal.SignalCase.OFFER), rig.casesTo("phone"))
        assertEquals(WebRTCSignal.SignalCase.HANGUP, rig.casesTo("mac").last())
    }

    @Test
    fun `the callee answers the device that sent the offer, not the pinned one`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"), device = "their-mac")
        rig.calls.answer()
        runCurrent()
        assertEquals(listOf(WebRTCSignal.SignalCase.ANSWER), rig.casesTo("their-mac"))
        assertTrue(rig.casesTo("dev-$peer").isEmpty())
    }

    @Test
    fun `taken on another of our devices - ringing stops, no record, nothing said back`() = runTest {
        val rig = Rig(this)
        rig.deliver(offer("c1"))
        rig.deliver(hangup("c1", HangupReason.HANGUP_REASON_ACCEPTED_ELSEWHERE))

        assertTrue(rig.state is CallState.Ended)
        assertTrue("the device that answered records it", rig.history.isEmpty())
        assertTrue(rig.signals.sent.isEmpty())
        assertTrue("a callee hangup on the stream would end the sibling's call", rig.signaling.requests.isEmpty())
    }
}
