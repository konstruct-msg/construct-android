package com.construct.messenger.ui.components

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.construct.messenger.R
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.construct.messenger.data.model.MediaItem
import com.construct.messenger.data.model.Message
import com.construct.messenger.data.model.MessageMedia
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The picture open over a chat. Each test names the mutation that reddens it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MediaViewingTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var viewing: MediaViewing
    private val messages = mutableStateOf(listOf(message("a", 1), message("b", 3)))

    private fun message(id: String, pictures: Int) = Message(
        id = id, chatId = "c", body = "", isOutgoing = false, timestamp = 0,
        media = MessageMedia.Album(List(pictures) { MediaItem(mediaId = "$id$it", key = ByteArray(32), mimeType = "image/jpeg", hash = ByteArray(32), sizeBytes = 1) }),
    )

    private val show: @androidx.compose.runtime.Composable () -> Unit = {
        viewing = rememberMediaViewing()
        MediaViewingHost(viewing, messages.value, loadVideo = { ByteArray(0) }, onSave = {}, onShare = {})
    }

    private fun counter(page: Int, of: Int) = compose.activity.getString(R.string.media_viewer_counter, page, of)

    /**
     * Turning the phone makes the activity anew: the same picture is open after it. Testers,
     * 0.40.0: it closed. Mutation: `remember` instead of `rememberSaveable` — this reddens.
     */
    @Test
    fun turningThePhoneLeavesThePictureOpen() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { show() }
        compose.runOnIdle { viewing.open("b", 1) }
        compose.onNodeWithText(counter(2, 3)).assertExists()

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText(counter(2, 3)).assertExists()
    }

    /** Closing it closes it. Mutation: an empty `close` — this reddens. */
    @Test
    fun closingItClosesIt() {
        compose.setContent { show() }
        compose.runOnIdle { viewing.open("b", 0) }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.close)).performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertNull(viewing.messageId) }
        compose.onNodeWithText(counter(1, 3)).assertDoesNotExist()
    }

    /** Its message deleted under it: the viewer goes. Mutation: fall back to the first message. */
    @Test
    fun aDeletedMessageTakesItAway() {
        compose.setContent { show() }
        compose.runOnIdle { viewing.open("b", 0) }
        compose.onNodeWithText(counter(1, 3)).assertExists()
        compose.runOnIdle { messages.value = listOf(message("a", 1)) }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.close)).assertDoesNotExist()
    }

    /**
     * The bubble does not hold it: a bubble scrolled away, or not on a landscape screen at all,
     * would take the picture with it. Mutation: put a `MediaViewer` back in the bubble.
     */
    @Test
    fun theBubbleDoesNotHoldTheViewer() {
        val source = File("src/main/java/com/construct/messenger/ui/components/MessageBubble.kt").readText()
        assertFalse(source.contains("MediaViewer("))
    }
}
