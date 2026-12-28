package com.construct.messenger.ui.screens.settings

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MarkChatRead
import androidx.compose.material.icons.filled.PendingActions
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.data.repository.AppLockState
import com.construct.messenger.data.repository.LockDelay
import com.construct.messenger.data.repository.Lockdown
import com.construct.messenger.recovery.HeldPhrase
import com.construct.messenger.recovery.RecoveryStatus
import com.construct.messenger.recovery.upgradeNeeded
import com.construct.messenger.security.KtTally
import com.construct.messenger.ui.components.CTConfirmDialog
import com.construct.messenger.ui.components.CTSettingsRow
import com.construct.messenger.ui.components.CTStatus
import com.construct.messenger.ui.components.CTStatusBadge
import com.construct.messenger.ui.components.DialogButton
import com.construct.messenger.ui.screens.security.PinFlow
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.AppLockViewModel
import com.construct.messenger.viewmodel.SecurityUiState
import com.construct.messenger.viewmodel.SecurityViewModel
import java.util.Date

@Composable
fun SecurityScreen(
    onNavigateBack: () -> Unit,
    onRecovery: () -> Unit,
    onIssuedInvites: () -> Unit,
    onPin: (PinFlow) -> Unit,
    viewModel: SecurityViewModel = hiltViewModel(),
    lockViewModel: AppLockViewModel = hiltViewModel(),
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    val lock by lockViewModel.lock.collectAsStateWithLifecycle()
    var pickDelay by remember { mutableStateOf(false) }
    if (pickDelay) {
        LockDelayDialog(
            current = lock.lockDelay,
            onPick = { pickDelay = false; lockViewModel.setLockDelay(it) },
            onDismiss = { pickDelay = false },
        )
    }
    // On every entry: the phrase may have just been set up on the screen this returns from.
    LaunchedEffect(Unit) { viewModel.refreshRecovery() }
    var confirmEnable by remember { mutableStateOf(false) }
    if (confirmEnable) {
        CTConfirmDialog(
            title = stringResource(R.string.searchable_confirm_title),
            message = stringResource(R.string.searchable_confirm_message),
            confirmLabel = stringResource(R.string.searchable_confirm_action),
            dismissLabel = stringResource(R.string.action_cancel),
            onConfirm = {
                confirmEnable = false
                viewModel.setDiscoverable(true)
            },
            onDismiss = { confirmEnable = false },
        )
    }
    SecurityContent(
        ui = ui,
        lock = lock,
        onPin = onPin,
        onBiometric = lockViewModel::setBiometricEnabled,
        onLockDelay = { pickDelay = true },
        onNavigateBack = onNavigateBack,
        onRecovery = onRecovery,
        onLockdown = viewModel::setLockdown,
        onIssuedInvites = onIssuedInvites,
        // On is asked about first; off is not — being harder to find needs no warning.
        onDiscoverable = { enabled -> if (enabled) confirmEnable = true else viewModel.setDiscoverable(false) },
        onDeliveryReceipts = viewModel::setSendsDeliveryReceipts,
    )
}

/**
 * Security.
 *
 * **Canon:** iOS `SecurityView` — one flat list, blocks divided by a separator, each with its
 * hint beneath. Order (owner, 2026-10-27): recovery phrase, PIN (biometrics, lock delay, off),
 * Lockdown, issued invites, key transparency (no section title), discovery, delivery receipts.
 * Sender anonymity is not shown: it is always on and has no switch. Not ported: the duress PIN (a
 * separate step — it erases the account).
 */
