package com.construct.messenger.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uniffi.construct_core.LocalStore

/** Use a single Android classloader for the native observer; Robolectric sandboxes share the JNA callback table. */
@RunWith(AndroidJUnit4::class)
class LocalChatAddressInstrumentedTest {
    @Test
    fun aChatObserverFollowsCreationAndReplacement() = runBlocking {
        LocalStore.inMemory(ByteArray(32) { 1 }).use { store ->
            val feed = LocalStoreFeed(store)
            val chats = CoreChatStore(feed) { ME }
            val seen = Channel<String?>(Channel.UNLIMITED)
            val watch = launch { chats.observeIdForPeer(PEER).collect { seen.send(it) } }
            try {
                withTimeout(5_000) {
                    assertNull(seen.receive())
                    CoreContactStore(feed, { ME }).ensure(PEER)
                    assertTrue(chats.insert(ChatRecord(IMPORTED, PEER)))
                    assertEquals(IMPORTED, seen.receive())
                    chats.delete(IMPORTED)
                    assertNull(seen.receive())
                    val replacement = chats.ensureForPeer(ME, PEER)
                    assertEquals(replacement, seen.receive())
                }
            } finally {
                watch.cancelAndJoin()
            }
        }
    }

    private companion object {
        const val ME = "11111111-1111-4111-8111-111111111111"
        const val PEER = "22222222-2222-4222-8222-222222222222"
        const val IMPORTED = "33333333-3333-4333-8333-333333333333"
    }
}
