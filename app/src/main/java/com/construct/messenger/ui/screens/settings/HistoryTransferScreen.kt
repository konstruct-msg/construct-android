package com.construct.messenger.ui.screens.settings

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.data.model.DevicePlatform
import com.construct.messenger.data.model.LinkedDevice
import com.construct.messenger.data.repository.HistoryTransferState
import com.construct.messenger.devicelink.isDeviceCodeText
import com.construct.messenger.history.HistoryTransferFailure
import com.construct.messenger.ui.components.CTConfirmDialog
import com.construct.messenger.ui.screens.invite.ScannerViewport
import com.construct.messenger.ui.screens.invite.hasCameraPermission
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.HistoryTransferUiState
import com.construct.messenger.viewmodel.HistoryTransferViewModel
import java.time.LocalDate

/** What the screen can ask for. */
private class HistoryTransferActions(
    val choose: (String) -> Unit = {},
    val reload: () -> Unit = {},
    val nearby: () -> Unit = {},
    val save: () -> Unit = {},
    val pick: () -> Unit = {},
    val cancel: () -> Unit = {},
    val dismiss: () -> Unit = {},
    val leave: () -> Unit = {},
    val showCode: () -> Unit = {},
    val scan: () -> Unit = {},
    val pasteCode: (String) -> Unit = {},
)

@Composable
fun HistoryTransferRoute(onLeave: () -> Unit, onShowCode: () -> Unit, viewModel: HistoryTransferViewModel = hiltViewModel()) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(HISTORY_MIME), viewModel::saveTo)
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), viewModel::picked)

    val context = LocalContext.current
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) viewModel.startScan() }

    if (ui.transfer.isUnderWay) KeepScreenOn()
    if (ui.scanning) {
        Box(Modifier.fillMaxSize().background(CTColor.mediaGround)) {
            ScannerViewport(
                onNotAnInvite = {},
                onInvite = viewModel::onScanned,
                recognise = { text, _ -> text.trim().takeIf(::isDeviceCodeText) },
            )
            OutlinedButton(
                onClick = viewModel::stopScan,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(CTSpace.xl),
            ) { Text(stringResource(R.string.action_cancel), color = CTColor.onMedia) }
        }
        return
    }
    ui.codeError?.let { message ->
        CTConfirmDialog(
            title = stringResource(R.string.error),
            message = stringResource(message),
            confirmLabel = stringResource(R.string.ok),
            dismissLabel = null,
            onConfirm = viewModel::dismissCodeError,
            onDismiss = viewModel::dismissCodeError,
        )
    }

    if (ui.picked != null) {
        CTConfirmDialog(
            title = stringResource(R.string.history_receive_confirm_title),
            message = stringResource(R.string.history_receive_confirm_message),
            confirmLabel = stringResource(R.string.history_receive_confirm),
            dismissLabel = stringResource(R.string.action_cancel),
            onConfirm = viewModel::receivePicked,
            onDismiss = { viewModel.picked(null) },
        )
    }
    HistoryTransferScreen(
        ui = ui,
        actions = HistoryTransferActions(
            choose = viewModel::choose,
            reload = viewModel::loadDevices,
            nearby = if (ui.sending) viewModel::sendNearby else viewModel::receiveNearby,
            save = { save.launch("konstruct-history-${LocalDate.now()}.cthf") },
            // Any type: a file that came through another app often lost its own.
            pick = { pick.launch(arrayOf("*/*")) },
            cancel = viewModel::cancel,
            dismiss = viewModel::dismiss,
            leave = onLeave,
            showCode = onShowCode,
            scan = { if (context.hasCameraPermission()) viewModel.startScan() else camera.launch(Manifest.permission.CAMERA) },
            pasteCode = viewModel::onScanned,
        ),
    )
}

private const val HISTORY_MIME = "application/octet-stream"

/** A long history takes minutes, and with the screen off the system may stop the app's work. */
@Composable
private fun KeepScreenOn() {
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
}

@Composable
private fun HistoryTransferScreen(ui: HistoryTransferUiState, actions: HistoryTransferActions) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CTColor.settingsGround)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        SettingsBar(
            title = stringResource(if (ui.sending) R.string.history_send_title else R.string.history_receive_title),
            onBack = actions.leave,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(CTLayout.edgePad),
            verticalArrangement = Arrangement.spacedBy(CTSpace.l),
        ) {
            when (val transfer = ui.transfer) {
                HistoryTransferState.Idle -> if (ui.sending) SendStart(ui, actions) else ReceiveStart(ui, actions)
                is HistoryTransferState.Waiting ->
                    if (transfer.sending) SendWaiting(transfer, actions) else ReceiveWaiting(ui, transfer, actions)
                HistoryTransferState.Declined -> Declined(actions)
                is HistoryTransferState.Running -> Running(transfer, actions)
                is HistoryTransferState.Sent -> Sent(transfer, actions)
                is HistoryTransferState.Received -> Received(transfer, actions)
                is HistoryTransferState.Failed -> Failed(ui, transfer, actions)
            }
        }
    }
}

