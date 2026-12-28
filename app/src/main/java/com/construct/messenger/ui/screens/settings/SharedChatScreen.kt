package com.construct.messenger.ui.screens.settings

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.data.repository.HistoryTransferState
import com.construct.messenger.devicelink.isTakeChatText
import com.construct.messenger.history.HistoryTransferFailure
import com.construct.messenger.ui.components.InviteQrImage
import com.construct.messenger.ui.components.inviteQrSize
import com.construct.messenger.ui.screens.invite.ScannerViewport
import com.construct.messenger.ui.screens.invite.hasCameraPermission
import com.construct.messenger.ui.screens.synaps.dayOf
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.SharedChatUiState
import com.construct.messenger.viewmodel.SharedChatViewModel
import uniffi.construct_core.SharedChatSize

private class SharedChatActions(
    val withMedia: (Boolean) -> Unit = {},
    val scan: () -> Unit = {},
    val answer: (Boolean) -> Unit = {},
    val again: () -> Unit = {},
    val cancel: () -> Unit = {},
    val leave: () -> Unit = {},
)

/**
 * The chat with a past account goes to the person's new one, phone to phone (todo 466). The code is only
 * ever scanned: a way to send it as text would let somebody far away take the place of the person.
 */
@Composable
fun SharedChatRoute(onLeave: () -> Unit, viewModel: SharedChatViewModel = hiltViewModel()) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) viewModel.startScan() }

    if (ui.transfer.isUnderWay) KeepScreenOn()
    LaunchedEffect(ui.refused) { if (ui.refused) onLeave() }
    if (ui.scanning) {
        BackHandler(onBack = viewModel::stopScan)
        Box(Modifier.fillMaxSize().background(CTColor.mediaGround)) {
            ScannerViewport(
                onNotAnInvite = {},
                onInvite = viewModel::onScanned,
                recognise = { text, _ -> text.trim().takeIf(::isTakeChatText) },
            )
            OutlinedButton(
                onClick = viewModel::stopScan,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(CTSpace.xl),
            ) { Text(stringResource(R.string.action_cancel), color = CTColor.onMedia) }
        }
        return
    }
    SharedChatScreen(
        ui,
        SharedChatActions(
            withMedia = viewModel::setWithMedia,
            scan = { if (context.hasCameraPermission()) viewModel.startScan() else camera.launch(Manifest.permission.CAMERA) },
            answer = viewModel::answer,
            again = viewModel::again,
            // Giving starts again from here; taking has nothing to go back to but the card.
            cancel = { viewModel.cancel(); if (!ui.giving) onLeave() },
            leave = { viewModel.dismiss(); onLeave() },
        ),
    )
}

@Composable
private fun SharedChatScreen(ui: SharedChatUiState, actions: SharedChatActions) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CTColor.settingsGround)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        SettingsBar(
            title = stringResource(if (ui.giving) R.string.shared_chat_give_title else R.string.shared_chat_take_title),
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
                HistoryTransferState.Idle -> if (ui.giving) GiveStart(ui, actions) else TakeCode(ui, long = false)
                is HistoryTransferState.Waiting -> if (ui.giving) GiveWaiting(transfer, actions) else TakeCode(ui, transfer.long)
                HistoryTransferState.AwaitingAnswer -> AwaitingAnswer(ui, actions)
                is HistoryTransferState.Asked -> Asked(ui, transfer, actions)
                is HistoryTransferState.Running -> TransferRunning(transfer, actions.cancel)
                HistoryTransferState.Declined -> Declined(actions)
                is HistoryTransferState.Sent -> Given(transfer, actions)
                is HistoryTransferState.Received -> Taken(transfer, actions)
                is HistoryTransferState.Failed -> Failed(ui, transfer, actions)
            }
        }
    }
}

@Composable
private fun GiveStart(ui: SharedChatUiState, actions: SharedChatActions) {
    val size = ui.size
    when {
        !ui.loaded -> CircularProgressIndicator(color = CTColor.accent, modifier = Modifier.size(CTIcon.control))
        size == null -> TransferSaid(stringResource(R.string.shared_chat_nothing))
        else -> {
            TransferSaid(stringResource(R.string.shared_chat_give_intro, ui.name))
            TransferSaid(sizeText(size.messages.toLong(), size.firstMessageMs, size.lastMessageMs))
            if (size.media > 0uL) {
                SettingsCard {
                    ListItem(
                        headlineContent = { Text(stringResource(R.string.shared_chat_with_media)) },
                        supportingContent = {
                            Text(stringResource(R.string.shared_chat_media_size, size.media.toLong(), formatBytes(size.mediaBytes.toLong())))
                        },
                        trailingContent = { CTSwitch(checked = ui.withMedia, onCheckedChange = null) },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        modifier = Modifier.toggleable(ui.withMedia, role = Role.Switch, onValueChange = actions.withMedia),
                    )
                }
            }
            TransferNote(stringResource(R.string.shared_chat_give_how))
            if (ui.notACode) TransferSaid(stringResource(R.string.shared_chat_failed_not_a_code))
            TransferPrimary(stringResource(R.string.shared_chat_scan), actions.scan)
        }
    }
}

@Composable
private fun GiveWaiting(waiting: HistoryTransferState.Waiting, actions: SharedChatActions) {
    TransferHeadline(stringResource(R.string.shared_chat_looking))
    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    if (waiting.long) TransferNote(stringResource(R.string.shared_chat_not_seen))
    TransferSecondary(stringResource(R.string.action_cancel), actions.cancel)
}

