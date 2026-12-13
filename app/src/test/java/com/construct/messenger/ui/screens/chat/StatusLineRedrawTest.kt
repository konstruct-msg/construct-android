package com.construct.messenger.ui.screens.chat

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.data.model.Message
import com.construct.messenger.ui.components.MessageBubble
import com.construct.messenger.ui.theme.KonstructMessengerTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The line follows the neighbour. A bubble keyed by its own id must not keep the line it drew
 * when only the next message's status changes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp-mdpi")
class StatusLineRedrawTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aBubbleFollowsItsNeighboursStatus() {
        val start = 1_700_000_000_000L
        val first = message("a", DeliveryStatus.DELIVERED, start)
        val sending = message("b", DeliveryStatus.SENDING, start + 60_000)
        val delivered = sending.copy(deliveryStatus = DeliveryStatus.DELIVERED)
        val messages = mutableStateOf(listOf(first, sending))
        compose.setContent {
            KonstructMessengerTheme {
                val visible = messages.value
                LazyColumn(Modifier.fillMaxSize()) {
                    itemsIndexed(visible, key = { _, message -> message.id }) { index, message ->
                        MessageBubble(
                            message = message,
                            isLastInGroup = isLastInGroup(index, visible),
                            showsStatusLine = showsStatusLine(message, nextInGroup(index, visible)),
                        )
                    }
                }
            }
        }
        compose.onAllNodesWithText(time(start)).assertCountEquals(1)
        compose.runOnIdle { messages.value = listOf(first, delivered) }
        compose.onAllNodesWithText(time(start)).assertCountEquals(0)
        compose.onAllNodesWithText(time(start + 60_000)).assertCountEquals(1)
        compose.runOnIdle { messages.value = listOf(first, sending) }
        compose.onAllNodesWithText(time(start)).assertCountEquals(1)
    }

    private fun message(id: String, status: DeliveryStatus, at: Long) = Message(
        id = id, chatId = "c", body = "hello", isOutgoing = true, timestamp = at, deliveryStatus = status,
    )

    private fun time(at: Long) = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(at))
}
