package com.construct.messenger.service

import com.construct.messenger.util.ServerMessageOrder
import com.construct.messenger.transport.TransportRouter
import com.construct.messenger.data.auth.AuthSessionManager
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.crypto.KyberPrekeyService
import com.construct.messenger.data.api.MessageStreamService
import com.construct.messenger.data.api.MessagingService
import com.construct.messenger.data.api.StreamCursorTracker
import com.construct.messenger.data.local.AckStore
import com.construct.messenger.data.local.LocalStores
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.SessionStateStore
import com.construct.messenger.data.model.IdentityIds
import com.construct.messenger.domain.usecase.RotateSignedPreKeyUseCase
import com.construct.messenger.domain.usecase.UploadPreKeysUseCase
import com.construct.messenger.stealth.BlindTokenService
import com.construct.messenger.stealth.IntakeCredentials
import com.construct.messenger.stealth.ServerKeysProvider
import com.construct.messenger.stealth.ServerTrustRefresh
import com.construct.messenger.ui.components.ConnectionStatus
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import shared.proto.core.v1.EnvelopeOuterClass.ContentType
import shared.proto.sentinel.v1.SentinelServiceOuterClass.GetTrustStatusRequest
import shared.proto.core.v1.EnvelopeOuterClass.Envelope
import shared.proto.core.v1.EnvelopeOuterClass.SealedSenderEnvelope
import shared.proto.core.v1.Identity.UserId
import shared.proto.services.v1.MessagingServiceOuterClass.PendingMessage
import uniffi.construct_core.CfeIncomingEvent
import uniffi.construct_core.CryptoException
import uniffi.construct_core.ServerTrustNeed

/**
 * Process-scoped messaging lifecycle. Owns session restore, the receive pipeline,
 * and post-login stealth/OTPK bootstrap.
 *
 * **Not a ViewModel.** Splash / [com.construct.messenger.data.repository.AuthRepository]
 * call [start] after identity is ready; [start] is idempotent.
 *
 * Pipeline:
 * ```
 * give the core the store → import CFE sessions → AppLaunched
 *   → MessageRouter.start + MessageProcessor collect
 *   → MessageStreamService.start (which asks for a page of pending messages when no stream opens)
 * ```
 */
