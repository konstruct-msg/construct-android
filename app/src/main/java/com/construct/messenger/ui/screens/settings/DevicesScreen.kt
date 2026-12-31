package com.construct.messenger.ui.screens.settings

import android.Manifest
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DevicesOther
import androidx.compose.material.icons.filled.GppMaybe
import androidx.compose.material.icons.filled.PersonOff
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PhoneIphone
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.data.model.DevicePlatform
import com.construct.messenger.data.model.LinkedDevice
import com.construct.messenger.ui.components.CTConfirmDialog
import com.construct.messenger.ui.components.CTStatus
import com.construct.messenger.ui.components.CTStatusBadge
import com.construct.messenger.ui.screens.invite.hasCameraPermission
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.AccountEvent
import com.construct.messenger.viewmodel.DeviceConcern
import com.construct.messenger.viewmodel.DevicesUiState
import com.construct.messenger.viewmodel.DevicesViewModel
import java.util.Date

/** Which confirmation is open. */
private sealed interface DevicesConfirm {
    data class Revoke(val device: LinkedDevice) : DevicesConfirm
    data object SignOutThis : DevicesConfirm
    data object SignOutOthers : DevicesConfirm
}

@Composable
fun DevicesRoute(
    onNavigateBack: () -> Unit,
    onSignedOut: () -> Unit,
    onLinkDevice: () -> Unit,
    onSendHistory: () -> Unit,
    onReceiveHistory: () -> Unit,
    onShowCode: () -> Unit,
    onLost: () -> Unit,
    viewModel: DevicesViewModel = hiltViewModel(),
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) {
        viewModel.eventsFlow.collect { if (it is AccountEvent.SignedOut) onSignedOut() }
    }
    // Also on the way back from "device lost": the list is another by then.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.refresh() }
    val context = LocalContext.current
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) viewModel.startScan() }
    if (ui.scanning) {
        DeviceCodeScanner(onScanned = viewModel::onScanned, onCancel = viewModel::stopScan)
        return
    }
    var confirm by remember { mutableStateOf<DevicesConfirm?>(null) }
    confirm?.let { open ->
        val dismiss = { confirm = null }
        when (open) {
            is DevicesConfirm.Revoke -> CTConfirmDialog(
                title = stringResource(R.string.device_revoke_confirm_title),
                message = stringResource(R.string.device_revoke_confirm_message, open.device.label()),
                confirmLabel = stringResource(R.string.device_revoke),
                dismissLabel = stringResource(R.string.action_cancel),
                isDestructive = true,
                onConfirm = { dismiss(); viewModel.revoke(open.device) },
                onDismiss = dismiss,
            )
            // Everything on this device is erased: the undo window of deleting the identity.
            DevicesConfirm.SignOutThis -> SignOutSheet(
                signingOut = ui.signingOut,
                onSignOut = viewModel::signOut,
                onDismiss = dismiss,
            )
            DevicesConfirm.SignOutOthers -> CTConfirmDialog(
                title = stringResource(R.string.sign_out_other_devices),
                message = stringResource(R.string.sign_out_other_devices_message),
                confirmLabel = stringResource(R.string.sign_out_other_devices),
                dismissLabel = stringResource(R.string.action_cancel),
                isDestructive = true,
                onConfirm = { dismiss(); viewModel.revokeOthers() },
                onDismiss = dismiss,
            )
        }
    }
    if (ui.notSignedOut.isNotEmpty()) {
        CTConfirmDialog(
            title = stringResource(R.string.error),
            message = stringResource(R.string.sign_out_others_failed, ui.notSignedOut.joinToString(", ")),
            confirmLabel = stringResource(R.string.ok),
            dismissLabel = null,
            onConfirm = viewModel::dismissError,
            onDismiss = viewModel::dismissError,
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
    DevicesScreen(
        ui = ui,
        onNavigateBack = onNavigateBack,
        onConfirm = { confirm = it },
        onLinkDevice = onLinkDevice,
        onSendHistory = onSendHistory,
        onReceiveHistory = onReceiveHistory,
        onShowCode = onShowCode,
        onLost = onLost,
        onVerify = { if (context.hasCameraPermission()) viewModel.startScan() else camera.launch(Manifest.permission.CAMERA) },
    )
}

/**
 * The account's devices and the ways to end their sessions.
 *
 * **Canon:** iOS `DevicesView` — this device first, then the others, then session management.
 * Removing another device, one or all, is the primary device's only (the server refuses it from a
 * linked device); a linked device says so instead. Linking a new device is offered in every build, as on iOS;
 * the history goes between the devices from here, once there are two.
 */
@Composable
private fun DevicesScreen(
    ui: DevicesUiState,
    onNavigateBack: () -> Unit,
    onConfirm: (DevicesConfirm) -> Unit,
    onLinkDevice: () -> Unit = {},
    onSendHistory: () -> Unit = {},
    onReceiveHistory: () -> Unit = {},
    onShowCode: () -> Unit = {},
    onLost: () -> Unit = {},
    onVerify: () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CTColor.settingsGround)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        SettingsBar(
            title = stringResource(R.string.linked_devices),
            onBack = onNavigateBack,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = CTLayout.edgePad),
        ) {
            if (ui.loading && ui.devices.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(CTSpace.xxl), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = CTColor.accent, strokeWidth = 2.dp, modifier = Modifier.size(CTIcon.control))
                }
                return@Column
            }

            if (ui.accountKey?.isDisputed == true) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = CTLayout.edgePad * 2, vertical = CTSpace.s),
                    horizontalArrangement = Arrangement.spacedBy(CTSpace.s),
                ) {
                    CTStatusBadge(status = CTStatus.ERROR)
                    Text(stringResource(R.string.account_key_disputed), style = CTFont.secondary, color = CTColor.text)
                }
            }

            if (ui.accountKey?.needsWords == true) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = CTLayout.edgePad * 2, vertical = CTSpace.s),
                    horizontalArrangement = Arrangement.spacedBy(CTSpace.s),
                ) {
                    CTStatusBadge(status = CTStatus.WARNING)
                    Column {
                        Text(stringResource(R.string.account_key_needs_words), style = CTFont.secondary, color = CTColor.text)
                        TextButton(onClick = onLost, contentPadding = PaddingValues(0.dp)) {
                            Text(stringResource(R.string.account_key_enter_words))
                        }
                    }
                }
            }

            ui.current?.let { current ->
                SettingsHeading(title = stringResource(R.string.this_device))
                SettingsRows { DeviceRow(device = current, onRevoke = null) }
            }

            val others = ui.others
            if (others.isNotEmpty()) {
                SettingsHeading(title = stringResource(R.string.other_devices))
                SettingsRows {
                    others.forEachIndexed { index, device ->
                        if (index > 0) SettingsDivider()
                        DeviceRow(
                            device = device,
                            concern = DeviceConcern.of(device.id, ui.accountKey),
                            onVerify = onVerify,
                            // The server refuses to revoke the primary device, and refuses a linked
                            // device anything but itself; no control that can only fail.
                            onRevoke = if (!ui.removesOthers || device.isPrimary) null
                            else ({ onConfirm(DevicesConfirm.Revoke(device)) }),
                        )
                    }
                }
                DeviceConcern.among(others.map { it.id }, ui.accountKey).forEach { Hint(stringResource(it.hint)) }
                if (ui.removesOthers && others.size > 1) Hint(stringResource(R.string.other_devices_hint))
            }

            SettingsHeading(title = stringResource(R.string.device_link_title))
            // The cards' margin (SettingsRows), and Invite's shape.
            Column(modifier = Modifier.padding(horizontal = CTSpace.l)) {
                SettingsOutlinedButton(
                    onClick = onLinkDevice,
                    modifier = Modifier.fillMaxWidth(),
                    shape = OutlinedTextFieldDefaults.shape,
                ) {
                    Text(stringResource(R.string.device_link_title))
                }
            }

            if (others.isNotEmpty()) {
                SettingsHeading(title = stringResource(R.string.history_section))
                Column(
                    modifier = Modifier.padding(horizontal = CTSpace.l),
                    verticalArrangement = Arrangement.spacedBy(CTSpace.xs),
                ) {
                    SettingsOutlinedButton(onClick = onSendHistory, modifier = Modifier.fillMaxWidth(), shape = OutlinedTextFieldDefaults.shape) {
                        Text(stringResource(R.string.history_send_action))
                    }
                    SettingsOutlinedButton(onClick = onReceiveHistory, modifier = Modifier.fillMaxWidth(), shape = OutlinedTextFieldDefaults.shape) {
                        Text(stringResource(R.string.history_receive_action))
                    }
                    SettingsOutlinedButton(onClick = onShowCode, modifier = Modifier.fillMaxWidth(), shape = OutlinedTextFieldDefaults.shape) {
                        Text(stringResource(R.string.device_code_title))
                    }
                }
            }

            SettingsHeading(title = stringResource(R.string.session_management))
            // Each its own destructive button, not rows in a group (iOS: a card each).
            Column(
                modifier = Modifier.padding(horizontal = CTSpace.l),
                verticalArrangement = Arrangement.spacedBy(CTSpace.xs),
            ) {
                SignOutButton(
                    icon = Icons.AutoMirrored.Filled.Logout,
                    title = stringResource(R.string.sign_out_this_device),
                    onClick = { onConfirm(DevicesConfirm.SignOutThis) },
                )
                if (ui.removesOthers && others.isNotEmpty()) {
                    SignOutButton(
                        icon = Icons.Default.PersonOff,
                        title = stringResource(R.string.sign_out_other_devices),
                        onClick = { onConfirm(DevicesConfirm.SignOutOthers) },
                    )
                }
                if (others.isNotEmpty()) {
                    SignOutButton(icon = Icons.Default.GppMaybe, title = stringResource(R.string.device_lost), onClick = onLost)
                }
            }
            if (others.isNotEmpty()) Hint(stringResource(R.string.device_lost_hint))
            if (!ui.removesOthers && others.isNotEmpty()) Hint(stringResource(R.string.sign_out_others_primary_only))
        }
    }
}

