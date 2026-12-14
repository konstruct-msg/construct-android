package com.construct.messenger.ui.screens.onboarding

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.construct.messenger.R
import com.construct.messenger.data.repository.HistoryImportCounts
import com.construct.messenger.data.repository.HistoryImportOutcome
import com.construct.messenger.data.repository.HistoryImportRefusal
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.HistoryImportPage

@Composable
internal fun HistoryImportStep(
    page: HistoryImportPage,
    onDocument: (Uri?) -> Unit,
    onContinue: () -> Unit,
    onConfirm: () -> Unit,
    onChooseAnother: () -> Unit,
) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), onDocument)
    BackHandler(onBack = onContinue)
    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(CTLayout.edgePad),
        verticalArrangement = Arrangement.spacedBy(CTSpace.m),
    ) {
        Text(stringResource(R.string.history_import_title), style = MaterialTheme.typography.headlineSmall)
        when (page) {
            HistoryImportPage.ChooseFile -> {
                Text(stringResource(R.string.history_import_description))
                Text(stringResource(R.string.history_import_scope))
                PickFileButton { picker.launch(arrayOf("*/*")) }
            }
            HistoryImportPage.ConfirmFile -> {
                Text(stringResource(R.string.history_import_confirm_description))
                Button(onClick = onConfirm, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.history_import_confirm))
                }
                OutlinedButton(onClick = onChooseAnother, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.history_import_choose_another))
                }
            }
            HistoryImportPage.Reading -> {
                CircularProgressIndicator()
                Text(stringResource(R.string.history_import_reading))
            }
            HistoryImportPage.Unavailable -> Text(stringResource(R.string.history_import_unavailable))
            is HistoryImportPage.Finished -> when (val outcome = page.outcome) {
                is HistoryImportOutcome.Complete -> {
                    Text(stringResource(R.string.history_import_done))
                    Counts(outcome.counts)
                }
                is HistoryImportOutcome.Failed -> {
                    Text(stringResource(R.string.history_import_not_complete), color = MaterialTheme.colorScheme.error)
                    Text(stringResource(outcome.reason.textRes()))
                    Text(stringResource(R.string.history_import_prefix_kept))
                    outcome.committed?.let { Counts(it) }
                    PickFileButton { picker.launch(arrayOf("*/*")) }
                }
            }
        }
        if (page != HistoryImportPage.Reading) {
            OutlinedButton(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.history_import_continue))
            }
        }
    }
}

@Composable
private fun PickFileButton(onClick: () -> Unit) {
    Button(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.history_import_pick_file))
    }
}

@Composable
private fun Counts(counts: HistoryImportCounts) {
    Text(stringResource(R.string.history_import_message_counts, counts.messagesAdded.toString(), counts.messagesKept.toString()))
    Text(stringResource(R.string.history_import_other_counts, counts.reactionsAdded.toString(), counts.callsAdded.toString(), counts.recordsSkipped.toString()))
}

private fun HistoryImportRefusal.textRes(): Int = when (this) {
    HistoryImportRefusal.LINK -> R.string.history_import_link_refused
    HistoryImportRefusal.FILE -> R.string.history_import_file_refused
    HistoryImportRefusal.SOURCE -> R.string.history_import_source_refused
    HistoryImportRefusal.INVALID -> R.string.history_import_invalid
    HistoryImportRefusal.INCOMPLETE -> R.string.history_import_incomplete
    HistoryImportRefusal.MEDIA -> R.string.history_import_media_refused
    HistoryImportRefusal.STORAGE -> R.string.history_import_storage_refused
}
