package com.construct.messenger.ui.components

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import com.construct.messenger.data.model.Message
import com.construct.messenger.ui.theme.KonstructMessengerTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp-mdpi")
class MessageBubbleSwipeTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun ownMessageSwipesRightToEditAndLeftToReply() {
        val actions = showBubble(outgoing = true)
        swipe(120f)
        swipe(-120f)
        compose.runOnIdle { assertEquals(listOf("edit", "reply"), actions) }
    }

    @Test
    fun shortSwipesAndRightSwipesOnIncomingOrSelectedMessagesDoNotEdit() {
        val outgoing = mutableStateOf(true)
        val selected = mutableStateOf<Boolean?>(null)
        val actions = showBubble(outgoing, selected)
        swipe(45f)
        compose.runOnIdle { outgoing.value = false }
        swipe(120f)
        swipe(-120f)
        compose.runOnIdle { outgoing.value = true; selected.value = false }
        swipe(120f)
        swipe(-120f)
        compose.runOnIdle { assertEquals(listOf("reply"), actions) }
    }

    /** Sent to a past account of the chat (459): an answer would go to the new one. Mutation: the swipe offered whatever the message. */
    @Test
    fun aMessageOfAPastAccountDoesNotSwipe() {
        val actions = showBubble(mutableStateOf(true), mutableStateOf(null), past = true)
        swipe(120f)
        swipe(-120f)
        compose.runOnIdle { assertEquals(emptyList<String>(), actions) }
    }

    private fun swipe(dx: Float) {
        compose.onNodeWithTag("bubble").performTouchInput {
            swipe(center, center + Offset(dx, 0f), durationMillis = 280)
        }
    }

    private fun showBubble(outgoing: Boolean) = showBubble(mutableStateOf(outgoing), mutableStateOf(null))

    private fun showBubble(
        outgoing: androidx.compose.runtime.State<Boolean>,
        selected: androidx.compose.runtime.State<Boolean?>,
        past: Boolean = false,
    ): MutableList<String> {
        val actions = mutableListOf<String>()
        compose.setContent {
            KonstructMessengerTheme {
                MessageBubble(
                    message = Message(id = "message", chatId = "chat", body = "Hello", isOutgoing = outgoing.value, isOfPastAccount = past),
                    modifier = Modifier.testTag("bubble"),
                    selected = selected.value,
                    onReply = { actions += "reply" },
                    onEdit = { actions += "edit" },
                )
            }
        }
        return actions
    }
}