@Singleton
class MessagingRuntime @Inject constructor(
    private val cryptoManager: CryptoManager,
    private val keystoreManager: KeystoreManager,
    private val sessionManager: SessionManager,
    private val sessionStateStore: SessionStateStore,
    private val ackStore: AckStore,
    private val stores: LocalStores,
    private val stream: MessageStreamService,
    private val router: MessageRouter,
    private val processor: MessageProcessor,
    private val messagingService: MessagingService,
    private val uploadPreKeys: UploadPreKeysUseCase,
    private val serverKeys: ServerKeysProvider,
    private val serverTrust: ServerTrustRefresh,
    private val blindTokens: BlindTokenService,
    private val intake: IntakeCredentials,
    private val rotateSignedPreKey: RotateSignedPreKeyUseCase,
    private val timerBridge: CfeTimerBridge,
    private val cursorTracker: StreamCursorTracker,
    private val kyberPrekeys: KyberPrekeyService,
    private val authSession: AuthSessionManager,
    private val transportRouter: TransportRouter,
    private val pendingResends: PendingResends,
    private val fanoutRetries: FanoutRetries,
    private val receipts: DeliveryReceipts,
    private val deviceMetadata: DeviceMetadataPublisher,
    private val contactAvatars: ContactAvatars,
    private val accountKeys: com.construct.messenger.devicelink.AccountKeyService,
    // Lazy: the profile is sent through the send path, which reaches back into the runtime.
    private val shareProfile: dagger.Lazy<com.construct.messenger.domain.usecase.ShareProfileUseCase>,
    private val blockSync: com.construct.messenger.data.repository.BlockSyncService,
    private val mailboxGap: com.construct.messenger.data.repository.MailboxGapNotice,
    private val suspended: com.construct.messenger.data.repository.SuspendedAccount,
    private val grpcClient: com.construct.messenger.data.api.GrpcClient,
    private val connectionSummary: com.construct.messenger.diagnostics.ConnectionSummary,
    // Lazy: the repository sends through the send path, which reaches back into the runtime.
    private val messagesRepository: dagger.Lazy<com.construct.messenger.data.repository.MessagesRepositoryImpl>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reorder = ReorderDiagnostics(cryptoManager::reorderStats)
    private var reorderJob: Job? = null
    private var intakeJob: Job? = null
    private var refreshJob: Job? = null
    private val startMutex = Mutex()

    @Volatile
    var isStarted: Boolean = false
        private set

    private var processorJob: Job? = null
    private var suspensionJob: Job? = null

    val lastHeartbeatAt: StateFlow<Long?> get() = stream.lastHeartbeatAt

    val connectionStatus: StateFlow<ConnectionStatus> = stream.isConnected
        .map { connected -> if (connected) ConnectionStatus.CONNECTED else ConnectionStatus.DISCONNECTED }
        .stateIn(scope, SharingStarted.Eagerly, ConnectionStatus.UNKNOWN)

    /**
     * Bring the receive path up. No-op if already started or if the orchestrator
     * is not ready ([CryptoManager.setLocalUserId] has not run).
     */
    suspend fun start() = startMutex.withLock {
        if (isStarted) return
        if (!cryptoManager.isMessagingReady) {
            Log.w(TAG, "start skipped — orchestrator not ready (setLocalUserId first)")
            return
        }

        // Before the first event: from here the core writes each message it opens before it gives
        // out the session with the key spent (todo 428).
        cryptoManager.keepOpenedIn(stores.backing().core)
        restoreSessions()
        // Before anything is received; see there.
        timerBridge.start()
        transportRouter.start()
        // Forced, once per start: a removed device hears it now, not when its 24-hour token ends. Not
        // waited for: on a network that freezes the direct path that sign-in took 11 s, and a stored
        // token that still lives opens the stream without it (Redmi, 2026-12-20). One that has
        // ended the stream renews itself.
        if (refreshJob?.isActive != true) refreshJob = scope.launch { authSession.keepFresh(forceOwed = true) }

        // The collector must be subscribed before anything is received: MessageRouter.routed is a
        // SharedFlow with no replay, and tryEmit with no subscriber drops the event. Drained
        // first, every message queued while offline was fetched and discarded without a trace
        // (seen on a device, 2026-09-24: "drained 2 pending message(s)", no chat). UNDISPATCHED
        // runs the launch up to its first suspension — inside collect, after subscribing.
        if (processorJob?.isActive != true) {
            processorJob = scope.launch(start = CoroutineStart.UNDISPATCHED) { collectRouted() }
        }
        if (suspensionJob?.isActive != true) {
            suspensionJob = scope.launch {
                suspended.load()
                // What was waiting is given up now, not at its due time.
                suspended.isSuspended.collect { if (it) fanoutRetries.drainSoon() }
            }
        }
        router.start(scope)
        stream.start(scope, ::drainPending)

        if (reorderJob?.isActive != true) {
            reorderJob = scope.launch {
                while (true) {
                    runCatching { reorder.sample() }
                    // Riding this loop: the hourly line wakes nothing of its own.
                    connectionSummary.flushIfDue()
                    delay(REORDER_SAMPLE_MS)
                }
            }
        }

        if (intakeJob?.isActive != true) {
            intakeJob = scope.launch {
                // A process the foreground service keeps alive outlives its 7-epoch window; a
                // contact holding our key would then present tags the server no longer has. The
                // once-per-epoch guard keeps this to one RPC a day.
                while (true) {
                    delay(INTAKE_CHECK_MS)
                    runCatching { intake.publishIfNeeded() }
                        .onFailure { Log.w(TAG, "intake publish check failed", it) }
                }
            }
        }

        isStarted = true
        Log.i(TAG, "messaging runtime started")
        launchBackgroundBootstrap()
    }

    fun stop() {
        stream.stop()
        timerBridge.stop()
        router.stop()
        processorJob?.cancel()
        processorJob = null
        suspensionJob?.cancel()
        suspensionJob = null
        reorderJob?.cancel()
        reorderJob = null
        intakeJob?.cancel()
        intakeJob = null
        isStarted = false
    }

    private suspend fun restoreSessions() {
        val blobs = sessionStateStore.loadAllSessions()
        if (blobs.isEmpty()) return

        // The orchestrator owns more than the ratchet. Restore its coordination
        // snapshots before any queued message reaches CFE; importing every stored
        // blob as a session would feed archive/PQ/core state into the wrong API.
        blobs[SessionStateStore.ORCHESTRATOR_STATE_KEY]?.let { bytes ->
            runCatching { cryptoManager.importOrchestratorState(bytes) }
                .onFailure { Log.e(TAG, "orchestrator state restore failed", it) }
        }
        // Rows builds before PQXDH v2 wrote for the ML-KEM-768 layer (Kyber session state, a
        // Kyber SPK slot, deferred PQ contributions). Nothing reads them: the Kyber prekeys are
        // the core's own store now, restored with the orchestrator.
        blobs.keys.filter { SessionStateStore.isLegacyPqKey(it) }.forEach { key ->
            runCatching { sessionStateStore.removeSession(key) }
        }

        val sessions = blobs
            .filterKeys {
                it.startsWith(SessionStateStore.SESSION_KEY_PREFIX) &&
                    IdentityIds.isCryptoDeviceId(it.removePrefix(SessionStateStore.SESSION_KEY_PREFIX))
            }
            .mapKeys { (key, _) -> key.removePrefix(SessionStateStore.SESSION_KEY_PREFIX) }
        val refused = sessionManager.importSessions(sessions)
        // Left on disk, a refused blob would be refused again on every start — and iOS learned
        // that an unusable one can resurrect a stale session later (2026-08-17).
        refused.forEach { runCatching { sessionStateStore.removeSession(SessionStateStore.SESSION_KEY_PREFIX + it) } }
        Log.i(TAG, "restored ${sessions.size - refused.size} of ${sessions.size} session blob(s) and core snapshots")
    }

    /** Beside a stream that does not open: where one does not pass at all, this short call does. */
    private suspend fun drainPending() {
        runCatching {
            // From the committed cursor, one page, and nothing committed from the answer: the
            // server trims up to the cursor it is sent, and a page boundary says nothing about
            // which of the page's messages reached a durable end. The stream's replay from the
            // same cursor re-delivers these entries and advances over them properly.
            // Canon: iOS BackgroundFetchManager.
            val response = messagingService.getPendingMessages(sinceCursor = cursorTracker.committedCursor())
            // Told to the person, not refetched: what was trimmed is gone (TODO 79).
            mailboxGap.record(com.construct.messenger.data.repository.MailboxGap.of(response))
            response.messagesList.forEachIndexed { index, pending ->
                // No message number on a page: its timestamp is the server's receive time (seconds),
                // and the page is in mailbox order — the index breaks a tie (iOS `getPendingMessages`).
                val key = ServerMessageOrder.key(pending.timestamp * 1000, index.toLong())
                router.ingest(pending.toEnvelope(), key)
            }
            if (response.messagesCount > 0) {
                Log.i(TAG, "drained ${response.messagesCount} pending message(s)")
            }
        }.onFailure { Log.w(TAG, "pending-message drain failed — stream will catch up", it) }
    }

    private suspend fun collectRouted() {
        router.routed.collect { event ->
            when (event) {
                // A throw leaves the entry pending: the cursor stalls and the server re-delivers.
                // It is about a message the core has not taken; one it has opened is in its store.
                is MessageRouter.RoutedEvent.Incoming ->
                    runCatching { processor.process(event.message) }
                        .onSuccess { reportCursor(event.message.messageId, it) }
                        .onFailure { router.abandon(event.message.messageId); Log.e(TAG, "process incoming failed", it) }
                is MessageRouter.RoutedEvent.Control ->
                    runCatching { handleControl(event.message) }
                        .onSuccess { reportCursor(event.message.messageId, it) }
                        .onFailure { router.abandon(event.message.messageId); Log.e(TAG, "process control failed", it) }
                is MessageRouter.RoutedEvent.Typing -> Unit
                is MessageRouter.RoutedEvent.ConnectionChanged -> {
                    if (event.connected) {
                        timerBridge.onNetworkReconnected()
                        // Whoever writes only in chats already begun is refused nothing and learns it here.
                        scope.launch {
                            suspended.askServer {
                                grpcClient.sentinel.getTrustStatus(GetTrustStatusRequest.getDefaultInstance()).trustLevelValue
                            }
                        }
                        scope.launch { serverTrust.ifDue(ServerTrustNeed.ROUTINE) }
                        // Resends the network refused; the core will not ask for them again.
                        pendingResends.drainSoon()
                        // Copies a recipient device refused (TODO 155); they also go by their own due time.
                        fanoutRetries.drainSoon()
                        receipts.pathIsBack()
                        // Sends a previous process left on their way (todo 321); once a process.
                        scope.launch { runCatching { messagesRepository.get().resumeOrphanedSends() }.onFailure { Log.w(TAG, "resuming orphaned sends failed", it) } }
                        // Profiles: avatars that did not arrive, and a rebroadcast whose avatar did not upload.
                        contactAvatars.retryPending()
                        shareProfile.get().rebroadcastIfOwed()
                        // Our tags: the epoch may have rolled while the stream was down.
                        scope.launch { runCatching { intake.publishIfNeeded() } }
                        // The wallet: a reconnect is the moment the issuer is reachable again.
                        scope.launch { runCatching { blindTokens.bootstrapInitialBatch() } }
                    }
                    Log.i(TAG, "stream connected=${event.connected}")
                }
            }
        }
    }

    private suspend fun handleControl(message: MessageRouter.IncomingMessage): ProcessingOutcome {
        return when (message.contentType) {
            // END_SESSION (21) from a build before 2026-09-27: acknowledged and nothing else. It
            // named no state, so nothing here could tell whether it was about the one we hold —
            // which is what archived the session opened after it, on every start, on the stand
            // that day (the redelivery fix `5c24a06` was the half-measure).
            ContentType.CONTENT_TYPE_SESSION_RESET -> {
                Log.i(TAG, "END_SESSION ${message.messageId.take(8)}… — retired type, acknowledged and ignored")
                ackStore.markProcessed(message.messageId, message.senderId)
                ProcessingOutcome.Acked
            }
            // DECRYPTION_ERROR (28): the peer could not read something we sent it. The core opens
            // it and answers — retire our current state when the error names it, resend the named
            // message once, or nothing when it is stale. Canon: iOS
            // `SessionCoordinator.messageRouter(_:receivedDecryptionError:payload:opened:)`. Out of a
            // session envelope the payload is the error itself (`opened`), not a box to open.
            ContentType.CONTENT_TYPE_DECRYPTION_ERROR -> {
                val event = decryptionErrorEvent(message)
                if (event == null) {
                    // Unsealed: nothing names the device, and a record is per device.
                    Log.i(TAG, "DECRYPTION_ERROR ${message.messageId.take(8)}… names no device — ignored")
                } else {
                    val device = event.contactId
                    try {
                        val actions = cryptoManager.handleEvent(event)
                        Log.i(TAG, "DECRYPTION_ERROR from ${device.take(8)}… — ${if (actions.isEmpty()) "stale, nothing to do" else "${actions.size} action(s)"}")
                        timerBridge.execute(actions)
                    } catch (e: CryptoException.StoreUnavailable) {
                        // Not read yet: passed now, the state it names would stay in use.
                        Log.e(TAG, "the store took nothing for DECRYPTION_ERROR from ${device.take(8)}… — left to its redelivery", e)
                        return ProcessingOutcome.Deferred
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "DECRYPTION_ERROR from ${device.take(8)}… not delivered to the core", e)
                    }
                }
                ackStore.markProcessed(message.messageId, message.senderId)
                ProcessingOutcome.Acked
            }
            ContentType.CONTENT_TYPE_SESSION_RESET_INIT,
            ContentType.CONTENT_TYPE_KEY_EXCHANGE,
            ContentType.CONTENT_TYPE_SENDER_SYNC,
            -> processor.process(message)
            else -> {
                Log.d(TAG, "control ${message.contentType} ${message.messageId.take(8)}… — acked, not rendered")
                ackStore.markProcessed(message.messageId, message.senderId)
                ProcessingOutcome.Acked
            }
        }
    }

    private fun reportCursor(messageId: String, outcome: ProcessingOutcome) {
        // Through the router: a deferred message's redelivery must get past its in-flight check.
        router.settle(
            messageId,
            when (outcome) {
                ProcessingOutcome.Processed, ProcessingOutcome.Acked -> StreamCursorTracker.Outcome.Durable
                ProcessingOutcome.Deferred -> StreamCursorTracker.Outcome.Deferred
            },
        )
        if (outcome == ProcessingOutcome.Deferred) {
            cursorTracker.headBlocker()?.let { Log.i(TAG, "cursor held by $it") }
        }
    }

    private fun launchBackgroundBootstrap() {
        scope.launch {
            // What follows carries the stored token; ended overnight, it was refused across the board
            // (device log 2026-09-29).
            authSession.ensureFresh()
            runCatching { serverKeys.prefetch() }
                .onFailure { Log.w(TAG, "stealth key prefetch failed", it) }
            runCatching { blindTokens.bootstrapInitialBatch() }
                .onFailure { Log.w(TAG, "privacy-pass bootstrap failed", it) }
            // After the server keys: nothing here seals, but a start that has them is a start
            // that reached the server.
            intake.publishIfNeeded()
            val deviceId = keystoreManager.getDeviceId()
            if (deviceId != null) {
                // Before the replenishment: one-time Kyber keys ride on the classic upload only
                // once this has published the hybrid identity.
                kyberPrekeys.publishIfNeeded(deviceId)
                runCatching { uploadPreKeys.replenishIfNeeded(deviceId) }
                    .onFailure { Log.w(TAG, "OTPK replenish failed", it) }
            }
            runCatching { rotateSignedPreKey.rotateIfNeeded() }
                .onFailure { Log.w(TAG, "SPK rotation failed", it) }
            // After the hybrid identity is out ([kyberPrekeys]): it is what signs the account's key.
            accountKeys.refresh()
            // The own device set is known from here on; it is what invalidates the description.
            deviceMetadata.publishIfNeeded()
            // After login or a restored session: what did not reach the server, then its list (TODO 170).
            blockSync.sync()
        }
    }

    private companion object {
        const val TAG = "MessagingRuntime"
        /** iOS `RuntimeDiagnostics.Config.sampleInterval`. */
        const val REORDER_SAMPLE_MS = 30_000L
        const val INTAKE_CHECK_MS = 60 * 60 * 1000L
    }
}

