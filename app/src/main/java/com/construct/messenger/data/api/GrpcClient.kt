package com.construct.messenger.data.api

import com.construct.messenger.data.auth.AuthInterceptor
import com.construct.messenger.transport.DirectPathGuard
import com.construct.messenger.transport.LinkUsage
import com.construct.messenger.transport.RouteObservingInterceptor
import com.construct.messenger.transport.TransportEvents
import com.construct.messenger.transport.TransportRoute
import com.construct.messenger.transport.UnaryDeadline
import com.construct.messenger.veil.VeilModeStore
import io.grpc.ClientInterceptor
import io.grpc.ConnectivityState
import io.grpc.ManagedChannel
import io.grpc.okhttp.OkHttpChannelBuilder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import shared.proto.sentinel.v1.SentinelServiceGrpcKt.SentinelServiceCoroutineStub
import shared.proto.services.v1.AuthServiceGrpcKt.AuthServiceCoroutineStub
import shared.proto.services.v1.DeviceLinkServiceGrpcKt.DeviceLinkServiceCoroutineStub
import shared.proto.services.v1.DeviceServiceGrpcKt.DeviceServiceCoroutineStub
import shared.proto.services.v1.InviteServiceGrpcKt.InviteServiceCoroutineStub
import shared.proto.services.v1.KeyServiceGrpcKt.KeyServiceCoroutineStub
import shared.proto.services.v1.MediaServiceGrpcKt.MediaServiceCoroutineStub
import shared.proto.services.v1.MessagingServiceGrpcKt.MessagingServiceCoroutineStub
import shared.proto.services.v1.NotificationServiceGrpcKt.NotificationServiceCoroutineStub
import shared.proto.services.v1.ServerTrustServiceGrpcKt.ServerTrustServiceCoroutineStub
import shared.proto.services.v1.StickerServiceGrpcKt.StickerServiceCoroutineStub
import shared.proto.services.v1.UserServiceGrpcKt.UserServiceCoroutineStub
import shared.proto.services.v1.VeilServiceGrpcKt.VeilServiceCoroutineStub
import shared.proto.signaling.v1.SignalingServiceGrpcKt.SignalingServiceCoroutineStub
import uniffi.construct_core.RouteLane

/**
 * Owns the [ManagedChannel] instances to the Konstrukt backend and exposes a grpc-kotlin
 * coroutine stub per service.
 *
 * ## Channel split
 *
 * | Channel | Auth | Used for |
 * |---------|------|---------|
 * | [authChannel] | [AuthInterceptor] | All authenticated RPCs (auth, key, user, messaging stream, …) |
 * | [sealedChannel] | **none** | `SendSealedMessage` (Stealth v2 — sender anonymity) |
 * | media up | [AuthInterceptor] | `GenerateUploadToken`, `UploadMedia` |
 * | media down | **none** | `DownloadMedia` |
 *
 * The sealed channel is intentionally **separate** at the HTTP/2 connection level to prevent
 * the server from correlating sealed sends with the authenticated identity via connection
 * metadata (per Stealth v2 Phase 2 decision doc).
 *
 * Media has connections of its own (vault `decisions/media-on-its-own-connection.md`): a message
 * does not wait behind a photo's bytes, and a photo is not cut when the message stream goes silent
 * and [reconnect] replaces the other two. They close after a minute with nothing to carry.
 *
 * Stub class names come from the generated `*OuterClassGrpcKt.kt` / `*GrpcKt.kt` files
 * under `app/build/generated/source/proto/debug/grpckt/` (see `app/src/main/proto/`).
 */
