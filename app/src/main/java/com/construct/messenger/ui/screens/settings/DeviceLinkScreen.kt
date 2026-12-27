package com.construct.messenger.ui.screens.settings

import com.construct.messenger.BuildConfig
import android.Manifest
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.devicelink.isDeviceLinkText
import com.construct.messenger.ui.components.CTConfirmDialog
import com.construct.messenger.ui.components.InviteQrImage
import com.construct.messenger.ui.components.inviteQrSize
import com.construct.messenger.ui.screens.invite.ScannerViewport
import com.construct.messenger.ui.screens.invite.hasCameraPermission
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.DeviceLinkViewModel

/**
 * Link a new device to this account. Two ways, as iOS: show a QR the new device scans (flow A), or scan the
 * QR the new device shows (flow B). **Canon:** iOS `DeviceLinkQRSheet` / `DeviceLinkActions`.
 */
@Composable
fun DeviceLinkRoute(
    onNavigateBack: () -> Unit,
    onSendHistory: (deviceId: String) -> Unit,
    viewModel: DeviceLinkViewModel = hiltViewModel(),
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var granted by remember { mutableStateOf(context.hasCameraPermission()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
        if (ok) viewModel.startScan()
    }

    ui.pending?.let { request ->
        CTConfirmDialog(
            title = stringResource(R.string.device_link_approve_title),
            message = stringResource(R.string.device_link_approve_message, request.name),
            confirmLabel = stringResource(R.string.device_link_approve),
            dismissLabel = stringResource(R.string.action_cancel),
            onConfirm = viewModel::approve,
            onDismiss = viewModel::dismissPending,
        )
    }
    ui.error?.let { message ->
        CTConfirmDialog(
            title = stringResource(R.string.error),
            message = stringResource(message),
            confirmLabel = stringResource(R.string.ok),
            dismissLabel = null,
            onConfirm = viewModel::dismissError,
            onDismiss = viewModel::dismissError,
        )
    }

    if (ui.scanning && granted) {
        Box(Modifier.fillMaxSize().background(CTColor.mediaGround)) {
            ScannerViewport(
                onNotAnInvite = {},
                onInvite = viewModel::onScanned,
                recognise = { text, _ -> text.trim().takeIf(::isDeviceLinkText) },
            )
            OutlinedButton(
                onClick = viewModel::stopScan,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(CTSpace.xl),
            ) { Text(stringResource(R.string.action_cancel), color = CTColor.onMedia) }
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CTColor.settingsGround)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        SettingsBar(title = stringResource(R.string.device_link_title), onBack = onNavigateBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(CTLayout.edgePad),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CTSpace.l),
        ) {
            Text(stringResource(R.string.device_link_note), style = CTFont.caption, color = CTColor.textDim, textAlign = TextAlign.Center)
            ui.offerQr?.let { qr ->
                BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    InviteQrImage(payload = qr, size = inviteQrSize(maxWidth), contentDescription = stringResource(R.string.device_link_show_qr))
                }
                Text(stringResource(R.string.device_link_show_qr_hint), style = CTFont.body, color = CTColor.textDim, textAlign = TextAlign.Center)
                CopyLinkButton(qr)
            }
            ui.confirmed?.let { deviceId ->
                Text(stringResource(R.string.device_link_confirmed), style = CTFont.body, color = CTColor.text, textAlign = TextAlign.Center)
                SettingsOutlinedButton(onClick = { onSendHistory(deviceId) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.history_send_after_link))
                }
            }
            ui.approved?.let { name ->
                Text(stringResource(R.string.device_link_approved_fmt, name), style = CTFont.body, color = CTColor.text, textAlign = TextAlign.Center)
            }
            if (ui.busy) {
                CircularProgressIndicator(color = CTColor.accent, modifier = Modifier.size(CTIcon.control))
            }
            Button(onClick = viewModel::showOffer, enabled = !ui.busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.device_link_show_qr))
            }
            SettingsOutlinedButton(
                onClick = { if (granted) viewModel.startScan() else launcher.launch(Manifest.permission.CAMERA) },
                enabled = !ui.busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.device_link_scan_qr))
            }
            PasteLinkButton(enabled = !ui.busy, onPasted = viewModel::onScanned)
        }
    }
}

/**
 * Debug only: the link code carries the link secret, and on a phone the clipboard is open to other
 * apps and to the keyboard. iOS has no copy either; its scanner does take a pasted link.
 */
private val LINK_OVER_CLIPBOARD = BuildConfig.DEBUG

/**
 * The QR's text to the clipboard. For a device with no camera to point — an emulator, whose
 * clipboard is the host's, or the iOS simulator — where the code goes over by copy and paste.
 */
@Composable
internal fun CopyLinkButton(link: String) {
    if (!LINK_OVER_CLIPBOARD) return
    val clipboard = LocalClipboardManager.current
    TextButton(onClick = { clipboard.setText(AnnotatedString(link)) }) { Text(stringResource(R.string.device_link_copy)) }
}

/** The clipboard's text, taken as if scanned — the same parse, the same refusal of anything else. */
@Composable
internal fun PasteLinkButton(enabled: Boolean, onPasted: (String) -> Unit) {
    if (!LINK_OVER_CLIPBOARD) return
    val clipboard = LocalClipboardManager.current
    TextButton(onClick = { onPasted(clipboard.getText()?.text.orEmpty()) }, enabled = enabled) {
        Text(stringResource(R.string.device_link_paste))
    }
}
