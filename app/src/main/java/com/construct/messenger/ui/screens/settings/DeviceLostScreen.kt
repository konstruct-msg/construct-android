package com.construct.messenger.ui.screens.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.data.model.DevicePlatform
import com.construct.messenger.data.model.LinkedDevice
import com.construct.messenger.devicelink.AccountKeyState
import com.construct.messenger.ui.components.CTStatus
import com.construct.messenger.ui.components.CTStatusBadge
import com.construct.messenger.ui.screens.recovery.rememberHeldUnlock
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.DeviceConcern
import com.construct.messenger.viewmodel.DeviceLostUiState
import com.construct.messenger.viewmodel.DeviceLostViewModel
import com.construct.messenger.viewmodel.PhraseSource
import uniffi.construct_core.AccountKeyStanding

@Composable
fun DeviceLostRoute(
    onNavigateBack: () -> Unit,
    onSetUpPhrase: () -> Unit,
    viewModel: DeviceLostViewModel = hiltViewModel(),
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.load() }
    LaunchedEffect(ui.done) { if (ui.done) onNavigateBack() }
    val unlock = rememberHeldUnlock(
        reason = stringResource(R.string.device_lost_auth_reason),
        unlock = viewModel::unlock,
        onOpen = viewModel::submitHeld,
        onFailed = viewModel::unlockFailed,
        onLost = viewModel::heldLost,
    )
    DeviceLostScreen(
        ui = ui,
        onNavigateBack = onNavigateBack,
        onRetry = viewModel::load,
        onMark = viewModel::mark,
        onPhrase = viewModel::setPhrase,
        onSetUpPhrase = onSetUpPhrase,
        onSubmit = if (ui.source == PhraseSource.HELD) unlock else viewModel::submitTyped,
    )
}

/**
 * "Device lost or stolen": which devices are gone, and the recovery phrase. **Canon:** iOS
 * `DeviceLostView`.
 */
@Composable
private fun DeviceLostScreen(
    ui: DeviceLostUiState,
    onNavigateBack: () -> Unit = {},
    onRetry: () -> Unit = {},
    onMark: (LinkedDevice, Boolean) -> Unit = { _, _ -> },
    onPhrase: (String) -> Unit = {},
    onSetUpPhrase: () -> Unit = {},
    onSubmit: () -> Unit = {},
) {
    val others = ui.others
    val alone = ui.devices != null && others.isEmpty()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CTColor.settingsGround)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        SettingsBar(
            title = stringResource(if (alone) R.string.account_key_new else R.string.device_lost),
            onBack = onNavigateBack,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = CTLayout.edgePad),
        ) {
            when {
                ui.unavailable -> {
                    Note(R.string.restore_error_network)
                    SettingsOutlinedButton(
                        onClick = onRetry,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = CTSpace.l),
                        shape = OutlinedTextFieldDefaults.shape,
                    ) { Text(stringResource(R.string.retry)) }
                }
                ui.devices == null || ui.source == null ->
                    Box(Modifier.fillMaxWidth().padding(CTSpace.xxl), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = CTColor.accent)
                    }
                else -> {
                    Note(if (alone) R.string.account_key_new_note else R.string.device_lost_note)
                    if (others.isNotEmpty()) MissingDevices(ui, others, onMark)
                    Phrase(ui, onPhrase, onSetUpPhrase, onSubmit)
                }
            }
        }
    }
}

@Composable
private fun MissingDevices(ui: DeviceLostUiState, others: List<LinkedDevice>, onMark: (LinkedDevice, Boolean) -> Unit) {
    SettingsHeading(title = stringResource(R.string.device_lost_which))
    SettingsRows {
        others.forEachIndexed { index, device ->
            if (index > 0) SettingsDivider()
            val concern = ui.concern(device)
            val enabled = concern == null && !ui.working
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = ui.isGone(device),
                        enabled = enabled,
                        role = Role.Switch,
                        onValueChange = { onMark(device, it) },
                    )
                    .padding(horizontal = CTLayout.edgePad, vertical = CTSpace.s),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CTSpace.m),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(CTSpace.xs)) {
                    Text(device.label(), style = CTFont.body, color = CTColor.text)
                    // Two of a kind have one name: the id tells them apart, as in the list.
                    Text(device.shortId, style = CTFont.caption, color = CTColor.textDim)
                    concern?.let { Text(stringResource(it.whyItCannotStay), style = CTFont.secondary, color = CTColor.textDim) }
                }
                RowSwitch(checked = ui.isGone(device), enabled = enabled)
            }
        }
    }
}

