package com.construct.messenger.viewmodel

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Search in one chat: one question per pause in typing, and the steps between the matches (454). */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptSearchTest {
    private val asked = mutableListOf<String>()
    private val shown = mutableListOf<String>()

    private fun TestScope.search(find: suspend (String) -> List<String>) =
        TranscriptSearch(this, find = { query, _ -> asked += query; find(query) }, show = { shown += it })

    @Test
    fun theStoreIsAskedOnceTypingPauses() = runTest {
        val search = search { listOf("new", "old") }
        search.type("before it is open")
        search.open()
        search.type("k")
        advanceTimeBy(SEARCH_PAUSE_MS - 1)
        search.type(" key ")
        advanceUntilIdle()
        assertEquals(listOf("key"), asked)
        assertEquals(ChatSearch(" key ", listOf("new", "old"), 0, "key"), search.state.value)
        assertEquals(listOf("new"), shown)
    }

    @Test
    fun theStepsGoFromTheNewestToTheOldestAndStopThere() = runTest {
        val search = search { listOf("c", "b", "a") }
        search.open()
        search.type("x")
        advanceUntilIdle()
        assertFalse(search.state.value!!.canGoNewer)
        search.newer()
        search.older()
        search.older()
        assertFalse(search.state.value!!.canGoOlder)
        search.older()
        search.newer()
        assertEquals(listOf("c", "b", "a", "b"), shown)
        assertTrue(search.state.value!!.canGoOlder)
    }

    @Test
    fun anEmptyFieldAsksNothingAndForgetsTheMatches() = runTest {
        val search = search { listOf("a") }
        search.open()
        search.type("x")
        advanceUntilIdle()
        search.type("xy")
        search.type("  ")
        advanceUntilIdle()
        assertEquals(listOf("x"), asked)
        assertEquals(ChatSearch("  "), search.state.value)
    }

    @Test
    fun closingItStopsTheQuestionOnItsWay() = runTest {
        val search = search { listOf("a") }
        search.open()
        search.type("x")
        search.close()
        // Opened again at once: the old question must not answer in the new search.
        search.open()
        advanceUntilIdle()
        assertEquals(ChatSearch(), search.state.value)
        assertTrue(asked.isEmpty() && shown.isEmpty())
        search.close()
        assertNull(search.state.value)
    }

    @Test
    fun aSearchTheStoreRefusedFindsNothing() = runTest {
        val search = search { error("no store") }
        search.open()
        search.type("x")
        advanceUntilIdle()
        assertEquals(ChatSearch("x", answered = "x"), search.state.value)
    }
}
