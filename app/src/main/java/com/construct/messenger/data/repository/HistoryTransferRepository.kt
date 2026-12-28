package com.construct.messenger.data.repository

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.construct.messenger.calls.CallTranscript
import com.construct.messenger.crypto.CryptoManager
import com.construct.messenger.data.local.CoreMessageStore
import com.construct.messenger.data.local.HistoryPinStore
import com.construct.messenger.data.local.KeystoreManager
import com.construct.messenger.data.local.LocalStores
import com.construct.messenger.data.local.TransferredMedia
import com.construct.messenger.data.local.refreshChatPreview
import com.construct.messenger.diagnostics.Log
import com.construct.messenger.history.HistoryCall
import com.construct.messenger.history.HistoryDeclinedException
import com.construct.messenger.history.HistoryInput
import com.construct.messenger.history.HistoryNearby
import com.construct.messenger.history.HistoryOffer
import com.construct.messenger.history.HistoryOutput
import com.construct.messenger.history.HistoryTargetException
import com.construct.messenger.history.HistoryTransferFailure
import com.construct.messenger.history.historyAccountBytes
import com.construct.messenger.history.historyFailureOf
import com.construct.messenger.history.run
import com.construct.messenger.media.OwnOriginals
import com.construct.messenger.security.PeerDeviceVetting
import com.construct.messenger.service.MediaPreviewText
import com.construct.messenger.service.SessionManager
import com.construct.messenger.service.SessionManager.PeerBundle
import com.construct.messenger.service.of
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileNotFoundException
import java.net.SocketTimeoutException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.construct_core.HistoryContents
import uniffi.construct_core.HistoryExport
import uniffi.construct_core.HistoryExportSummary
import uniffi.construct_core.HistoryImportSummary
import uniffi.construct_core.HistoryMediaElsewhere
import uniffi.construct_core.HistoryTarget
import uniffi.construct_core.SharedChatOffer
import uniffi.construct_core.SharedChatSize
import uniffi.construct_core.TakeChatCode
import uniffi.construct_core.historyDiscoveryInstanceName
import uniffi.construct_core.historyDiscoveryTag
import uniffi.construct_core.sharedChatSize

sealed interface HistoryTransferState {
    val isUnderWay: Boolean get() = isWaiting || this is Running

    /** For the other device or for a person: nothing has moved yet, and leaving the screen ends it. */
    val isWaiting: Boolean get() = this is Waiting || this is Asked || this == AwaitingAnswer

    data object Idle : HistoryTransferState

    /** Nearby: the other device is not here yet. [long]: it has been a while, say what is needed. */
    data class Waiting(val sending: Boolean, val long: Boolean = false) : HistoryTransferState

    /** A contact offers the chat they kept with our past account; the person says yes or no ([HistoryTransferRepository.answer]). */
    data class Asked(val messages: Long, val mediaBytes: Long, val firstMs: Long, val lastMs: Long) : HistoryTransferState

    /** The other person reads what we offer them. Nothing of it was sent yet. */
    data object AwaitingAnswer : HistoryTransferState

    /** [mediaBytes] is 0 until the transfer says how much it carries. */
    data class Running(
        val sending: Boolean,
        val nearby: Boolean = false,
        val messages: Long = 0,
        val mediaBytesDone: Long = 0,
        val mediaBytes: Long = 0,
    ) : HistoryTransferState

    /** The history is sent, or its file written. [unsent]: our messages nobody has yet; they stay here and go from here. */
    data class Sent(
        val messages: Long,
        val media: Long,
        val unsent: Long,
        val mediaMissing: Long,
        val nearby: Boolean = false,
    ) : HistoryTransferState

    /**
     * [messages] were not here before; [kept] were. [chatsOnly]: the other device did not come back for the
     * photos and files. An iPhone sends the two apart, and its word that files follow says nothing of when.
     */
    data class Received(
        val messages: Long,
        val kept: Long,
        val media: Long,
        val mediaLeftOut: Long,
        val nearby: Boolean = false,
        val chatsOnly: Boolean = false,
    ) : HistoryTransferState

    /** The other device answered that it sends no history; or that person does not take the chat we offered. */
    data object Declined : HistoryTransferState

    /** [partly]: some of the history is on the receiving device already, and another transfer adds the rest. */
    data class Failed(
        val sending: Boolean,
        val failure: HistoryTransferFailure,
        val partly: Boolean = false,
        val nearby: Boolean = false,
    ) : HistoryTransferState
}

