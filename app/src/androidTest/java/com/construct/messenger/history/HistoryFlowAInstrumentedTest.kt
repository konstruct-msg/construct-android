package com.construct.messenger.history

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.construct.messenger.data.local.ChatRecord
import com.construct.messenger.data.local.CoreChatStore
import com.construct.messenger.data.local.CoreContactStore
import com.construct.messenger.data.local.CoreMessageStore
import com.construct.messenger.data.local.LocalStoreFeed
import com.construct.messenger.data.local.MessageRecord
import com.construct.messenger.data.local.ensure
import com.construct.messenger.data.local.ensureForPeer
import com.construct.messenger.data.model.DeliveryStatus
import com.google.protobuf.CodedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.construct_core.DeviceLinkQr
import uniffi.construct_core.HistoryException
import uniffi.construct_core.HistoryFileImport
import uniffi.construct_core.HistoryFileImportException
import uniffi.construct_core.HistoryFileImportSummary
import uniffi.construct_core.HistoryKnownKeys
import uniffi.construct_core.HistoryMessageExport
import uniffi.construct_core.HistoryPeerKeys
import uniffi.construct_core.HistoryRecordOut
import uniffi.construct_core.HistoryStatus
import uniffi.construct_core.LocalStore
import uniffi.construct_core.OrchestratorCore
import uniffi.construct_core.createCryptoCore
import uniffi.construct_core.createOrchestratorCoreFromKeys
import uniffi.construct_core.deriveDeviceId
import uniffi.construct_core.deviceLinkOfferQr
import uniffi.construct_core.historyExportMessage
import uniffi.construct_core.historyQrFingerprint
import uniffi.construct_core.newDeviceLinkSecret
import uniffi.construct_core.readDeviceLinkQr

/** Synthetic two-device CTHF over the actual Android JNI library. No sign-in, UI or network. */
@RunWith(AndroidJUnit4::class)
class HistoryFlowAInstrumentedTest {
    @Test
    fun aPinnedFileAppendsToTheOpenStoreAndTheLocalChatSurvivesReopenAndReplay() = runBlocking {
        withFixture { fixture, source, database ->
            val prefix = source.readBytes()
            val chatId = LocalStore(database.path, localKey()).use { store ->
                val summary = fixture.import(source, store)
                assertEquals(1uL, summary.messagesAdded)
                assertEquals(0uL, summary.messagesKept)
                requireNotNull(store.chatForPeer(PEER)).id
            }
            assertArrayEquals(prefix, source.readBytes())

            LocalStore(database.path, localKey()).use { store ->
                val feed = LocalStoreFeed(store)
                val chats = CoreChatStore(feed) { ACCOUNT }
                val messages = CoreMessageStore(feed, { ACCOUNT })
                assertEquals(chatId, chats.ensureForPeer(ACCOUNT, PEER))
                assertEquals(listOf("from the old device"), messages.observeChat(chatId).first().map { it.text })
                assertTrue(messages.insert(MessageRecord(REPLY, chatId, "reply on Android", true, 20, DeliveryStatus.SENT)))
                val replay = fixture.import(source, store)
                assertEquals(0uL, replay.messagesAdded)
                assertEquals(1uL, replay.messagesKept)
                assertEquals(setOf(MESSAGE, REPLY), messages.observeChat(chatId).first().map { it.id }.toSet())
                assertEquals(1, store.chats().size)
            }
            assertArrayEquals(prefix, source.readBytes())
        }
    }

    @Test
    fun aMissingOrWrongQrPinDoesNotWriteToTheStore() = runBlocking {
        withFixture { fixture, source, database ->
            val before = source.readBytes()
            LocalStore(database.path, localKey()).use { store ->
                val missing = assertThrows(HistoryFileImportException.Protocol::class.java) { fixture.import(source, store, null) }
                assertTrue(missing.reason is HistoryException.QrPinAbsent)
                val wrongPin = fixture.pin.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
                val wrong = assertThrows(HistoryFileImportException.Protocol::class.java) { fixture.import(source, store, wrongPin) }
                assertTrue(wrong.reason is HistoryException.QrPinMismatch)
                assertNull(store.chatForPeer(PEER))
                assertEquals(0uL, store.messageCount())
            }
            assertArrayEquals(before, source.readBytes())
        }
    }

    @Test
    fun bytesAfterProtocolEofDoNotBecomeSuccess() = runBlocking {
        withFixture { fixture, source, database ->
            source.appendBytes(byteArrayOf(1))
            val before = source.readBytes()
            LocalStore(database.path, localKey()).use { store ->
                val error = assertThrows(HistoryFileImportException.Protocol::class.java) { fixture.import(source, store) }
                assertTrue(error.reason is HistoryException.Malformed)
                assertEquals(1uL, store.messageCount()) // only the already verified prefix
            }
            assertArrayEquals(before, source.readBytes())
        }
    }

