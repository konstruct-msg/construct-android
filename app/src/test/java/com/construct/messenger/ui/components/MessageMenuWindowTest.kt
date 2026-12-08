package com.construct.messenger.ui.components

import android.app.Application
import android.view.WindowManager.LayoutParams
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import com.construct.messenger.R
import com.construct.messenger.data.model.Message
import com.construct.messenger.ui.theme.KonstructMessengerTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MessageMenuWindowTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun longPressMenuDoesNotTakeFocusFromTheComposerWindow() {
        val expanded = mutableStateOf(false)
        val message = Message(id = "msg", chatId = "chat", body = "Long press me", isOutgoing = true)
        compose.setContent {
            KonstructMessengerTheme {
                MessageBubble(
                    message = message,
                    onLongPress = { expanded.value = true },
                    menuExpanded = expanded.value,
                    onDismissMenu = { expanded.value = false },
                )
            }
        }

        compose.onNodeWithText(message.body).performTouchInput { longClick() }
        compose.onNodeWithText(compose.activity.getString(R.string.edit_message)).assertIsDisplayed()
        compose.runOnIdle {
            val popup = WindowInspector.getGlobalWindowViews()
                .mapNotNull { it.layoutParams as? LayoutParams }
                .single { it.type == LayoutParams.TYPE_APPLICATION_SUB_PANEL }
            assertEquals(LayoutParams.FLAG_NOT_FOCUSABLE, popup.flags and LayoutParams.FLAG_NOT_FOCUSABLE)
        }
    }
}