/**
 * The account's history from one of its devices to another, over the Wi-Fi they share or as a file
 * (vault `client/android/ANDROID_HISTORY_TRANSFER.md`). One transfer at a time, in the app's scope:
 * it goes on when the screen that started it is gone. One that still waits for the other device
 * gives way to whatever is asked next.
 */
interface HistoryTransferRepository {
    val state: StateFlow<HistoryTransferState>

    /** Writes the whole history to [place], for [deviceId] alone to open. */
    fun send(deviceId: String, place: Uri)

    /** Adds what the file at [place] carries to this device. The file is left where it is. */
    fun receive(place: Uri)

    /** Offers the whole history to [deviceId] on the local network, until it comes for it. */
    fun sendNearby(deviceId: String)

    /** Waits for this account's other device to offer its history on the local network, and adds it. */
    fun receiveNearby()

    /** What [shareChat] would send from [chatId]; null when there is nothing to hand over. */
    suspend fun sharedSize(chatId: String): SharedChatSize?

    /**
     * Hands over what the chat with [peerId] exchanged with their past accounts, to the device whose
     * [code] was scanned, and waits for it on the local network (todo 466).
     */
    fun shareChat(peerId: String, withMedia: Boolean, code: TakeChatCode)

    /** The code for the contact who kept our chat. For their eyes only: it is what lets them in. */
    suspend fun takeCode(): String

    /** Waits for [contact], who scanned [code], to hand the chat over. Asks before anything is written ([HistoryTransferState.Asked]). */
    fun takeChat(contact: String, code: String)

    /** The person's word on what [HistoryTransferState.Asked] shows. */
    fun answer(take: Boolean)

    /** The screen is gone: a transfer that still waits for the other device stops, a running one goes on. */
    fun stopWaiting()

    /** Stops the transfer; a file being written is deleted, and what was received stays. */
    fun cancel()

    /** The outcome was seen. */
    fun dismiss()
}

/** The directory's answer about [deviceId], as the core's export takes it. */
internal fun historyTarget(deviceId: String, bundles: List<PeerBundle>, pins: ByteArray?): HistoryTarget {
    val device = bundles.firstOrNull { it.deviceId == deviceId } ?: throw HistoryTargetException(HistoryTransferFailure.DEVICE_GONE)
    val b = device.bundle
    val signature = b.kyberPreKeyHybridSignature
    val public = b.kyberPreKeyPublic
    val id = b.kyberPreKeyId
    val createdAt = b.kyberPreKeyCreatedAt
    if (signature == null || public == null || id == null || createdAt == null || PeerDeviceVetting.subjectKeys(device) == null) {
        throw HistoryTargetException(HistoryTransferFailure.DEVICE_NOT_READY)
    }
    return HistoryTarget(
        deviceId = deviceId,
        account = PeerDeviceVetting.offered(bundles),
        pins = pins,
        kyberPrekeyId = id,
        kyberPrekeyPublic = public,
        kyberPrekeyCreatedAt = createdAt,
        kyberPrekeyHybridSignature = signature,
    )
}