    private class Fixture(val recipient: OrchestratorCore, val sourceKeys: HistoryKnownKeys, val pin: ByteArray) {
        fun import(file: File, store: LocalStore, pin: ByteArray? = this.pin): HistoryFileImportSummary =
            recipient.historyImportFile(store, accountBytes, pin, 100).use { reader ->
                // Exercise short reads instead of assuming a selected document fills every buffer.
                object : FilterInputStream(file.inputStream()) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len.coerceAtMost(13))
                }.use { input ->
                    readTranscript(input, reader) { deviceId ->
                        assertEquals(deriveDeviceId(sourceKeys.identityPublic), deviceId)
                        sourceKeys
                    }
                }
            }
    }

    private suspend fun withFixture(block: suspend (Fixture, File, File) -> Unit) {
        val root = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val directory = java.nio.file.Files.createTempDirectory(root.toPath(), "history-flow-a-test").toFile()
        try {
            val source = File(directory, "test.cthf")
            val database = File(directory, "android.db")
            device().use { old ->
                device().use { new ->
                    val identity = old.getRegistrationBundleFields().identityPublic
                    val hybrid = old.ensureHybridSignatureKey()
                    val qr = deviceLinkOfferQr("fixture-token", historyQrFingerprint(identity, hybrid), newDeviceLinkSecret())
                    val offer = readDeviceLinkQr(qr) as DeviceLinkQr.Offer
                    val fixture = Fixture(new, HistoryKnownKeys(identity, hybrid), requireNotNull(offer.fingerprint))
                    val targetHybrid = new.ensureHybridSignatureKey()
                    val spk = new.currentKyberSpkUpload() ?: run {
                        new.beginKyberSpkRotation()
                        check(new.commitKyberSpkRotation())
                        requireNotNull(new.currentKyberSpkUpload())
                    }
                    val target = HistoryPeerKeys(new.getRegistrationBundleFields().identityPublic, targetHybrid, spk.publicKey, spk.keyId)
                    val message = exportedMessage()
                    old.historyOfferFile(accountBytes, target).use { sender ->
                        source.outputStream().use { stream ->
                            stream.write(sender.firstFrame())
                            stream.write(sender.pushRecords(listOf(HistoryRecordOut(1u, manifest(sender.snapshotId())), HistoryRecordOut(4u, message))))
                            stream.write(sender.finish())
                        }
                    }
                    block(fixture, source, database)
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    private suspend fun exportedMessage(): ByteArray = LocalStore.inMemory(localKey()).use { store ->
        val feed = LocalStoreFeed(store)
        CoreContactStore(feed, { ACCOUNT }).ensure(PEER)
        val sourceChat = "sender-local-id"
        CoreChatStore(feed) { ACCOUNT }.insert(ChatRecord(sourceChat, PEER))
        CoreMessageStore(feed, { ACCOUNT }).insert(MessageRecord(MESSAGE, sourceChat, "from the old device", false, 10, DeliveryStatus.DELIVERED))
        (historyExportMessage(requireNotNull(store.message(MESSAGE)), ACCOUNT, PEER) as HistoryMessageExport.Record).record
    }

    private fun device(): OrchestratorCore = createCryptoCore().use { bootstrap ->
        val id = deriveDeviceId(bootstrap.getRegistrationBundleFields().identityPublic)
        val keys = bootstrap.exportPrivateKeys()
        try {
            createOrchestratorCoreFromKeys(keys, id)
        } finally {
            keys.fill(0)
        }
    }

    /** The test's phase-3 manifest; framing, signing, records and store writes are the core's. */
    private fun manifest(snapshotId: ByteArray): ByteArray = ByteArrayOutputStream().run {
        CodedOutputStream.newInstance(this).apply {
            writeUInt32(1, 1) // format_version
            writeByteArray(2, snapshotId)
            writeByteArray(3, accountBytes)
            writeUInt32(13, 3) // transcript and media, as in the Apple file exporter; no blobs here
            flush()
        }
        toByteArray()
    }

    private companion object {
        const val ACCOUNT = "11111111-1111-4111-8111-111111111111"
        const val PEER = "22222222-2222-4222-8222-222222222222"
        const val MESSAGE = "33333333-3333-4333-8333-333333333333"
        const val REPLY = "44444444-4444-4444-8444-444444444444"
        val accountBytes: ByteArray = UUID.fromString(ACCOUNT).let { ByteBuffer.allocate(16).putLong(it.mostSignificantBits).putLong(it.leastSignificantBits).array() }
        fun localKey() = ByteArray(32) { 1 }
    }
}

/** Stand driver: feed at most the core's requested block and let it decide what can be written. */
private fun readTranscript(input: InputStream, reader: HistoryFileImport, keys: (String) -> HistoryKnownKeys): HistoryFileImportSummary {
    while (true) {
        val block = ByteArray(reader.need().toInt())
        check(block.isNotEmpty()) { "core requested no bytes before completion" }
        val count = input.read(block)
        if (count == -1) return reader.endOfInput() // core reports truncation
        check(count > 0) { "file made no progress" }
        when (val status = reader.feed(if (count == block.size) block else block.copyOf(count))) {
            HistoryStatus.NeedMore -> Unit
            is HistoryStatus.AwaitKeys -> reader.acceptSource(keys(status.senderDeviceId))
            HistoryStatus.Done -> {
                val extra = input.read()
                if (extra != -1) reader.feed(byteArrayOf(extra.toByte()))
                return reader.endOfInput()
            }
            HistoryStatus.Skipped -> error("a CTHF file cannot be a nearby skip")
        }
    }
}
