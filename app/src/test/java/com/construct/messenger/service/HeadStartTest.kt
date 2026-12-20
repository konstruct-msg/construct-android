package com.construct.messenger.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The stream opens beside a fetch of the pending messages that hangs. */
class HeadStartTest {
    /** Mutation: join without the limit, or cancel the work when it runs out. */
    @Test
    fun `work that hangs is left running`() = runBlocking {
        val answer = CompletableDeferred<Unit>()
        var ingested = false
        val fetch = launch(Dispatchers.Default) { answer.await(); ingested = true }

        withTimeout(5_000) { headStart(fetch, 50) }
        assertFalse(ingested)

        answer.complete(Unit)
        withTimeout(5_000) { fetch.join() }
        assertTrue(ingested)
    }

    /** Messages of the page are routed before the stream's, as long as it comes in time. Mutation: no wait. */
    @Test
    fun `work that ends in time is waited for`() = runBlocking {
        var ingested = false
        val fetch = launch(Dispatchers.Default) { Thread.sleep(100); ingested = true }
        headStart(fetch, 5_000)
        assertTrue(ingested)
    }
}