@Composable
private fun AwaitingAnswer(ui: SharedChatUiState, actions: SharedChatActions) {
    TransferHeadline(stringResource(R.string.shared_chat_awaiting_title))
    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    TransferSaid(stringResource(R.string.shared_chat_awaiting, ui.name))
    TransferSecondary(stringResource(R.string.action_cancel), actions.cancel)
}

@Composable
private fun TakeCode(ui: SharedChatUiState, long: Boolean) {
    val code = ui.code
    if (code == null) {
        if (ui.loaded) {
            TransferSaid(stringResource(R.string.history_failed_this_device_not_ready))
        } else {
            CircularProgressIndicator(color = CTColor.accent, modifier = Modifier.size(CTIcon.control))
        }
        return
    }
    TransferSaid(stringResource(R.string.shared_chat_take_intro, ui.name))
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        InviteQrImage(payload = code, size = inviteQrSize(maxWidth), contentDescription = stringResource(R.string.shared_chat_take_title))
    }
    TransferNote(stringResource(R.string.shared_chat_take_note))
    if (long) TransferNote(stringResource(R.string.shared_chat_not_seen))
}

@Composable
private fun Asked(ui: SharedChatUiState, asked: HistoryTransferState.Asked, actions: SharedChatActions) {
    TransferHeadline(stringResource(R.string.shared_chat_asked_title))
    TransferSaid(stringResource(R.string.shared_chat_asked_from, ui.name))
    TransferSaid(sizeText(asked.messages, asked.firstMs, asked.lastMs))
    if (asked.mediaBytes > 0) TransferSaid(stringResource(R.string.shared_chat_asked_media, formatBytes(asked.mediaBytes)))
    TransferNote(stringResource(R.string.shared_chat_asked_note))
    TransferPrimary(stringResource(R.string.shared_chat_take), onClick = { actions.answer(true) })
    TransferSecondary(stringResource(R.string.shared_chat_refuse), onClick = { actions.answer(false) })
}

@Composable
private fun Declined(actions: SharedChatActions) {
    TransferHeadline(stringResource(R.string.shared_chat_declined_title))
    TransferSaid(stringResource(R.string.shared_chat_declined))
    TransferPrimary(stringResource(R.string.history_done), actions.leave)
}

@Composable
private fun Given(sent: HistoryTransferState.Sent, actions: SharedChatActions) {
    TransferHeadline(stringResource(R.string.shared_chat_given_title))
    TransferSaid(stringResource(R.string.history_count_messages, sent.messages))
    if (sent.media > 0) TransferSaid(stringResource(R.string.history_count_media, sent.media))
    if (sent.mediaMissing > 0) TransferNote(stringResource(R.string.history_sent_media_missing, sent.mediaMissing))
    TransferPrimary(stringResource(R.string.history_done), actions.leave)
}

@Composable
private fun Taken(got: HistoryTransferState.Received, actions: SharedChatActions) {
    TransferHeadline(stringResource(R.string.shared_chat_taken_title))
    TransferSaid(stringResource(R.string.history_received_messages, got.messages))
    if (got.kept > 0) TransferSaid(stringResource(R.string.history_received_kept, got.kept))
    if (got.media > 0) TransferSaid(stringResource(R.string.history_count_media, got.media))
    if (got.mediaLeftOut > 0) TransferNote(stringResource(R.string.history_received_left_out, got.mediaLeftOut))
    TransferPrimary(stringResource(R.string.history_done), actions.leave)
}

@Composable
private fun Failed(ui: SharedChatUiState, failed: HistoryTransferState.Failed, actions: SharedChatActions) {
    TransferHeadline(stringResource(R.string.history_failed_title))
    TransferSaid(stringResource(SharedChatViewModel.textOf(failed.failure, ui.giving), ui.name))
    if (failed.partly) TransferSaid(stringResource(R.string.history_failed_partly))
    TransferPrimary(stringResource(R.string.history_try_again), actions.again)
}

/** How much, and from when to when: the same words for the one who gives and the one who takes. */
@Composable
private fun sizeText(messages: Long, firstMs: Long, lastMs: Long): String =
    stringResource(R.string.shared_chat_size, messages, dayOf(firstMs), dayOf(lastMs))

private const val PREVIEW_CODE = "konstruct://take-chat?id=0&fp=0&s=0"

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun SharedChatGivePreview() = SharedChatScreen(
    SharedChatUiState(
        giving = true, name = "Kim", loaded = true, withMedia = true,
        size = SharedChatSize(1_204uL, 1_760_000_000_000, 1_798_100_000_000, 37uL, 120_000_000uL),
    ),
    SharedChatActions(),
)

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun SharedChatAwaitingPreview() = SharedChatScreen(
    SharedChatUiState(giving = true, name = "Kim", transfer = HistoryTransferState.AwaitingAnswer),
    SharedChatActions(),
)

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun SharedChatCodePreview() = SharedChatScreen(
    SharedChatUiState(giving = false, name = "Kim", code = PREVIEW_CODE, transfer = HistoryTransferState.Waiting(sending = false, long = true)),
    SharedChatActions(),
)

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun SharedChatAskedPreview() = SharedChatScreen(
    SharedChatUiState(
        giving = false, name = "Kim",
        transfer = HistoryTransferState.Asked(1_204, 120_000_000, 1_760_000_000_000, 1_798_100_000_000),
    ),
    SharedChatActions(),
)

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun SharedChatFailedPreview() = SharedChatScreen(
    SharedChatUiState(
        giving = true, name = "Kim",
        transfer = HistoryTransferState.Failed(true, HistoryTransferFailure.NOT_THEIR_CODE, nearby = true),
    ),
    SharedChatActions(),
)