/**
 * A message pulled at launch, as the envelope the stream would have brought.
 *
 * `this@toEnvelope` is not decoration: the builder has `messageId`, `timestamp`, `contentType` and
 * `encryptedPayload` of its own, and inside `apply` the bare name is the builder's, which is empty.
 */
internal fun PendingMessage.toEnvelope(): Envelope = Envelope.newBuilder().apply {
    setMessageId(this@toEnvelope.messageId)
    setTimestamp(this@toEnvelope.timestamp)
    setContentType(this@toEnvelope.contentType)
    if (sealedInnerData.size() > 0) {
        sealedSender = SealedSenderEnvelope.newBuilder()
            .setSealedInner(sealedInnerData)
            .build()
    } else {
        sender = UserId.newBuilder().setUserId(senderId).build()
        setEncryptedPayload(this@toEnvelope.encryptedPayload)
    }
}.build()

/**
 * What the core is handed for a DECRYPTION_ERROR, or null when nothing names the device it is
 * from (a record is per device). The device is the writer's: the session envelope's, or the one
 * its certificate names. `opened`: the payload came out of a session envelope and is the error
 * itself, not the box the peer sealed to our identity key.
 *
 * The core acts only on a ratchet key of ours that the error names, so neither value can make a
 * forged error act (vault todo 168, core `pqxdh_v2_tests`). What they decide is whether a genuine
 * one is heard: under another device the key is not found, and with the wrong `opened` the core
 * reads a box as the error, or the error as a box, and drops it as unreadable.
 * Canon: iOS `ChatMessage` → `MessageRouter` (`SealedRoutingBoundaryTests`).
 */
internal fun decryptionErrorEvent(message: MessageRouter.IncomingMessage): CfeIncomingEvent.DecryptionErrorReceived? {
    val device = message.senderDeviceId
    if (device.isEmpty()) return null
    return CfeIncomingEvent.DecryptionErrorReceived(
        device,
        message.encryptedPayload,
        opened = message.envelopeSession != null,
    )
}