@Composable
private fun Phrase(ui: DeviceLostUiState, onPhrase: (String) -> Unit, onSetUpPhrase: () -> Unit, onSubmit: () -> Unit) {
    if (ui.source == PhraseSource.NONE) {
        Note(R.string.device_lost_no_phrase)
        SettingsOutlinedButton(
            onClick = onSetUpPhrase,
            modifier = Modifier.fillMaxWidth().padding(horizontal = CTSpace.l),
            shape = OutlinedTextFieldDefaults.shape,
        ) { Text(stringResource(R.string.recovery_gate_setup_action)) }
        return
    }
    SettingsHeading(title = stringResource(R.string.recovery_gate_nav_title))
    if (ui.source == PhraseSource.HELD) Note(R.string.device_lost_held_note)
    Column(
        modifier = Modifier.padding(horizontal = CTSpace.l),
        verticalArrangement = Arrangement.spacedBy(CTSpace.m),
    ) {
        if (ui.source == PhraseSource.TYPED) {
            OutlinedTextField(
                value = ui.phrase,
                onValueChange = onPhrase,
                modifier = Modifier.fillMaxWidth(),
                enabled = !ui.working,
                placeholder = { Text(stringResource(R.string.recovery_confirm_placeholder)) },
                singleLine = true,
                // The phrase is the account: a password field, so the keyboard neither suggests the
                // words nor learns them into a dictionary it may sync.
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Password,
                ),
            )
        }
        ui.error?.let {
            Row(horizontalArrangement = Arrangement.spacedBy(CTSpace.s)) {
                CTStatusBadge(status = CTStatus.ERROR)
                Text(stringResource(it), style = CTFont.secondary, color = CTColor.danger)
            }
        }
        val scheme = MaterialTheme.colorScheme
        Button(
            onClick = onSubmit,
            modifier = Modifier.fillMaxWidth(),
            enabled = ui.canSubmit,
            shape = OutlinedTextFieldDefaults.shape,
            colors = if (ui.takesDevicesOff) {
                ButtonDefaults.buttonColors(containerColor = scheme.error, contentColor = scheme.onError)
            } else {
                ButtonDefaults.buttonColors()
            },
        ) {
            if (ui.working) {
                CircularProgressIndicator(color = CTColor.textDim, modifier = Modifier.size(CTIcon.row))
            } else {
                Text(stringResource(if (ui.takesDevicesOff) R.string.device_lost_action else R.string.account_key_change))
            }
        }
    }
}

@Composable
private fun Note(@StringRes text: Int) {
    Text(
        stringResource(text),
        style = CTFont.body,
        color = CTColor.textDim,
        modifier = Modifier.padding(horizontal = CTLayout.edgePad * 2, vertical = CTSpace.m),
    )
}

@get:StringRes
private val DeviceConcern.whyItCannotStay: Int
    get() = when (this) {
        DeviceConcern.UNVERIFIED -> R.string.device_lost_unverified
        DeviceConcern.OUTDATED -> R.string.device_lost_outdated
    }

@Preview(heightDp = 800, widthDp = 360)
@Composable
private fun DeviceLostScreenPreview() {
    DeviceLostScreen(
        DeviceLostUiState(
            devices = listOf(
                LinkedDevice("0d84b416-aaaa", "Pixel", DevicePlatform.ANDROID, 1_758_000_000, isCurrent = true, isPrimary = false),
                LinkedDevice("f1a3d746-bbbb", "iPhone", DevicePlatform.IOS, 1_757_000_000, isCurrent = false, isPrimary = true),
                LinkedDevice("38e653ec-cccc", null, null, 1_756_000_000, isCurrent = false, isPrimary = false),
            ),
            accountKey = AccountKeyState(AccountKeyStanding.HELD, unknown = setOf("38e653ec-cccc")),
            source = PhraseSource.TYPED,
            error = R.string.recovery_confirm_other_account,
            phrase = "twelve words",
        ),
    )
}

@Preview(heightDp = 500, widthDp = 360)
@Composable
private fun NewAccountKeyPreview() {
    DeviceLostScreen(
        DeviceLostUiState(
            devices = listOf(
                LinkedDevice("0d84b416-aaaa", "Pixel", DevicePlatform.ANDROID, 1_758_000_000, isCurrent = true, isPrimary = true),
            ),
            source = PhraseSource.HELD,
        ),
    )
}