@Composable
internal fun SecurityContent(
    ui: SecurityUiState,
    lock: AppLockState,
    onPin: (PinFlow) -> Unit,
    onBiometric: (Boolean) -> Unit,
    onLockDelay: () -> Unit,
    onNavigateBack: () -> Unit,
    onRecovery: () -> Unit,
    onLockdown: (Boolean) -> Unit,
    onIssuedInvites: () -> Unit,
    onDiscoverable: (Boolean) -> Unit,
    onDeliveryReceipts: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CTColor.settingsGround)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        SettingsBar(
            title = stringResource(R.string.security_title),
            onBack = onNavigateBack,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
        ) {
            // iOS: a card per group, its hint under it.
            SettingsRows(Modifier.padding(top = CTSpace.l)) {
                RecoveryRow(recovery = ui.recovery, held = ui.recoveryHeld, onClick = onRecovery)
            }
            Hint(stringResource(R.string.security_recovery_hint))

            SettingsRows { PinBlock(lock = lock, onPin = onPin, onBiometric = onBiometric, onLockDelay = onLockDelay) }
            Spacer(Modifier.height(CTLayout.chromeGap))

            SettingsRows { LockdownRow(lockdown = ui.lockdown, onChange = onLockdown) }
            Hint(stringResource(R.string.security_lockdown_hint))

            SettingsRows {
                CTSettingsRow(
                    label = stringResource(R.string.issued_invites_title),
                    icon = Icons.Default.PendingActions,
                    disclosure = true,
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onIssuedInvites),
                )
                SettingsDivider()
                KtSection(ui.kt)
            }

            SettingsHeading(stringResource(R.string.security_section_discovery))
            SettingsRows { DiscoveryRow(ui = ui, onChange = onDiscoverable) }
            Hint(
                text = when {
                    ui.failed -> stringResource(R.string.searchable_failed)
                    ui.hasUsername -> stringResource(R.string.searchable_toggle_footer)
                    else -> stringResource(R.string.searchable_no_username_hint)
                },
                color = if (ui.failed) CTColor.danger else CTColor.textDim,
            )

            SettingsRows {
                SecurityRow(
                    modifier = Modifier.toggleable(ui.sendsDeliveryReceipts, role = Role.Switch, onValueChange = onDeliveryReceipts),
                    vertical = CTLayout.chromeGap,
                ) {
                    RowIcon(Icons.Default.MarkChatRead, if (ui.sendsDeliveryReceipts) CTColor.accent else CTColor.textDim)
                    Text(
                        text = stringResource(R.string.delivery_receipts_toggle_title),
                        style = CTFont.body,
                        color = CTColor.text,
                        modifier = Modifier.weight(1f),
                    )
                    RowSwitch(checked = ui.sendsDeliveryReceipts)
                }
            }
            Hint(stringResource(R.string.delivery_receipts_toggle_footer))
        }
    }
}

@Composable
private fun PinBlock(
    lock: AppLockState,
    onPin: (PinFlow) -> Unit,
    onBiometric: (Boolean) -> Unit,
    onLockDelay: () -> Unit,
) {
    SecurityRow(modifier = Modifier.clickable { onPin(if (lock.pinEnabled) PinFlow.CHANGE else PinFlow.CREATE) }) {
        Text(
            text = stringResource(if (lock.pinEnabled) R.string.pin_change else R.string.pin_enable),
            style = CTFont.body,
            color = CTColor.text,
            modifier = Modifier.weight(1f),
        )
        Chevron()
    }
    if (!lock.pinEnabled) return
    SettingsDivider()
    SecurityRow(
        modifier = Modifier.toggleable(
            lock.biometricEnabled,
            enabled = lock.biometricAvailable,
            role = Role.Switch,
            onValueChange = onBiometric,
        ),
        vertical = CTLayout.chromeGap,
    ) {
        RowIcon(Icons.Default.Fingerprint, if (lock.biometricEnabled) CTColor.accent else CTColor.textDim)
        Text(
            text = stringResource(R.string.security_use_biometric),
            style = CTFont.body,
            color = if (lock.biometricAvailable) CTColor.text else CTColor.textDim,
            modifier = Modifier.weight(1f),
        )
        RowSwitch(checked = lock.biometricEnabled, enabled = lock.biometricAvailable)
    }
    SettingsDivider()
    SecurityRow(modifier = Modifier.clickable(onClick = onLockDelay)) {
        RowIcon(Icons.Default.Timer, CTColor.text)
        Text(
            text = stringResource(R.string.lock_delay),
            style = CTFont.body,
            color = CTColor.text,
            modifier = Modifier.weight(1f),
        )
        Text(text = stringResource(lock.lockDelay.label), style = CTFont.secondary, color = CTColor.textDim)
        Chevron()
    }
    SettingsDivider()
    SecurityRow(modifier = Modifier.clickable { onPin(PinFlow.DISABLE) }) {
        RowIcon(Icons.Default.Cancel, CTColor.danger)
        Text(text = stringResource(R.string.pin_disable), style = CTFont.body, color = CTColor.danger)
    }
}

/** iOS `confirmationDialog` for the lock delay: the choices, the current one checked. */
@Composable
private fun LockDelayDialog(current: LockDelay, onPick: (LockDelay) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.lock_delay)) },
        text = {
            Column {
                LockDelay.entries.forEach { delay ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(delay) }
                            .padding(vertical = CTSpace.m),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(delay.label),
                            style = CTFont.ui(14),
                            color = CTColor.text,
                            modifier = Modifier.weight(1f),
                        )
                        if (delay == current) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = CTColor.accent, modifier = Modifier.size(CTIcon.nav))
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { DialogButton(stringResource(R.string.action_cancel), onDismiss) },
    )
}

