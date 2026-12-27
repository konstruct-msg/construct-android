package com.construct.messenger.history

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The system's own DNS-SD, on one device: what we offer is found under the name iOS looks for, for
 * both connections of a transfer, and the name is free again at once. No account is needed. Two
 * devices on one Wi-Fi are `docs/STAND.md`.
 */
@RunWith(AndroidJUnit4::class)
class HistoryNearbyInstrumentedTest {
    private val nearby = HistoryNearby(NsdNames(ApplicationProvider.getApplicationContext()))

    @Test
    fun aTransferIsFoundTwiceAndTheNameIsFreeAfter() = runBlocking(Dispatchers.IO) {
        val name = UUID.randomUUID().toString().replace("-", "")
        withTimeout(60_000) {
            repeat(3) { run ->
                val offering = async {
                    nearby.offered(name) { offer ->
                        repeat(2) { i -> offer.accept().use { it.write(byteArrayOf(run.toByte(), i.toByte())) } }
                    }
                }
                repeat(2) { i ->
                    nearby.connect(name).use { assertArrayEquals(byteArrayOf(run.toByte(), i.toByte()), it.readExactly(2)) }
                }
                offering.await()
            }
        }
    }

    /** Looking first and being offered later is the usual order: the new device's screen opens by itself. */
    @Test
    fun aNameOfferedLaterIsFound() = runBlocking(Dispatchers.IO) {
        val name = UUID.randomUUID().toString().replace("-", "")
        withTimeout(30_000) {
            val looking = async { nearby.connect(name).use { it.readExactly(1) } }
            delay(3_000)
            assertFalse(looking.isCompleted)
            val offering = launch { nearby.offered(name) { offer -> offer.accept().use { it.write(byteArrayOf(7)) } } }
            assertTrue(looking.await().single() == 7.toByte())
            offering.join()
        }
    }
}