@Composable
private fun DeviceRow(
    device: LinkedDevice,
    onRevoke: (() -> Unit)?,
    concern: DeviceConcern? = null,
    onVerify: () -> Unit = {},
) {
    val context = LocalContext.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = CTLayout.edgePad, vertical = CTSpace.m),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = device.platform.icon,
            contentDescription = null,
            tint = if (device.isCurrent) CTColor.accent else CTColor.textDim,
            modifier = Modifier.size(CTIcon.navLg),
        )
        Spacer(Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = device.label(), style = CTFont.ui(15, FontWeight.Bold), color = CTColor.text)
            // The id in the eight characters every log line prints: a name does not identify a
            // device, and relinking the same one yields rows with the same name.
            SelectionContainer {
                Text(
                    text = device.shortId,
                    style = CTFont.mono(11),
                    color = CTColor.textDim,
                )
            }
            if (device.isCurrent) {
                Text(text = "● " + stringResource(R.string.device_active_now), style = CTFont.secondary, color = CTColor.accent)
            } else if (device.createdAt > 0) {
                // The server keeps no last-seen (migration 013), so the date added is all there is.
                val added = DateFormat.getMediumDateFormat(context).format(Date(device.createdAt * 1000))
                Text(text = stringResource(R.string.device_added, added), style = CTFont.secondary, color = CTColor.textDim)
            }
            if (concern != null) {
                Text(text = stringResource(concern.label), style = CTFont.secondary, color = CTColor.warning)
            }
            if (concern == DeviceConcern.UNVERIFIED) {
                TextButton(onClick = onVerify, contentPadding = PaddingValues(0.dp)) { Text(stringResource(R.string.device_verify)) }
            }
        }
        if (onRevoke != null) {
            Icon(
                imageVector = Icons.Default.Cancel,
                contentDescription = stringResource(R.string.device_revoke),
                tint = CTColor.danger,
                modifier = Modifier
                    .size(CTIcon.control)
                    .clickable(onClick = onRevoke),
            )
        }
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text = text,
        style = CTFont.caption,
        color = CTColor.textDim,
        modifier = Modifier.padding(horizontal = CTLayout.edgePad * 2, vertical = CTSpace.s),
    )
}

