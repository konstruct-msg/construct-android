package com.construct.messenger.ui.screens.chat

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The "down" button takes the list to the newest message. The list moves on its own then: read as
 * the person's scroll, the button came back and the date showed on the way (454).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = Application::class)
class TranscriptLeavingTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var list: LazyListState
    private lateinit var following: MutableState<Boolean>
    private lateinit var scope: CoroutineScope
    private val leaving = mutableStateOf(false)
    private val seen = mutableListOf<String>()

    private fun show() = compose.setContent {
        list = rememberLazyListState()
        scope = rememberCoroutineScope()
        following = rememberTranscriptFollow(list, slackPx = 10) { leaving.value }
        ReportSeen(list) { seen += it }
        Box(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), state = list) {
                items((0 until 100).toList(), key = { "m$it" }) { Box(Modifier.fillMaxWidth().height(80.dp)) }
            }
        }
    }

    /** What following says halfway to the newest message. */
    private fun halfway(leave: Boolean): Boolean {
        show()
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle {
            leaving.value = leave
            following.value = true
            scope.launch { list.animateScrollToItem(99) }
        }
        compose.mainClock.advanceTimeBy(100)
        assertTrue("still on the way", list.isScrollInProgress)
        return following.value
    }

    @Test
    fun theWayToTheNewestMessageIsNotReadingHistory() = assertTrue(halfway(leave = true))

    @Test
    fun aScrollToAnotherPlaceIs() = assertFalse(halfway(leave = false))

    /** 891 dp of rows of 80: eleven whole ones, and 11 dp of the twelfth, which is not yet seen. */
    @Test
    fun aRowIsSeenOnceEnoughOfItIsOnScreen() {
        show()
        compose.waitForIdle()
        assertEquals("m10", seen.last())
    }
}
