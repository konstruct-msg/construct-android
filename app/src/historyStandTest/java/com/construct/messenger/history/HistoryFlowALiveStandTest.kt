package com.construct.messenger.history

import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.UserHandle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.construct.messenger.MainActivity
import com.construct.messenger.domain.usecase.SendOutcome
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import shared.proto.services.v1.KeyServiceOuterClass.GetPreKeyBundlesRequest
import uniffi.construct_core.DeviceLinkQr
import uniffi.construct_core.HistoryFileImportSummary
import uniffi.construct_core.HistoryKnownKeys
import uniffi.construct_core.readDeviceLinkQr

/** Opt-in: makes a real device link on a fresh emulator profile and imports one Apple stand file. */
@RunWith(AndroidJUnit4::class)
class HistoryFlowALiveStandTest {
    @Test
    fun theStandUsesTheFreshProfilesInstalledStore() = runBlocking(Dispatchers.IO) {
        requireIsolatedStand()
        val app = EntryPointAccessors.fromApplication(
            InstrumentationRegistry.getInstrumentation().targetContext, HistoryFlowAStandEntryPoint::class.java,
        )
        check(app.keys().getUserId() == null) { "stand profile already linked" }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val store = app.stores().openStoreForImport()
            assertEquals(0uL, store.messageCount())
            lateinit var activityStores: com.construct.messenger.data.local.LocalStores
            scenario.onActivity { activityStores = it.localStores }
            assertTrue(store === activityStores.openStoreForImport())
        }
    }

    @Test
    fun linkFromAppleAndImportIntoTheRunningAndroidApp() = runBlocking(Dispatchers.IO) {
        requireIsolatedStand()
        val args = InstrumentationRegistry.getArguments()
        val peer = UUID.fromString(requireNotNull(args.getString("peerId"))).toString()
        val marker = requireNotNull(args.getString("marker")).also { require(it.isNotBlank()) }
        val expected = args.getString("expectedMessages")?.toULong() ?: 1uL
        require(expected > 0uL)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val stand = File(context.filesDir, "history-flow-a-stand")
        val offerCopy = File(stand, "offer")
        val offer = readDeviceLinkQr(offerCopy.readText().trim()) as? DeviceLinkQr.Offer
            ?: error("the stand needs a Flow A offer")
        val fingerprint = requireNotNull(offer.fingerprint).copyOf()
        val source = File(stand, "snapshot.cthf")
        check(!source.exists()) { "publish the file only after this device is linked" }
        val app = EntryPointAccessors.fromApplication(context, HistoryFlowAStandEntryPoint::class.java)
        val keys = app.keys()
        check(keys.getUserId() == null && keys.getDeviceId() == null &&
            keys.getAccessToken() == null && keys.getRefreshToken() == null) { "stand must start on a fresh profile" }
        val heldKeys = keys.getPrivateKeys()
        if (heldKeys != null) {
            heldKeys.fill(0)
            error("stand profile already has device keys")
        }
        val store = app.stores().openStoreForImport()
        check(store.messageCount() == 0uL && store.chats().isEmpty()) { "stand store is not empty" }

        ActivityScenario.launch(MainActivity::class.java).use {
            // Same repository as the normal scan/paste flow. Capture only this operation's pin.
            try {
                app.auth().linkDevice(offer)
            } finally {
                // Temporary copy of the QR, not the selected CTHF or the source QR on the host.
                offerCopy.delete()
            }
            val account = checkNotNull(keys.getUserId())
            val device = checkNotNull(keys.getDeviceId())
            check(peer != account) { "the stand needs a separate test contact" }
            progress("Flow A linked: device ${device.take(8)}…; waiting for the Apple CTHF addressed to this Android")
            withTimeout(15 * 60 * 1_000L) { while (!source.isFile) delay(250) }
            val digest = source.sha256()

            suspend fun importPinnedFile(): HistoryFileImportSummary {
                check(keys.getUserId() == account && keys.getDeviceId() == device) { "the linked account changed" }
                val reader = app.crypto().openHistoryImport(store, historyAccountBytes(account), device, fingerprint)
                return reader.use { core ->
                    source.inputStream().buffered().use { input ->
                        readTranscript(input, core) { sender ->
                            // One read-only lookup of our own account. Do not consume an OTPK,
                            // update peer_devices, or send the file's selected source ID.
                            val answer = app.grpc().sealedKey.getPreKeyBundles(
                                GetPreKeyBundlesRequest.newBuilder().setUserId(account).setConsumeOneTimePrekey(false).build(),
                            )
                            val bundle = requireNotNull(answer.bundlesList.singleOrNull { it.deviceId == sender }) {
                                "the file source has no exact own-account directory entry"
                            }.bundle
                            HistoryKnownKeys(bundle.identityKey.toByteArray(), bundle.hybridIdentityKey.toByteArray())
                        }
                    }
                }
            }

            val imported = importPinnedFile()
            assertEquals(expected, imported.messagesAdded)
            val chatId = checkNotNull(store.chatForPeer(peer)).id
            val matching = app.messages().observeContact(peer).first().filter { it.body == marker }
            assertEquals("the configured test marker must be visible once", 1, matching.size)
            assertEquals(chatId, matching.single().chatId)
            val replay = importPinnedFile()
            assertEquals(0uL, replay.messagesAdded)
            assertEquals(expected, replay.messagesKept)
            assertEquals(chatId, store.chatForPeer(peer)?.id)
            assertArrayEquals(digest, source.sha256())
            progress("CTHF imported and replayed; real transcript sees one copy; source unchanged")
        }
    }

    @Test
    fun reopenTheImportedChatAfterRestart() = runBlocking(Dispatchers.IO) {
        requireIsolatedStand()
        val args = InstrumentationRegistry.getArguments()
        val peer = UUID.fromString(requireNotNull(args.getString("peerId"))).toString()
        val account = UUID.fromString(requireNotNull(args.getString("accountId"))).toString()
        val marker = requireNotNull(args.getString("marker")).also { require(it.isNotBlank()) }
        val app = EntryPointAccessors.fromApplication(
            InstrumentationRegistry.getInstrumentation().targetContext, HistoryFlowAStandEntryPoint::class.java,
        )
        check(app.keys().getUserId() == account && peer != account) { "not the linked stand account" }
        ActivityScenario.launch(MainActivity::class.java).use {
            val store = app.stores().openStoreForImport()
            val chatId = checkNotNull(store.chatForPeer(peer)).id
            assertEquals("new imported chat has a local UUID", chatId, UUID.fromString(chatId).toString())
            val rows = app.messages().observeContact(peer).first()
            val restored = rows.single { it.body == marker && it.isOutgoing }
            assertEquals(chatId, restored.chatId)
            progress("imported message still visible after process restart")

            if (args.getString("expectReply") == "true") {
                assertEquals(chatId, rows.single { it.body == STAND_REPLY && it.isOutgoing }.chatId)
                progress("the Android reply also survived restart")
            }
            if (args.getString("sendReply") == "true") {
                check(rows.none { it.body == STAND_REPLY && it.isOutgoing }) { "stand reply already exists" }
                withTimeout(30_000) { while (!app.crypto().isMessagingReady) delay(100) }
                val sent = app.messages().send(peer, STAND_REPLY)
                assertTrue("reply was not accepted", sent is SendOutcome.Sent)
                assertEquals(chatId, store.message((sent as SendOutcome.Sent).messageId)?.chatId)
                progress("reply accepted and stored in the same local chat")
            }
        }
    }

    private fun requireIsolatedStand() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("requires explicit stand opt-in", args.getString("historyFlowA") == "true")
        val target = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        check(target == "com.construct.messenger.historys1") { "use the dedicated stand package" }
        if (Build.HARDWARE in setOf("ranchu", "goldfish")) {
            check(Process.myUserHandle() != UserHandle.getUserHandleForUid(0)) { "use a separate Android user" }
        } else {
            check(Build.DEVICE == "begonia" && args.getString("redmiStand") == "true") {
                "physical stand is restricted to the explicitly approved Redmi"
            }
        }
    }

    private fun progress(line: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("stream", "\n$line\n") })
    }

    private fun File.sha256(): ByteArray = inputStream().buffered().use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val block = ByteArray(8 * 1024)
        var count = input.read(block)
        while (count != -1) {
            digest.update(block, 0, count)
            count = input.read(block)
        }
        digest.digest()
    }

    private companion object {
        const val STAND_REPLY = "Android-FlowA-reply-1210"
    }
}