@Composable
private fun SendStart(ui: HistoryTransferUiState, actions: HistoryTransferActions) {
    Said(stringResource(R.string.history_send_intro))
    when {
        ui.loading && ui.devices.isEmpty() ->
            CircularProgressIndicator(color = CTColor.accent, modifier = Modifier.size(CTIcon.control))
        ui.loadError != null -> {
            Said(stringResource(ui.loadError))
            Secondary(stringResource(R.string.history_try_again), actions.reload)
        }
        ui.devices.isEmpty() -> Said(stringResource(R.string.history_no_other_device))
        else -> {
            SettingsCard(Modifier.selectableGroup()) {
                ui.devices.forEachIndexed { i, device ->
                    if (i > 0) SettingsDivider()
                    ListItem(
                        headlineContent = { Text(device.name ?: stringResource(R.string.device_unnamed)) },
                        supportingContent = { Text(device.shortId) },
                        leadingContent = { RadioButton(selected = device.id == ui.chosen, onClick = null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.selectable(device.id == ui.chosen, role = Role.RadioButton) { actions.choose(device.id) },
                    )
                }
            }
            Primary(stringResource(R.string.history_send_nearby), actions.nearby, enabled = ui.chosen != null)
            Note(stringResource(R.string.history_send_nearby_note))
            Secondary(stringResource(R.string.history_save_file), actions.save, enabled = ui.chosen != null)
            Note(stringResource(R.string.history_send_note))
        }
    }
}

@Composable
private fun SendWaiting(waiting: HistoryTransferState.Waiting, actions: HistoryTransferActions) {
    Headline(stringResource(R.string.history_waiting_title))
    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    Said(stringResource(R.string.history_send_waiting))
    if (waiting.long) {
        Note(stringResource(R.string.history_not_seen))
        Secondary(stringResource(R.string.history_save_file), actions.save)
    }
    Secondary(stringResource(R.string.device_code_title), actions.showCode)
    Secondary(stringResource(R.string.action_cancel), actions.cancel)
}

/** Listening is the start here: the other device has the history, and decides. */
@Composable
private fun ReceiveWaiting(ui: HistoryTransferUiState, waiting: HistoryTransferState.Waiting, actions: HistoryTransferActions) {
    Headline(stringResource(if (ui.justLinked) R.string.history_just_linked_title else R.string.history_waiting_title))
    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    Said(stringResource(R.string.history_receive_intro))
    if (waiting.long) Note(stringResource(R.string.history_not_seen))
    // The device that sends may be the one that does not know this one.
    Secondary(stringResource(R.string.device_code_title), actions.showCode)
    FileOrSkip(ui, actions)
}

@Composable
private fun Declined(actions: HistoryTransferActions) {
    Headline(stringResource(R.string.history_declined_title))
    Said(stringResource(R.string.history_declined))
    Primary(stringResource(R.string.history_done), onClick = { actions.dismiss(); actions.leave() })
}

@Composable
private fun ReceiveStart(ui: HistoryTransferUiState, actions: HistoryTransferActions) {
    Said(stringResource(R.string.history_receive_intro))
    Primary(stringResource(R.string.history_receive_nearby), actions.nearby)
    FileOrSkip(ui, actions)
}

@Composable
private fun FileOrSkip(ui: HistoryTransferUiState, actions: HistoryTransferActions) {
    Secondary(stringResource(R.string.history_pick_file), actions.pick)
    Note(stringResource(R.string.history_pick_file_note))
    if (ui.justLinked) {
        TextButton(onClick = actions.leave, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.history_skip)) }
        Note(stringResource(R.string.history_skip_note))
    }
}