@Composable
internal fun LinkedDevice.label(): String = name ?: stringResource(R.string.device_unnamed)

private val DevicePlatform?.icon: ImageVector
    get() = when (this) {
        DevicePlatform.IOS -> Icons.Default.PhoneIphone
        DevicePlatform.ANDROID -> Icons.Default.PhoneAndroid
        DevicePlatform.DESKTOP -> Icons.Default.Computer
        DevicePlatform.OTHER, null -> Icons.Default.DevicesOther
    }

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 800, widthDp = 360)
@Composable
private fun DevicesScreenPreview() {
    DevicesScreen(
        ui = DevicesUiState(
            devices = listOf(
                LinkedDevice("0d84b416-aaaa", "Pixel", DevicePlatform.ANDROID, 1_758_000_000, isCurrent = true, isPrimary = false),
                LinkedDevice("f1a3d746-bbbb", "iPhone", DevicePlatform.IOS, 1_757_000_000, isCurrent = false, isPrimary = true),
                LinkedDevice("38e653ec-cccc", null, null, 1_756_000_000, isCurrent = false, isPrimary = false),
            ),
        ),
        onNavigateBack = {},
        onConfirm = {},
    )
}

/**
 * A sign-out action: Material's outlined button in `error`, full width, with its icon — the
 * destructive variant Material has no named style for. Each asks for confirmation first.
 */
@Composable
private fun SignOutButton(icon: ImageVector, title: String, onClick: () -> Unit) {
    val error = MaterialTheme.colorScheme.error
    OutlinedButton(
        shape = OutlinedTextFieldDefaults.shape,
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = error),
        border = BorderStroke(ButtonDefaults.outlinedButtonBorder().width, error),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.size(ButtonDefaults.IconSpacing))
        Text(title)
    }
}
