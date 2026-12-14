package com.construct.messenger.ui.screens.onboarding

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.construct.messenger.R
import com.construct.messenger.data.repository.HistoryImportCounts
import com.construct.messenger.data.repository.HistoryImportOutcome
import com.construct.messenger.data.repository.HistoryImportRefusal
import com.construct.messenger.viewmodel.HistoryImportPage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HistoryImportStepTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun choosingAFileUsesTheSystemDocumentPickerAndForwardsItsUri() {
        val selected = mutableListOf<Uri?>()
        compose.setContent { HistoryImportStep(HistoryImportPage.ChooseFile, selected::add, {}, {}, {}) }
        val fixture = Uri.parse("content://test.documents/document/history.cthf")
        compose.onNodeWithText(text(R.string.history_import_pick_file)).performClick()
        compose.runOnIdle {
            val activity = shadowOf(compose.activity)
            val launched = activity.nextStartedActivityForResult.intent
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, launched.action)
            activity.receiveResult(launched, Activity.RESULT_OK, Intent().setData(fixture))
        }
        compose.runOnIdle { assertEquals(listOf(fixture), selected) }
    }

    @Test
    fun refusalShowsOnlyTheCommittedPrefixAndOffersAnotherFile() {
        val counts = HistoryImportCounts(1u, 2u, 0u, 0u, 0u)
        val failed = HistoryImportOutcome.Failed(HistoryImportRefusal.MEDIA, counts)
        compose.setContent { HistoryImportStep(HistoryImportPage.Finished(failed), {}, {}, {}, {}) }
        compose.onNodeWithText(text(R.string.history_import_not_complete)).assertExists()
        compose.onNodeWithText(text(R.string.history_import_media_refused)).assertExists()
        compose.onNodeWithText(text(R.string.history_import_done)).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.history_import_message_counts, "1", "2")).assertExists()
        compose.onNodeWithText(text(R.string.history_import_pick_file)).assertExists()
    }

    @Test
    fun selectedFileRequiresAnExplicitConfirmation() {
        var confirmed = false
        var changed = false
        compose.setContent { HistoryImportStep(HistoryImportPage.ConfirmFile, {}, {}, { confirmed = true }, { changed = true }) }
        compose.onNodeWithText(text(R.string.history_import_confirm_description)).assertExists()
        compose.onNodeWithText(text(R.string.history_import_choose_another)).performClick()
        compose.runOnIdle { assertEquals(true, changed); assertEquals(false, confirmed) }
        compose.onNode(hasText(text(R.string.history_import_confirm)) and hasClickAction()).performClick()
        compose.runOnIdle { assertEquals(true, confirmed) }
    }

    private fun text(id: Int) = compose.activity.getString(id)
}