@Composable
private fun Running(transfer: HistoryTransferState.Running, actions: HistoryTransferActions) {
    Headline(
        stringResource(
            when {
                !transfer.sending -> R.string.history_receiving
                transfer.nearby -> R.string.history_sending_nearby
                else -> R.string.history_sending
            },
        ),
    )
    if (transfer.mediaBytes > 0) {
        LinearProgressIndicator(
            progress = { (transfer.mediaBytesDone.toFloat() / transfer.mediaBytes).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    }
    if (transfer.messages > 0) Said(stringResource(R.string.history_count_messages, transfer.messages))
    if (transfer.mediaBytes > 0) {
        Said(stringResource(R.string.history_count_media_bytes, formatBytes(transfer.mediaBytesDone), formatBytes(transfer.mediaBytes)))
    }
    Note(stringResource(R.string.history_keep_open))
    Secondary(stringResource(R.string.action_cancel), actions.cancel)
}

@Composable
private fun Sent(sent: HistoryTransferState.Sent, actions: HistoryTransferActions) {
    Headline(stringResource(if (sent.nearby) R.string.history_received_title else R.string.history_sent_title))
    if (!sent.nearby) Said(stringResource(R.string.history_sent_next))
    Said(stringResource(R.string.history_count_messages, sent.messages))
    if (sent.media > 0) Said(stringResource(R.string.history_count_media, sent.media))
    if (sent.unsent > 0) Note(stringResource(R.string.history_sent_unsent, sent.unsent))
    if (sent.mediaMissing > 0) Note(stringResource(R.string.history_sent_media_missing, sent.mediaMissing))
    Primary(stringResource(R.string.history_done), onClick = { actions.dismiss(); actions.leave() })
}

@Composable
private fun Received(got: HistoryTransferState.Received, actions: HistoryTransferActions) {
    Headline(stringResource(if (got.chatsOnly) R.string.history_received_chats_title else R.string.history_received_title))
    Said(stringResource(R.string.history_received_messages, got.messages))
    if (got.kept > 0) Said(stringResource(R.string.history_received_kept, got.kept))
    if (got.media > 0) Said(stringResource(R.string.history_count_media, got.media))
    if (got.mediaLeftOut > 0) Note(stringResource(R.string.history_received_left_out, got.mediaLeftOut))
    if (got.chatsOnly) Note(stringResource(R.string.history_received_chats_only))
    if (!got.nearby) Note(stringResource(R.string.history_received_delete_file))
    Primary(stringResource(R.string.history_done), onClick = { actions.dismiss(); actions.leave() })
}

@Composable
private fun Failed(ui: HistoryTransferUiState, failed: HistoryTransferState.Failed, actions: HistoryTransferActions) {
    Headline(stringResource(R.string.history_failed_title))
    Said(stringResource(HistoryTransferViewModel.textOf(failed.failure, failed.nearby)))
    if (failed.partly) Said(stringResource(R.string.history_failed_partly))
    if (failed.failure == HistoryTransferFailure.NOT_VERIFIED) {
        Primary(stringResource(R.string.device_code_scan), actions.scan, enabled = !ui.checking)
        PasteLinkButton(enabled = !ui.checking, onPasted = actions.pasteCode)
        Secondary(stringResource(R.string.action_cancel), actions.dismiss)
    } else {
        Primary(stringResource(R.string.history_try_again), actions.dismiss)
    }
}

@Composable
private fun Headline(text: String) = Text(text, style = CTFont.title, color = CTColor.text)

@Composable
private fun Said(text: String) = Text(text, style = CTFont.body, color = CTColor.text)

@Composable
private fun Note(text: String) = Text(text, style = CTFont.caption, color = CTColor.textDim)

@Composable
private fun Primary(label: String, onClick: () -> Unit, enabled: Boolean = true) {
    Button(onClick = onClick, enabled = enabled, shape = OutlinedTextFieldDefaults.shape, modifier = Modifier.fillMaxWidth()) { Text(label) }
}

@Composable
private fun Secondary(label: String, onClick: () -> Unit, enabled: Boolean = true) {
    SettingsOutlinedButton(onClick = onClick, enabled = enabled, shape = OutlinedTextFieldDefaults.shape, modifier = Modifier.fillMaxWidth()) { Text(label) }
}

private val PREVIEW_DEVICES = listOf(
    LinkedDevice("f1a3d746-bbbb", "iPhone", DevicePlatform.IOS, 1_757_000_000, isCurrent = false, isPrimary = true),
    LinkedDevice("38e653ec-cccc", null, null, 1_756_000_000, isCurrent = false, isPrimary = false),
)

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun HistorySendPreview() =
    HistoryTransferScreen(HistoryTransferUiState(sending = true, devices = PREVIEW_DEVICES, chosen = "f1a3d746-bbbb"), HistoryTransferActions())

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun HistoryReceiveJustLinkedPreview() = HistoryTransferScreen(
    HistoryTransferUiState(sending = false, justLinked = true, transfer = HistoryTransferState.Waiting(sending = false)),
    HistoryTransferActions(),
)

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun HistorySendWaitingPreview() = HistoryTransferScreen(
    HistoryTransferUiState(sending = true, transfer = HistoryTransferState.Waiting(sending = true, long = true)),
    HistoryTransferActions(),
)

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun HistoryRunningPreview() = HistoryTransferScreen(
    HistoryTransferUiState(sending = false, transfer = HistoryTransferState.Running(false, true, 4210, 180_000_000, 450_000_000)),
    HistoryTransferActions(),
)

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun HistorySentPreview() = HistoryTransferScreen(
    HistoryTransferUiState(sending = true, transfer = HistoryTransferState.Sent(8123, 412, unsent = 2, mediaMissing = 37)),
    HistoryTransferActions(),
)

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun HistoryChatsOnlyPreview() = HistoryTransferScreen(
    HistoryTransferUiState(sending = false, transfer = HistoryTransferState.Received(283, 0, 0, 0, nearby = true, chatsOnly = true)),
    HistoryTransferActions(),
)

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun HistoryFailedPreview() = HistoryTransferScreen(
    HistoryTransferUiState(sending = false, transfer = HistoryTransferState.Failed(false, HistoryTransferFailure.STORAGE, partly = true)),
    HistoryTransferActions(),
)