private val LockDelay.label: Int
    get() = when (this) {
        LockDelay.IMMEDIATE -> R.string.lock_delay_immediate
        LockDelay.THIRTY_SECONDS -> R.string.lock_delay_30s
        LockDelay.ONE_MINUTE -> R.string.lock_delay_1m
        LockDelay.FIVE_MINUTES -> R.string.lock_delay_5m
        LockDelay.TEN_MINUTES -> R.string.lock_delay_10m
    }

@Composable
private fun RecoveryRow(recovery: RecoveryStatus?, held: HeldPhrase, onClick: () -> Unit) {
    SecurityRow(modifier = Modifier.clickable(onClick = onClick)) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = stringResource(R.string.security_recovery_title), style = CTFont.body, color = CTColor.text)
            when {
                // iOS, in this order: the phrase lost, a silent key not yet copied, then the
                // upgrade — each instead of the fingerprint.
                held == HeldPhrase.LOST -> Text(
                    text = stringResource(R.string.recovery_backup_lost),
                    style = CTFont.caption,
                    color = CTColor.danger,
                )
                held == HeldPhrase.HELD -> Text(
                    text = stringResource(R.string.recovery_backup_pending),
                    style = CTFont.caption,
                    color = CTColor.warning,
                )
                // iOS: a key still Ed25519 only asks for the phrase once, instead of its fingerprint.
                upgradeNeeded(recovery, held) -> Text(
                    text = stringResource(R.string.recovery_upgrade_needed),
                    style = CTFont.caption,
                    color = CTColor.warning,
                )
                recovery?.isSetup == true && recovery.fingerprint != null -> Text(
                    text = recovery.fingerprint,
                    style = CTFont.caption,
                    color = CTColor.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                recovery?.isSetup == false -> Text(
                    text = stringResource(R.string.security_recovery_not_set_up),
                    style = CTFont.caption,
                    color = CTColor.warning,
                )
            }
        }
        Chevron()
    }
}

@Composable
private fun LockdownRow(lockdown: Lockdown, onChange: (Boolean) -> Unit) {
    val context = LocalContext.current
    SecurityRow(
        modifier = Modifier.toggleable(lockdown.isActive, role = Role.Switch, onValueChange = onChange),
        vertical = CTLayout.chromeGap,
    ) {
        RowIcon(
            if (lockdown.isActive) Icons.Default.LockOpen else Icons.Default.Lock,
            if (lockdown.isActive) CTColor.warning else CTColor.textDim,
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = stringResource(R.string.security_lockdown_title), style = CTFont.body, color = CTColor.text)
            lockdown.activatedAt?.let { since ->
                val date = Date(since)
                val formatted = DateFormat.getMediumDateFormat(context).format(date) + " " +
                    DateFormat.getTimeFormat(context).format(date)
                Text(
                    text = stringResource(R.string.security_lockdown_since, formatted),
                    style = CTFont.caption,
                    color = CTColor.warning,
                )
            }
        }
        RowSwitch(checked = lockdown.isActive)
    }
}

@Composable
private fun DiscoveryRow(ui: SecurityUiState, onChange: (Boolean) -> Unit) {
    // Switching off stays possible without an alias; switching on does not.
    val changeable = !ui.busy && (ui.hasUsername || ui.discoverable)
    SecurityRow(
        modifier = Modifier.toggleable(ui.discoverable, enabled = changeable, role = Role.Switch, onValueChange = onChange),
        vertical = CTLayout.chromeGap,
    ) {
        RowIcon(
            if (ui.discoverable) Icons.Default.Visibility else Icons.Default.VisibilityOff,
            if (ui.discoverable) CTColor.accent else CTColor.textDim,
        )
        Text(
            text = stringResource(R.string.searchable_toggle_title),
            style = CTFont.body,
            color = if (ui.hasUsername) CTColor.text else CTColor.textDim,
            modifier = Modifier.weight(1f),
        )
        if (ui.busy) {
            CircularProgressIndicator(
                color = CTColor.accent,
                strokeWidth = 2.dp,
                modifier = Modifier
                    .padding(CTSpace.m)
                    .size(CTIcon.nav),
            )
        } else {
            RowSwitch(checked = ui.discoverable, enabled = changeable)
        }
    }
}

