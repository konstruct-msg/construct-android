package com.construct.messenger.data.local

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerAccountTrustStoreTest {
    private val store = PeerAccountTrustStore(FakeSessionBlobStore())

    /** Mutations: one record for every contact; a key given is still owed. */
    @Test
    fun eachContactHasItsOwn() = runTest {
        assertNull(store.known("ann"))
        store.keep("ann", byteArrayOf(1))
        store.keep("ann", byteArrayOf(2))
        store.setKeyOwed("bob", true)
        assertArrayEquals(byteArrayOf(2), store.known("ann"))
        assertNull(store.known("bob"))
        assertFalse(store.keyIsOwed("ann"))
        assertTrue(store.keyIsOwed("bob"))
        store.setKeyOwed("bob", false)
        assertFalse(store.keyIsOwed("bob"))
        assertArrayEquals(byteArrayOf(2), store.known("ann"))
    }
}
