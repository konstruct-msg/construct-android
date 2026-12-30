package com.construct.messenger.stealth

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.construct_core.ReceivingOpenResult
import uniffi.construct_core.ServerTrustNeed

/**
 * When the server is asked for the delegations of its keys, and the open that waits for one
 * (vault todo 479). When it is due is the core's rule, run here as built.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ServerTrustRefreshTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs = context.getSharedPreferences("stealth_server_keys_prefs", Context.MODE_PRIVATE)

    // The VEIL mode is a mock with nothing behind it: reading it throws, so an ask that depended
    // on the mode, as the fetch of `/.well-known` does, would fail here.
    private val keys = ServerKeysProvider(context, mock())
    private val new = byteArrayOf(1, 2, 3)
    private var asks = 0
    private val refresh = ServerTrustRefresh(keys) { asks++; listOf(new) }

    private fun answered(secondsAgo: Long) {
        prefs.edit().putLong("trust_answered_at", System.currentTimeMillis() / 1000 - secondsAgo).commit()
    }

    /**
     * The defect, as found on the Redmi: the well-known had been read minutes before the server
     * began to serve delegations, and nothing asked for a day. Mutation: go by `fetched_at`.
     */
    @Test
    fun `a fresh well-known says nothing about the delegations`() = runTest {
        prefs.edit().putLong("fetched_at", System.currentTimeMillis()).commit()
        refresh.ifDue(ServerTrustNeed.ROUTINE)
        assertEquals(1, asks)
        assertArrayEquals(new, keys.serverDelegations().single())
    }

    /** Mutation: ask for a missing key by the routine's time. */
    @Test
    fun `a missing key is asked for though the last answer is recent`() = runTest {
        answered(secondsAgo = 3_600)
        refresh.ifDue(ServerTrustNeed.ROUTINE)
        assertEquals("nothing is missing, and the answer is an hour old", 0, asks)
        refresh.ifDue(ServerTrustNeed.KEY_MISSING)
        assertEquals(1, asks)
        refresh.ifDue(ServerTrustNeed.KEY_MISSING)
        assertEquals("the server has just answered", 1, asks)
    }

    /** Several devices open at once. Mutation: drop the count of asks ended. */
    @Test
    fun `an ask under way serves every need, also when it fails`() = runTest {
        val failing = ServerTrustRefresh(keys) { asks++; delay(100); throw IOException("no network") }
        List(3) { async { failing.ifDue(ServerTrustNeed.KEY_MISSING) } }.awaitAll()
        assertEquals(1, asks)
        assertNull("a failed ask is no answer", keys.trustAnsweredAt())
        failing.ifDue(ServerTrustNeed.KEY_MISSING)
        assertEquals("and holds back nothing", 2, asks)
    }

    /** An empty answer keeps what is held, and is not asked for again on every connection. */
    @Test
    fun `an empty answer keeps the held list and counts`() = runTest {
        keys.storeServerTrust(listOf(new))
        prefs.edit().remove("trust_answered_at").commit()
        val empty = ServerTrustRefresh(keys) { asks++; emptyList() }
        empty.ifDue(ServerTrustNeed.ROUTINE)
        empty.ifDue(ServerTrustNeed.ROUTINE)
        assertEquals(1, asks)
        assertArrayEquals(new, keys.serverDelegations().single())
    }

    private fun opened(awaiting: Boolean) = ReceivingOpenResult(
        openedDevice = if (awaiting) null else "d",
        openerMessageId = if (awaiting) null else "m",
        actions = emptyList(),
        triedMessageIds = emptyList(),
        lastError = null,
        kyberPrekeys = null,
        awaitingServerKey = awaiting,
    )

    /** Mutation: return the first result. */
    @Test
    fun `an open that waited is made again once the key came`() = runTest {
        var opens = 0
        val result = refresh.openHoldingTheKey { trust -> opens++; opened(awaiting = trust.delegations.isEmpty()) }
        assertEquals(2, opens)
        assertEquals("d", result.openedDevice)
    }

    /** Mutation: try again whatever came. */
    @Test
    fun `an open is not made again for the same keys`() = runTest {
        keys.storeServerTrust(listOf(new))
        answered(secondsAgo = 3_600)
        var opens = 0
        val result = refresh.openHoldingTheKey { opens++; opened(awaiting = true) }
        assertEquals(1, asks)
        assertEquals(1, opens)
        assertTrue(result.awaitingServerKey)
    }

    @Test
    fun `an open that needed no key asks nothing`() = runTest {
        refresh.openHoldingTheKey { opened(awaiting = false) }
        assertEquals(0, asks)
    }
}
