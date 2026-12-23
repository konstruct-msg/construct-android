package com.construct.messenger.ui.screens.settings

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.construct.messenger.R
import com.construct.messenger.diagnostics.Diagnostics
import com.construct.messenger.diagnostics.LogRecording
import com.construct.messenger.ui.components.CTConfirmDialog
import com.construct.messenger.ui.components.CTSettingsRow
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.DiagnosticsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The log: whether it goes to disk and for how long, sharing it, clearing it, its last lines.
 * **Canon:** iOS `DiagnosticsView`, its log half; debug and tester builds, as the collector itself.
 */
@Composable
fun DiagnosticsScreen(onNavigateBack: () -> Unit, model: DiagnosticsViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bytes by remember { mutableLongStateOf(-1L) }
    var recent by remember { mutableStateOf(emptyList<String>()) }
    var recording by remember { mutableStateOf<LogRecording>(LogRecording.Off) }
    var confirmOff by remember { mutableStateOf(false) }
    suspend fun refresh() {
        recording = Diagnostics.collector?.recording ?: LogRecording.Off
        bytes = withContext(Dispatchers.IO) { Diagnostics.collector?.totalBytes() ?: 0L }
        recent = Diagnostics.collector?.recentLines(RECENT_LINES).orEmpty()
    }
    LaunchedEffect(Unit) { refresh() }
    fun record(new: LogRecording) {
        scope.launch {
            withContext(Dispatchers.IO) { Diagnostics.collector?.setRecording(new) }
            refresh()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CTColor.settingsGround)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        SettingsBar(title = stringResource(R.string.diagnostics_logs), onBack = onNavigateBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = CTSpace.l),
        ) {
            RecordingSection(recording) { choice ->
                when (choice) {
                    RecordingChoice.OFF -> confirmOff = recording != LogRecording.Off
                    RecordingChoice.THREE_DAYS -> record(LogRecording.threeDays(System.currentTimeMillis()))
                    RecordingChoice.OPEN -> record(LogRecording.UntilTurnedOff)
                }
            }

            SettingsHeading(title = stringResource(R.string.diagnostics_title), color = DEBUG_ORANGE)
            SettingsRows {
                CTSettingsRow(
                    label = stringResource(R.string.diagnostics_share_logs).uppercase(),
                    value = if (bytes >= 0) Formatter.formatShortFileSize(context, bytes) else "",
                    valueColor = CTColor.textDim,
                    icon = Icons.Default.Share,
                    modifier = Modifier.clickable {
                        scope.launch {
                            withContext(Dispatchers.IO) { Diagnostics.collector?.flush() }
                            Diagnostics.share(context)
                        }
                    },
                )
                SettingsDivider()
                val noLogs = stringResource(R.string.diagnostics_logs_unavailable)
                CTSettingsRow(
                    label = stringResource(R.string.diagnostics_send_logs_to_chat).uppercase(),
                    icon = Icons.AutoMirrored.Filled.Send,
                    modifier = Modifier.clickable {
                        scope.launch {
                            if (!model.sendLogsToChat(context)) {
                                android.widget.Toast.makeText(context, noLogs, android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                )
                SettingsDivider()
                CTSettingsRow(
                    label = stringResource(R.string.diagnostics_clear_logs).uppercase(),
                    icon = Icons.Default.Delete,
                    isDestructive = true,
                    modifier = Modifier.clickable {
                        scope.launch {
                            withContext(Dispatchers.IO) { Diagnostics.collector?.clear() }
                            refresh()
                        }
                    },
                )
            }

            ChoiceFooter(stringResource(R.string.diagnostics_log_contents))

            if (recent.isNotEmpty()) {
                SettingsHeading(title = stringResource(R.string.diagnostics_recent_logs), color = DEBUG_ORANGE)
                SettingsRows {
                    SelectionContainer {
                        Text(
                            text = recent.asReversed().joinToString("\n"),
                            style = CTFont.micro,
                            color = CTColor.text,
                            modifier = Modifier.padding(CTSpace.m),
                        )
                    }
                }
            }
        }
    }

    if (confirmOff) {
        CTConfirmDialog(
            title = stringResource(R.string.diagnostics_record_off_title),
            message = stringResource(R.string.diagnostics_record_hint),
            confirmLabel = stringResource(R.string.diagnostics_record_off_confirm),
            dismissLabel = stringResource(R.string.action_cancel),
            onConfirm = { confirmOff = false; record(LogRecording.Off) },
            onDismiss = { confirmOff = false },
            isDestructive = true,
        )
    }
}

private enum class RecordingChoice(@StringRes val label: Int) {
    OFF(R.string.diagnostics_record_off),
    THREE_DAYS(R.string.diagnostics_record_days),
    OPEN(R.string.diagnostics_record_open),
}

@Composable
private fun RecordingSection(recording: LogRecording, onSelect: (RecordingChoice) -> Unit) {
    ChoiceSection(
        title = stringResource(R.string.diagnostics_log_collection),
        footer = when (recording) {
            LogRecording.Off -> stringResource(R.string.diagnostics_record_hint)
            is LogRecording.Until -> stringResource(
                R.string.diagnostics_record_until,
                DateUtils.formatDateTime(
                    LocalContext.current,
                    recording.endMs,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
                ),
            )
            LogRecording.UntilTurnedOff -> stringResource(R.string.diagnostics_record_open_hint)
        },
        options = RecordingChoice.entries,
        selected = when (recording) {
            LogRecording.Off -> RecordingChoice.OFF
            is LogRecording.Until -> RecordingChoice.THREE_DAYS
            LogRecording.UntilTurnedOff -> RecordingChoice.OPEN
        },
        onSelect = onSelect,
    ) { Text(stringResource(it.label), style = CTFont.body, color = CTColor.text) }
}

@Preview
@Composable
private fun RecordingOffPreview() {
    Column(Modifier.background(CTColor.settingsGround)) { RecordingSection(LogRecording.Off) {} }
}

@Preview
@Composable
private fun RecordingOpenPreview() {
    Column(Modifier.background(CTColor.settingsGround)) { RecordingSection(LogRecording.UntilTurnedOff) {} }
}

/** Newest first. */
private const val RECENT_LINES = 60

/** iOS marks debug-only surfaces `.orange`. */
/** iOS paints the developer chrome `.orange`; see [CTColor.warning]. */
internal val DEBUG_ORANGE: Color get() = CTColor.warning