@Singleton
class GrpcClient @Inject constructor(
    private val authInterceptor: AuthInterceptor,
    private val suspension: SuspensionInterceptor,
    private val transportEvents: TransportEvents,
    private val veilModes: VeilModeStore,
) {

    /** The two channels and where they point. Swapped whole by [routeThrough], never field by field. */
    private class Channels(
        val auth: ManagedChannel,
        val sealed: ManagedChannel,
        val media: MediaChannels,
        val veilPort: Int?,
        val generation: Long,
        /** Set before we shut these down: a call cut by that is no evidence about the path. */
        val stopping: AtomicBoolean,
    )

    /** Uploads carry the token, downloads none — as [Channels.auth] and [Channels.sealed]. */
    private class MediaChannels(
        val up: ManagedChannel,
        val down: ManagedChannel,
        val stopping: AtomicBoolean,
        val upUsage: LinkUsage,
        val downUsage: LinkUsage,
    )

    private var built = 0L

    @Volatile
    private var channels: Channels = build(veilPort = null)

    /** The local VEIL port traffic goes through, or null for the direct path. */
    val veilPort: Int? get() = channels.veilPort

    /**
     * Bumped whenever the channels are replaced. A call that fails after the number moved was cut
     * by the switch, not by the network, and is no evidence about the path.
     */
    val generation: Long get() = channels.generation

    private val _generations = MutableStateFlow(channels.generation)

    /** [generation] as it moves: a caller waiting on a path that was not there wakes when one is. */
    val generations: StateFlow<Long> = _generations.asStateFlow()

    /** Where calls go right now, as the route machine names it. */
    val target: TransportRoute.Target get() = channels.veilPort?.let { TransportRoute.Target.Veil(it, "") } ?: TransportRoute.Target.Direct

    /**
     * Point both channels at the local VEIL proxy ([port]) or back at the server (null).
     * Calls in flight on the old channels are cancelled — the stream reconnects on the new ones —
     * except a photo under way, which finishes on the path it started on ([retire]).
     * **Canon:** iOS `GRPCChannelManager.makeClient`: plaintext to 127.0.0.1, with the server's
     * host as `:authority`, because the backend routes on it.
     */
    fun routeThrough(port: Int?) {
        val old = synchronized(this) {
            if (channels.veilPort == port) return
            channels.also { channels = build(port); _generations.value = channels.generation }
        }
        old.stopping.set(true)
        old.auth.shutdownNow()
        old.sealed.shutdownNow()
        retire(old)
    }

    /**
     * Fresh channels on the same route: the router's "invalidate the gRPC client". The media
     * channels stay: what went silent is the message stream's connection, not theirs, and theirs
     * notices a dead path itself ([KEEPALIVE_S]). Under VEIL On they go too — nothing stays direct.
     */
    fun reconnect() {
        val old = synchronized(this) {
            channels.also {
                channels = build(it.veilPort, keep = it.media.takeUnless { _ -> forbidden(it) })
                _generations.value = channels.generation
            }
        }
        old.stopping.set(true)
        old.auth.shutdownNow()
        old.sealed.shutdownNow()
        if (forbidden(old)) retire(old)
    }

    /** [c] goes direct, and VEIL On allows no direct path. */
    private fun forbidden(c: Channels): Boolean = c.veilPort == null && !veilModes.state.value.allowsDirectPath

    /** No new media on [old]; what is under way finishes, unless VEIL On forbids its path. */
    private fun retire(old: Channels) {
        old.media.stopping.set(true)
        for (channel in listOf(old.media.up, old.media.down)) {
            if (forbidden(old)) channel.shutdownNow() else channel.shutdown()
        }
    }

    private fun build(veilPort: Int?, keep: MediaChannels? = null): Channels {
        val stopping = AtomicBoolean(false)
        val upUsage = LinkUsage()
        val downUsage = LinkUsage()
        val authUsage = LinkUsage()
        val sealedUsage = LinkUsage()
        fun base(): OkHttpChannelBuilder =
            if (veilPort == null) {
                OkHttpChannelBuilder.forAddress(HOST, PORT)
            } else {
                // The relay re-wraps this in TLS to the server; the hop to it is veil-TLS.
                OkHttpChannelBuilder.forAddress(LOOPBACK, veilPort).usePlaintext().overrideAuthority(HOST)
            }
        val via = veilPort?.let { TransportRoute.Target.Veil(it, "") } ?: TransportRoute.Target.Direct
        // Every unary outcome is evidence for Auto mode (TransportRouter), per channel: the sealed
        // one is its own connection and can be dead while the authenticated one carries on.
        fun observer(lane: RouteLane, usage: LinkUsage) =
            RouteObservingInterceptor(via, transportEvents, lane, { stopping.get() }, usage)
        // The last interceptor runs first: with VEIL On a direct channel refuses before anything
        // else is asked. Through the tunnel there is nothing to guard.
        val guard = listOfNotNull<ClientInterceptor>(
            DirectPathGuard { veilModes.state.value.allowsDirectPath }.takeIf { veilPort == null },
        )
        // A dead path is noticed in KEEPALIVE_S + KEEPALIVE_TIMEOUT_S and only while something is
        // being carried: with no call there is no ping, so it costs the battery nothing. Any frame
        // counts as the answer, so a slow upload is not taken for a dead one (`KeepAliveManager`).
        fun media(): OkHttpChannelBuilder = base()
            .keepAliveTime(KEEPALIVE_S, TimeUnit.SECONDS)
            .keepAliveTimeout(KEEPALIVE_TIMEOUT_S, TimeUnit.SECONDS)
            .idleTimeout(IDLE_S, TimeUnit.SECONDS)
        return Channels(
            media = keep ?: MediaChannels(
                up = media()
                    .intercept(listOf(UnaryDeadline(), authInterceptor, suspension, observer(RouteLane.AUTH, upUsage)) + guard)
                    .build(),
                // grpc-okhttp's window is 65 535 bytes and never grows: at 100 ms to the server
                // that is 370 KB/s on any network (`MediaChannelTest`).
                down = media().flowControlWindow(DOWNLOAD_WINDOW)
                    .intercept(listOf(UnaryDeadline(), observer(RouteLane.SEALED, downUsage)) + guard).build(),
                stopping = stopping,
                upUsage = upUsage,
                downUsage = downUsage,
            ),
            // The server sends a heartbeat down the message stream every 30 s, so on a live connection
            // this never pings: each ping would wake the radio (testers, battery, 2026-10-03).
            auth = base()
                .keepAliveTime(STREAM_KEEPALIVE_S, TimeUnit.SECONDS)
                .keepAliveTimeout(ANSWER_S, TimeUnit.SECONDS)
                .intercept(listOf(UnaryDeadline(), authInterceptor, suspension, observer(RouteLane.AUTH, authUsage)) + guard).build(),
            // No AuthInterceptor — sealed sender RPCs must not carry sender identity
            // on the transport layer. The `SendSealedMessage` method is also in the
            // interceptor's unauthenticated whitelist as defence-in-depth.
            // A network that freezes a connection sends no reset: without the ping a message waited out
            // its 30 s deadline, was sent again on the same connection and waited 30 s more (vault
            // todo 434, `FrozenConnectionTest`). Closed, the retry goes out on a new one. It pings only
            // with a send unanswered.
            sealed = base()
                .keepAliveTime(SEND_KEEPALIVE_S, TimeUnit.SECONDS)
                .keepAliveTimeout(ANSWER_S, TimeUnit.SECONDS)
                .intercept(listOf(UnaryDeadline(), observer(RouteLane.SEALED, sealedUsage)) + guard).build(),
            veilPort = veilPort,
            generation = ++built,
            stopping = stopping,
        ).also { built ->
            // An age that starts at READY is what separates "a dead socket opened long ago" from
            // "a fresh dial that carried nothing" in a failure line.
            watch(built.auth, authUsage)
            watch(built.sealed, sealedUsage)
            if (keep == null) {
                watch(built.media.up, upUsage)
                watch(built.media.down, downUsage)
            }
        }
    }

    /** Follow a channel's connection state into [usage]; re-arms itself after every move. */
    private fun watch(channel: ManagedChannel, usage: LinkUsage) {
        val from = channel.getState(false)
        if (from == ConnectivityState.READY) usage.ready()
        channel.notifyWhenStateChanged(from) {
            val now = channel.getState(false)
            when (now) {
                ConnectivityState.READY -> usage.ready()
                ConnectivityState.TRANSIENT_FAILURE, ConnectivityState.IDLE, ConnectivityState.SHUTDOWN -> usage.idle()
                ConnectivityState.CONNECTING -> Unit
            }
            watch(channel, usage)
        }
    }

    // ── Authenticated stubs (auth channel) ─────────────────────────────────
    // Getters, not lazies: a stub is bound to a channel, and the channel changes with the route.
    // Building one is a wrapper allocation.

    val auth: AuthServiceCoroutineStub get() = AuthServiceCoroutineStub(channels.auth)
    val key: KeyServiceCoroutineStub get() = KeyServiceCoroutineStub(channels.auth)
    val device: DeviceServiceCoroutineStub get() = DeviceServiceCoroutineStub(channels.auth)
    /** The new device's side of a link; its calls carry no token — see `AuthInterceptor`. */
    val deviceLink: DeviceLinkServiceCoroutineStub get() = DeviceLinkServiceCoroutineStub(channels.auth)
    val messaging: MessagingServiceCoroutineStub get() = MessagingServiceCoroutineStub(channels.auth)
    val user: UserServiceCoroutineStub get() = UserServiceCoroutineStub(channels.auth)
    val invite: InviteServiceCoroutineStub get() = InviteServiceCoroutineStub(channels.auth)
    val notification: NotificationServiceCoroutineStub get() = NotificationServiceCoroutineStub(channels.auth)
    val sentinel: SentinelServiceCoroutineStub get() = SentinelServiceCoroutineStub(channels.auth)
    val veil: VeilServiceCoroutineStub get() = VeilServiceCoroutineStub(channels.auth)

    // ── Sealed / unauthenticated stub (sealed channel) ─────────────────────

    /**
     * [KeyServiceCoroutineStub] on the channel with no token — for `GetPreKeyBundle(s)` only
     * (`BF-1`). With a token the fetch right before a first sealed send names the pair the send
     * hides, and which account took which prekey. Bundles are public keys; key-service limits an
     * unnamed caller by IP. **Canon:** iOS `KeyServiceClient` (`performSealedRPC`).
     */
    val sealedKey: KeyServiceCoroutineStub get() = KeyServiceCoroutineStub(channels.sealed)

    /** Sealed-sender [MessagingServiceCoroutineStub] — **no** [AuthInterceptor].
     * Use for `SendSealedMessage` only (Stealth v2). */
    val sealedMessaging: MessagingServiceCoroutineStub get() = MessagingServiceCoroutineStub(channels.sealed)

    /**
     * [MediaServiceCoroutineStub] on the channel with no token — for `DownloadMedia` only, which
     * the server serves to anyone holding a media id. A token there would tell the server who
     * fetched each blob, and so who received whose upload; iOS sends one (TODO in the vault).
     */
    val publicMedia: MediaServiceCoroutineStub get() = MediaServiceCoroutineStub(channels.media.down)

    /**
     * The state of the download connection: `READY`, `IDLE`, `CONNECTING`, `TRANSIENT_FAILURE`,
     * `SHUTDOWN`. For a failure line — the tester log of 2026-12-10 could not say whether the
     * connection ever came up. `requestConnection = false`: reading must not start a dial.
     */
    fun mediaDownState(): ConnectivityState = channels.media.down.getState(false)

    /** The state of the upload connection, for the same reason. */
    fun mediaUpState(): ConnectivityState = channels.media.up.getState(false)

    /** The download connection, with how long it has been up and how many calls it has carried. */
    fun mediaDownLink(): String = channels.media.downUsage.describe(channels.media.down.getState(false).name)

    /** The upload connection, the same way. */
    fun mediaUpLink(): String = channels.media.upUsage.describe(channels.media.up.getState(false).name)

    /**
     * [StickerServiceCoroutineStub] on the channel with no token. Packs are public and the same for
     * everyone; a token would attach an account to every fetch for nothing
     * (`decisions/sticker-packs-content-addressed.md`). **Canon:** iOS `StickerPackFetcher`.
     */
    val stickers: StickerServiceCoroutineStub get() = StickerServiceCoroutineStub(channels.sealed)

    /**
     * [ServerTrustServiceCoroutineStub] on the channel with no token: public keys, the same for
     * everyone, and a token would say which account asks for them.
     */
    val serverTrust: ServerTrustServiceCoroutineStub get() = ServerTrustServiceCoroutineStub(channels.sealed)

    /** Call signalling: `InitiateCall`, TURN credentials and the `Signal` stream (`calls/SignalingClient`). */
    val signaling: SignalingServiceCoroutineStub get() = SignalingServiceCoroutineStub(channels.auth)

    /** Authenticated media: minting an upload token and the upload itself. */
    val media: MediaServiceCoroutineStub get() = MediaServiceCoroutineStub(channels.media.up)

    fun shutdown() {
        channels.stopping.set(true)
        channels.media.stopping.set(true)
        channels.auth.shutdown()
        channels.sealed.shutdown()
        channels.media.up.shutdown()
        channels.media.down.shutdown()
    }

    companion object {
        // Production gRPC backend (direct TLS — OkHttpChannelBuilder defaults to TLS).
        // Through VEIL both channels go to LOOPBACK instead ([routeThrough]).
        const val HOST = "ams.konstruct.cc"
        const val PORT = 443
        private const val LOOPBACK = "127.0.0.1"

        /** iOS `NetworkTiming.GRPC.keepaliveTimeDirectSeconds`; the timeout is gRPC's own default. */
        private const val KEEPALIVE_S = 15L
        private const val KEEPALIVE_TIMEOUT_S = 20L
        private const val IDLE_S = 60L

        /** grpc-java's least. A send on a connection quiet for longer pings at once. */
        private const val SEND_KEEPALIVE_S = 10L

        /** Longer than the server's 30 s between heartbeats (`stream_heartbeat_interval_secs`). */
        private const val STREAM_KEEPALIVE_S = 35L

        /** How long a ping may go unanswered; any frame is an answer. */
        internal const val ANSWER_S = 8L

        /** One server message (4 MiB) in flight. iOS has 8 MiB, grpc-swift's default. */
        private const val DOWNLOAD_WINDOW = 4 * 1024 * 1024
    }
}