/** iOS `securityRowInsets`: edgePad horizontally, [vertical] (edgePad, or chromeGap for a switch). */
@Composable
private fun SecurityRow(
    modifier: Modifier = Modifier,
    vertical: Dp = CTLayout.edgePad,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = CTLayout.edgePad, vertical = vertical),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CTLayout.chromeGap),
        content = content,
    )
}

/** iOS `CTRowIcon(sf:)`: a 16pt symbol, which draws a little larger than its point size. */
@Composable
private fun RowIcon(icon: ImageVector, tint: Color) {
    Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(CTIcon.nav))
}

@Composable
private fun Chevron() {
    Icon(
        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
        contentDescription = null,
        tint = CTColor.textDim,
        modifier = Modifier.size(CTIcon.row),
    )
}

/**
 * The switch of a row that is itself the control (`Modifier.toggleable`): the whole row takes the
 * tap, and a screen reader says the row's words with the state. A switch with its own handler is
 * read as "on, switch" and nothing else. Keeps the room Material gives a switch one can touch.
 */
@Composable
internal fun RowSwitch(checked: Boolean, enabled: Boolean = true) {
    CTSwitch(checked, enabled, Modifier.minimumInteractiveComponentSize())
}

@Composable
internal fun CTSwitch(checked: Boolean, enabled: Boolean = true, modifier: Modifier = Modifier) {
    Switch(
        checked = checked,
        onCheckedChange = null,
        modifier = modifier,
        enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = CTColor.bg,
            checkedTrackColor = CTColor.accent,
            uncheckedThumbColor = CTColor.textDim,
            uncheckedTrackColor = CTColor.outMsgBg,
            uncheckedBorderColor = CTColor.textDim, // `outline`: a control's edge owes 3:1
        ),
    )
}

/** iOS `securityHintText`: caption, edgePad sides, 6 above (2 when compact), chromeGap below. */
@Composable
private fun Hint(text: String, color: Color = CTColor.textDim, top: Dp = 6.dp) {
    Text(
        text = text,
        style = CTFont.caption,
        color = color,
        modifier = Modifier
            .fillMaxWidth()
            // Under a card: the Notifications footer's inset.
            .padding(horizontal = CTLayout.edgePad * 2)
            .padding(top = top, bottom = CTLayout.chromeGap),
    )
}

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 800, widthDp = 360)
@Composable
private fun SecurityContentPreview() {
    SecurityContent(
        lock = AppLockState(pinEnabled = true, biometricAvailable = true),
        onPin = {},
        onBiometric = {},
        onLockDelay = {},
        ui = SecurityUiState(
            hasUsername = true,
            recovery = RecoveryStatus(isSetup = true, fingerprint = "a1b2 c3d4 e5f6 0718 9a0b", isHybrid = true),
            lockdown = Lockdown(activatedAt = 1_759_100_000_000),
        ),
        onNavigateBack = {},
        onRecovery = {},
        onLockdown = {},
        onIssuedInvites = {},
        onDiscoverable = {},
        onDeliveryReceipts = {},
    )
}

/**
 * What the key server's proofs said, over every contact's bundle this device fetched.
 * **Canon:** iOS `KTStatusSection` — red after a failure until three verifications in a row.
 */
@Composable
private fun KtSection(kt: KtTally) {
    val (status, label, tint) = when {
        kt.failures > 0 -> Triple(CTStatus.WARNING, stringResource(R.string.kt_warning), CTColor.danger)
        kt.verified > 0 -> Triple(CTStatus.OK, stringResource(R.string.kt_verified), CTColor.accent)
        else -> Triple(CTStatus.UNKNOWN, stringResource(R.string.kt_no_data), CTColor.textDim)
    }
    SecurityRow(vertical = CTLayout.chromeGap) {
        RowIcon(Icons.Default.Tag, tint)
        Text(
            text = stringResource(R.string.kt_status),
            style = CTFont.body,
            color = CTColor.text,
            modifier = Modifier.weight(1f),
        )
        CTStatusBadge(status = status, size = 12.dp)
        Text(text = label, style = CTFont.caption, color = tint, modifier = Modifier.padding(start = 6.dp))
    }
    val failedAt = kt.lastFailedAtMs
    if (kt.failures > 0 && failedAt != null) {
        val ago = android.text.format.DateUtils.getRelativeTimeSpanString(failedAt).toString()
        Hint(stringResource(R.string.kt_last_failure_at, ago), color = CTColor.danger.copy(alpha = 0.8f))
    }
}