@Singleton
class HistoryTransferRepositoryImpl internal constructor(
    private val context: Context,
    private val stores: LocalStores,
    private val crypto: CryptoManager,
    private val keystore: KeystoreManager,
    private val sessions: SessionManager,
    private val pins: HistoryPinStore,
    private val originals: OwnOriginals,
    private val transferred: TransferredMedia,
    private val previews: MediaPreviewText,
    private val nearby: HistoryNearby,
    private val scope: CoroutineScope,
    private val comesBackMs: Long = COMES_BACK_MS,
) : HistoryTransferRepository {
    @Inject constructor(
        @ApplicationContext context: Context,
        stores: LocalStores,
        crypto: CryptoManager,
        keystore: KeystoreManager,
        sessions: SessionManager,
        pins: HistoryPinStore,
        originals: OwnOriginals,
        transferred: TransferredMedia,
        previews: MediaPreviewText,
        nearby: HistoryNearby,
    ) : this(
        context, stores, crypto, keystore, sessions, pins, originals, transferred, previews, nearby,
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
    )

    private val downloads = File(context.filesDir, StorageRepository.MEDIA_DIR)
    private val resolver: ContentResolver get() = context.contentResolver
    private val current = MutableStateFlow<HistoryTransferState>(HistoryTransferState.Idle)
    override val state: StateFlow<HistoryTransferState> = current.asStateFlow()
    private var job: Job? = null

    /** The question [HistoryTransferState.Asked] shows, until it is answered. */
    @Volatile private var asked: CompletableDeferred<Boolean>? = null

    override fun send(deviceId: String, place: Uri) = start(HistoryTransferState.Running(sending = true)) {
        try {
            val sent = writeTo(deviceId, place)
            Log.i(TAG, "history file for ${deviceId.take(8)}…: ${sent.told()}")
            sentState(chats = sent, files = sent, nearby = false)
        } catch (e: Exception) {
            // Half a file opens nowhere, and looks like a whole one in the person's folder.
            withContext(NonCancellable) { runCatching { DocumentsContract.deleteDocument(resolver, place) } }
            throw e
        }
    }

    override fun receive(place: Uri) = start(HistoryTransferState.Running(sending = false)) {
        val file = resolver.openInputStream(place) ?: throw FileNotFoundException("the file does not open")
        val got = file.use { input ->
            val bytes = HistoryInput { max -> ByteArray(max).let { b -> input.read(b).let { n -> if (n < 0) null else b.copyOf(n) } } }
            readFrom(bytes, reply = null, HistoryTransferState.Running(sending = false))
        }
        receivedState(listOfNotNull(got), nearby = false)
    }

    /**
     * The chats on the first connection, the photos and files on the second (CTT1 v2, as on iOS): a
     * drop in the second leaves the chats where they are.
     */
    override fun sendNearby(deviceId: String) = start(HistoryTransferState.Waiting(sending = true)) {
        val account = account()
        val target = onceListed { historyTarget(deviceId, sessions.discoverOwnDeviceBundles(account), pins.current()) }
        val running = HistoryTransferState.Running(sending = true, nearby = true)
        // Made before the wait: a device nothing vouches for is refused now, not when it connects.
        exportFor(account, target, HistoryContents.TRANSCRIPT).use { export ->
            nearby.offered(offerName(account, deviceId)) { offer ->
                val chats = sendOver(offer, export, running)
                Log.i(TAG, "chats sent to ${deviceId.take(8)}…: ${chats.told()}")
                val files = exportFor(account, target, HistoryContents.MEDIA).use { media ->
                    sendOver(offer, media, running.copy(messages = chats.messages.toLong()), comesBack = true)
                }
                Log.i(TAG, "files sent to ${deviceId.take(8)}…: ${files.told()}")
                sentState(chats, files, nearby = true)
            }
        }
    }

    override fun receiveNearby() = start(HistoryTransferState.Waiting(sending = false)) {
        val name = offerName(account(), keystore.getDeviceId() ?: throw HistoryTargetException(HistoryTransferFailure.THIS_DEVICE_NOT_READY))
        val got = mutableListOf<HistoryImportSummary>()
        do {
            val so = HistoryTransferState.Running(
                sending = false, nearby = true, messages = got.sumOf { (it.messagesAdded + it.messagesKept).toLong() },
            )
            val connection = if (got.isEmpty()) {
                nearby.connect(name)
            } else {
                withTimeoutOrNull(comesBackMs) { nearby.connect(name) } ?: return@start receivedState(got, nearby = true, chatsOnly = true)
            }
            got += connection.use { readFrom(it, reply = it, so) } ?: return@start HistoryTransferState.Declined
        } while (got.last().mediaFollows)
        receivedState(got, nearby = true)
    }

    override suspend fun sharedSize(chatId: String): SharedChatSize? = stores.withKey { backing, key ->
        val account = historyAccountBytes(account())
        withContext(Dispatchers.IO) {
            sharedChatSize(backing.core, account, chatId, key, downloads.path, onlyOriginals())
        }
    }?.takeIf { it.messages > 0uL }

    override fun shareChat(peerId: String, withMedia: Boolean, code: TakeChatCode) = start(HistoryTransferState.Waiting(sending = true)) {
        val running = HistoryTransferState.Running(sending = true, nearby = true)
        sharedExport(peerId, withMedia, code).use { export ->
            nearby.offered(offerName(peerId, code.deviceId)) { offer ->
                val sent = HistoryCall(offer).use { call ->
                    var taken = false
                    try {
                        export.run(
                            call,
                            media = originals::read,
                            answer = call::answer,
                            consent = { size ->
                                current.value = HistoryTransferState.AwaitingAnswer
                                call.consent(size).also {
                                    taken = true
                                    current.value = running
                                }
                            },
                        ) { if (taken) current.value = it.over(running) }
                    } catch (e: HistoryDeclinedException) {
                        Log.i(TAG, "the chat was not taken")
                        return@offered HistoryTransferState.Declined
                    }
                }
                Log.i(TAG, "chat handed over: ${sent.told()}")
                sentState(sent, sent, nearby = true)
            }
        }
    }

    override suspend fun takeCode(): String = withContext(Dispatchers.IO) { crypto.takeChatQr() }

    override fun takeChat(contact: String, code: String) = start(HistoryTransferState.Waiting(sending = false)) {
        val name = offerName(account(), keystore.getDeviceId() ?: throw HistoryTargetException(HistoryTransferFailure.THIS_DEVICE_NOT_READY))
        val got = nearby.connect(name).use { readFrom(it, reply = it, HistoryTransferState.Running(sending = false, nearby = true), Handover(contact, code)) }
        // Not taken: the person said so themselves, and needs no telling.
        got?.let { receivedState(listOf(it), nearby = true) } ?: HistoryTransferState.Idle
    }

    override fun answer(take: Boolean) {
        asked?.complete(take)
    }

    override fun cancel() {
        job?.cancel()
    }

    override fun stopWaiting() {
        if (current.value.isWaiting) cancel()
    }

    override fun dismiss() {
        if (!current.value.isUnderWay) current.value = HistoryTransferState.Idle
    }

    /**
     * Runs [transfer] from [first] to the state it answers with. ATOMIC: a run cancelled before it had
     * begun still ends the one it replaced, which nothing else can reach any more.
     */
    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    @Synchronized
    private fun start(first: HistoryTransferState, transfer: suspend () -> HistoryTransferState) {
        val before = job?.takeIf { it.isActive }
        if (before != null && current.value is HistoryTransferState.Running) return
        val (sending, nearby) = when (first) {
            is HistoryTransferState.Running -> first.sending to false
            else -> (first as HistoryTransferState.Waiting).sending to true
        }
        if (before == null) current.value = first
        val started = scope.launch(start = CoroutineStart.ATOMIC) {
            if (before != null) {
                withContext(NonCancellable) { before.cancelAndJoin() }
                ensureActive()
                current.value = first
            }
            val patience = launch {
                delay(NOT_SEEN_MS)
                current.compareAndSet(HistoryTransferState.Waiting(sending), HistoryTransferState.Waiting(sending, long = true))
            }
            try {
                current.value = transfer()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = historyFailureOf(e, sending, nearby)
                Log.e(TAG, "history transfer stopped, sending=$sending nearby=$nearby: $failure", e)
                val partly = (current.value as? HistoryTransferState.Running)?.let { !sending && it.messages > 0 } ?: false
                current.value = HistoryTransferState.Failed(sending, failure, partly, nearby)
            } finally {
                patience.cancel()
            }
        }
        job = started
        // Not inside: cancelled before it had begun, the transfer would never say it is over.
        started.invokeOnCompletion { cause -> if (cause is CancellationException) cancelled(started, sending, nearby) }
    }

    /** The next transfer may be under way before this is called: the state is its own then. */
    @Synchronized
    private fun cancelled(ended: Job, sending: Boolean, nearby: Boolean) {
        Log.i(TAG, "history transfer cancelled, sending=$sending nearby=$nearby")
        if (job === ended && current.value.isUnderWay) current.value = HistoryTransferState.Idle
    }

    private fun account(): String =
        keystore.getUserId() ?: throw HistoryTargetException(HistoryTransferFailure.THIS_DEVICE_NOT_READY)

    /** What the device with the history offers, and the one without looks for: the same on both. */
    private fun offerName(account: String, receiver: String): String =
        historyDiscoveryInstanceName(historyDiscoveryTag(account, receiver))

    /**
     * A device just linked may not have published its keys yet (iOS `waitForPeerKeys`): asked again
     * while waiting can help, and no longer.
     */
    private suspend fun onceListed(target: suspend () -> HistoryTarget): HistoryTarget {
        repeat(KEYS_ATTEMPTS - 1) {
            try {
                return target()
            } catch (e: HistoryTargetException) {
                Log.i(TAG, "the other device is not ready: ${e.failure}")
                delay(KEYS_RETRY_MS)
            }
        }
        return target()
    }

    /** The other device comes back for the files at once, or it is gone. */
    private suspend fun <T : Any> secondConnection(open: suspend () -> T): T =
        withTimeoutOrNull(comesBackMs) { open() } ?: throw SocketTimeoutException("the other device did not come back for the files")

    private suspend fun exportFor(
        account: String,
        target: HistoryTarget,
        contents: HistoryContents,
        toFile: Boolean = false,
    ): HistoryExport = stores.withKey { backing, key ->
        crypto.historyExport(
            store = backing.core,
            account = historyAccountBytes(account),
            toFile = toFile,
            contents = contents,
            target = target,
            mediaKey = key,
            downloads = downloads.path,
            elsewhere = onlyOriginals(),
        )
    } ?: throw HistoryTargetException(HistoryTransferFailure.THIS_DEVICE_NOT_READY)

    /** The export of the chat with [peerId], for the device of theirs that [code] names. */
    private suspend fun sharedExport(peerId: String, withMedia: Boolean, code: TakeChatCode): HistoryExport {
        val account = account()
        val target = try {
            historyTarget(code.deviceId, sessions.discoverPeerBundles(peerId), pins = code.fingerprint)
        } catch (e: HistoryTargetException) {
            throw if (e.failure == HistoryTransferFailure.DEVICE_GONE) HistoryTargetException(HistoryTransferFailure.NOT_THEIR_CODE) else e
        }
        return stores.withKey { backing, key ->
            val chat = backing.chats.forPeer(peerId) ?: throw HistoryTargetException(HistoryTransferFailure.NOTHING_TO_SHARE)
            crypto.historyShareChat(
                store = backing.core,
                account = historyAccountBytes(account),
                chatId = chat.id,
                withMedia = withMedia,
                target = target,
                codeSecret = code.secret,
                mediaKey = key,
                downloads = downloads.path,
                elsewhere = onlyOriginals(),
            )
        } ?: throw HistoryTargetException(HistoryTransferFailure.THIS_DEVICE_NOT_READY)
    }

    /** Shows the person what a contact hands over and waits for their word. */
    private suspend fun ask(offer: SharedChatOffer): Boolean {
        val answer = CompletableDeferred<Boolean>()
        asked = answer
        current.value = HistoryTransferState.Asked(offer.messages.toLong(), offer.mediaBytes.toLong(), offer.firstMessageMs, offer.lastMessageMs)
        return try {
            answer.await().also { Log.i(TAG, "a chat of ${offer.messages} messages offered, taken=$it") }
        } finally {
            asked = null
        }
    }

    private suspend fun writeTo(deviceId: String, place: Uri): HistoryExportSummary {
        val account = account()
        val target = historyTarget(deviceId, sessions.discoverOwnDeviceBundles(account), pins.current())
        return exportFor(account, target, HistoryContents.ALL, toFile = true).use { export ->
            // "wt": a place that held a longer file must not keep its end.
            val file = resolver.openOutputStream(place, "wt") ?: throw FileNotFoundException("the place does not open")
            file.buffered(BUFFER).use { out ->
                export.run(HistoryOutput(out::write), media = originals::read) { current.value = it.over(HistoryTransferState.Running(sending = true)) }
            }
        }
    }

    /** Until the other device answers nothing is being sent, whoever connects. */
    private suspend fun sendOver(
        offer: HistoryOffer,
        export: HistoryExport,
        so: HistoryTransferState.Running,
        comesBack: Boolean = false,
    ): HistoryExportSummary = HistoryCall(offer).use { call ->
        export.run(
            call,
            media = originals::read,
            answer = { size -> if (comesBack) secondConnection { call.answer(size) } else call.answer(size) },
        ) { if (call.isAnswered) current.value = it.over(so) }
    }

    /** Files we sent whose own copy was dropped: only [OwnOriginals] reads them (TODO 154). */
    private fun onlyOriginals(): List<HistoryMediaElsewhere> = originals.sizes()
        .filterKeys { id ->
            val name = MediaRepositoryImpl.fileName(id)
            name != null && !File(downloads, name).exists() && transferred.file(id) == null
        }
        .map { (id, size) -> HistoryMediaElsewhere(id, size.toULong()) }

    /** A contact hands a chat over ([takeChat]): who, and the code they scanned. */
    private class Handover(val contact: String, val code: String)

    /**
     * Adds what [input] carries, counting on from [so]: our own history, or the chat [from] a contact.
     * Null when the other device sends no history, or the person took none.
     */
    private suspend fun readFrom(
        input: HistoryInput,
        reply: HistoryOutput?,
        so: HistoryTransferState.Running,
        from: Handover? = null,
    ): HistoryImportSummary? {
        val account = account()
        val held = pins.current()
        val import = stores.withKey { backing, key ->
            if (from != null) {
                return@withKey crypto.historyTakeChat(
                    store = backing.core,
                    account = historyAccountBytes(account),
                    fromAccount = from.contact,
                    code = from.code,
                    mediaKey = key,
                    downloads = downloads.path,
                    nowMs = System.currentTimeMillis(),
                )
            }
            crypto.historyImport(
                store = backing.core,
                account = historyAccountBytes(account),
                fromFile = reply == null,
                pins = held,
                mediaKey = key,
                downloads = downloads.path,
                nowMs = System.currentTimeMillis(),
            )
        } ?: throw HistoryTargetException(HistoryTransferFailure.THIS_DEVICE_NOT_READY)
        return import.use {
            try {
                current.value = so
                val got = it.run(
                    input = input,
                    account = {
                        PeerDeviceVetting.offered(
                            if (from == null) sessions.discoverOwnDeviceBundles(account) else sessions.discoverPeerBundles(from.contact),
                        )
                    },
                    reply = reply,
                    consent = { offer -> ask(offer).also { yes -> if (yes) current.value = so } },
                ) { now ->
                    current.value = so.copy(
                        messages = so.messages + (now.messagesAdded + now.messagesKept).toLong(),
                        mediaBytesDone = now.mediaBytesReceived.toLong(),
                        mediaBytes = now.mediaBytesTotal.toLong(),
                    )
                }
                got?.pins?.let { list -> pins.keep(list) }
                Log.i(TAG, "history received: ${got?.told() ?: "the other device sends none"}")
                got
            } finally {
                // On a stopped import too: what it wrote is in the chats.
                withContext(NonCancellable) { settleChats(it.summary().chats) }
            }
        }
    }

    /** What the import leaves to the app: the words of the calls, the chats' lines, the media index. */
    private suspend fun settleChats(chatIds: List<String>) {
        if (chatIds.isEmpty()) return
        val backing = stores.backing()
        val messages = backing.messages
        (messages as? CoreMessageStore)?.nameCalls(chatIds) { context.getString(CallTranscript.labelRes(it.incoming, it.status)) }
        for (chatId in chatIds) messages.refreshChatPreview(backing.chats, chatId, previews::of)
        (messages as? CoreMessageStore)?.indexUnindexedMedia()
    }

    private fun HistoryExportSummary.over(so: HistoryTransferState.Running) = so.copy(
        messages = so.messages + messages.toLong(),
        mediaBytesDone = mediaBytesSent.toLong(),
        mediaBytes = mediaBytesTotal.toLong(),
    )

    private fun sentState(chats: HistoryExportSummary, files: HistoryExportSummary, nearby: Boolean) = HistoryTransferState.Sent(
        messages = chats.messages.toLong(),
        media = files.media.toLong(),
        unsent = chats.messagesUnsent.toLong(),
        mediaMissing = (files.mediaMissing + files.mediaTooLarge).toLong(),
        nearby = nearby,
    )

    private fun receivedState(got: List<HistoryImportSummary>, nearby: Boolean, chatsOnly: Boolean = false) = HistoryTransferState.Received(
        messages = got.sumOf { it.messagesAdded.toLong() },
        kept = got.sumOf { it.messagesKept.toLong() },
        media = got.sumOf { it.mediaAdded.toLong() },
        mediaLeftOut = got.sumOf { it.mediaRefused.toLong() },
        nearby = nearby,
        chatsOnly = chatsOnly,
    )

    private fun HistoryExportSummary.told() =
        "$messages messages, $reactions reactions, $calls calls, $media files ($mediaBytesSent B); " +
            "left: $messagesUnsent unsent, $messagesUnreadable unreadable, $rowsInvalid invalid, $mediaMissing files missing, $mediaTooLarge too large"

    private fun HistoryImportSummary.told() =
        "$messagesAdded new messages, $messagesKept held, $reactionsAdded reactions ($reactionsMissingMessage without a message), " +
            "$callsAdded calls, $mediaAdded files ($mediaKept held, $mediaRefused refused, $mediaBytesReceived B), $recordsSkipped records skipped"

    private companion object {
        const val TAG = "HistoryTransfer"
        const val BUFFER = 1 shl 16

        /** As on iOS: after this long say what is needed and offer a file. Nobody gives up by itself. */
        const val NOT_SEEN_MS = 20_000L

        /** iOS `peerKeysAttempts` × `peerKeysRetryDelay`. */
        const val KEYS_ATTEMPTS = 15
        const val KEYS_RETRY_MS = 2_000L

        const val COMES_BACK_MS = 60_000L
    }
}
