package com.construct.messenger.ui.screens.recovery

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.recovery.PhraseAccount
import com.construct.messenger.recovery.RecoveryPhraseFile
import com.construct.messenger.recovery.RecoveryPhraseVault
import com.construct.messenger.recovery.RecoveryStage
import com.construct.messenger.recovery.RecoveryUiState
import com.construct.messenger.recovery.RecoveryViewModel
import com.construct.messenger.ui.components.CTNavBar
import com.construct.messenger.ui.screens.settings.SettingsOutlinedButton
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.ui.theme.CornerRadius
import javax.crypto.Cipher

/**
 * Shows [content] once this device knows the account's address, the recovery gate until then.
 *
 * Wraps the surfaces that make or take a contact invite — the own QR and the scanner — and
 * nothing else. **Canon:** iOS `RecoveryGated`; decision `invite-carries-the-account-address.md`.
 */
@Composable
fun RecoveryGated(
    onBack: () -> Unit,
    viewModel: RecoveryViewModel = hiltViewModel(),
    content: @Composable () -> Unit,
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    if (ui.stage == RecoveryStage.Ready) {
        content()
    } else {
        RecoveryGateScreen(
            ui = ui,
            viewModel = viewModel,
            dismissLabel = stringResource(R.string.action_cancel),
            onDismiss = onBack,
        )
    }
}

/**
 * Right after the first orientation. The key is made without a screen
 * ([RecoveryViewModel.provisionFirst]); the setup shows only when it could not be — no screen
 * lock, or the account has a key this device has not seen. [onDone] runs when that is settled or
 * the user chose "later" — registration itself stays one step.
 */
@Composable
fun RecoveryPromptScreen(
    onDone: () -> Unit,
    viewModel: RecoveryViewModel = hiltViewModel(),
) {
    remember(viewModel) { viewModel.provisionFirst() }
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(ui.stage) {
        if (ui.stage == RecoveryStage.Ready) onDone()
    }
    if (ui.stage != RecoveryStage.Ready) {
        RecoveryGateScreen(
            ui = ui,
            viewModel = viewModel,
            dismissLabel = stringResource(R.string.recovery_gate_later),
            onDismiss = onDone,
        )
    }
}

/**
 * The Settings entry: the copy of a silently made key when one waits on this device (unlock →
 * words → pick three → the phrase leaves the device), the gate's own flow otherwise. [onDone] runs
 * when there is nothing left to do. **Canon:** iOS `RecoverySetupView` (`create` / `backupHeld`).
 */
@Composable
fun RecoverySetupScreen(
    onDone: () -> Unit,
    viewModel: RecoveryViewModel = hiltViewModel(),
) {
    remember(viewModel) { viewModel.prepareSetup() }
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(ui.stage) {
        if (ui.stage == RecoveryStage.Ready) onDone()
    }
    if (ui.stage != RecoveryStage.Ready) {
        RecoveryGateScreen(
            ui = ui,
            viewModel = viewModel,
            dismissLabel = stringResource(R.string.action_cancel),
            onDismiss = onDone,
        )
    }
}

@Composable
private fun RecoveryGateScreen(
    ui: RecoveryUiState,
    viewModel: RecoveryViewModel,
    dismissLabel: String,
    onDismiss: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CTColor.bg)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // iOS `RecoveryGateView`: no back arrow — "Cancel" (or "Later" after registration) on the
        // right, dim, and no rule under the bar.
        Box(modifier = Modifier.fillMaxWidth()) {
            CTNavBar(title = stringResource(R.string.recovery_gate_nav_title))
            Text(
                text = dismissLabel,
                style = CTFont.bodyEmphasis,
                color = CTColor.textDim,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = CTSpace.s)
                    .clip(RoundedCornerShape(CornerRadius.small))
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = CTSpace.s, vertical = CTSpace.s),
            )
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(CTLayout.edgePad),
            verticalArrangement = Arrangement.spacedBy(CTLayout.sectionGap),
        ) {
            val stage = ui.stage
            val backup = stage == RecoveryStage.BackupIntro ||
                (stage as? RecoveryStage.ShowWords)?.backup == true ||
                (stage as? RecoveryStage.FileSaved)?.backup == true ||
                (stage as? RecoveryStage.Quiz)?.backup == true
            Icon(
                imageVector = if (stage == RecoveryStage.BackupLost) Icons.Default.Warning else Icons.Default.Key,
                contentDescription = null,
                tint = if (stage == RecoveryStage.BackupLost) CTColor.danger else CTColor.accent,
                modifier = Modifier.size(CTIcon.navLg),
            )
            val (title, body) = when {
                stage == RecoveryStage.BackupLost -> R.string.recovery_backup_lost_title to R.string.recovery_backup_lost_body
                stage is RecoveryStage.AlreadySet -> R.string.recovery_set_title to R.string.recovery_set_body
                backup -> R.string.recovery_backup_intro_title to R.string.recovery_backup_intro_body
                ui.upgrade -> R.string.recovery_upgrade_title to R.string.recovery_upgrade_why
                else -> R.string.recovery_gate_title to R.string.recovery_gate_why
            }
            // Once the file is saved the screen has one thing to say, and says it itself.
            if (stage !is RecoveryStage.FileSaved) {
                Text(stringResource(title), style = CTFont.title, color = CTColor.text)
                Text(stringResource(body), style = CTFont.body, color = CTColor.textDim)
            }

            when (stage) {
                RecoveryStage.Loading, RecoveryStage.Working, RecoveryStage.Ready ->
                    CircularProgressIndicator(
                        color = CTColor.accent,
                        modifier = Modifier.align(Alignment.CenterHorizontally),
                    )
                RecoveryStage.Explain -> {
                    Text(stringResource(R.string.recovery_gate_setup_note), style = CTFont.secondary, color = CTColor.textDim)
                    Button(
                        shape = OutlinedTextFieldDefaults.shape,
                        onClick = viewModel::startSetup,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.recovery_gate_setup_action)) }
                }
                is RecoveryStage.ShowWords -> {
                    val pickPlace = rememberLauncherForActivityResult(
                        ActivityResultContracts.CreateDocument(RecoveryPhraseFile.MIME),
                    ) { place -> place?.let(viewModel::saveFile) }
                    WordsToCopy(
                        words = stage.words,
                        account = ui.account,
                        errorRes = ui.errorRes,
                        onWritten = viewModel::toQuiz,
                        onSaveFile = { pickPlace.launch(RecoveryPhraseFile.NAME) },
                    )
                }
                is RecoveryStage.FileSaved -> PhraseFileSaved(
                    errorRes = ui.errorRes,
                    onElsewhere = viewModel::confirmFileCopy,
                    onBack = viewModel::showWordsAgain,
                )
                is RecoveryStage.Quiz -> {
                    Text(stringResource(R.string.recovery_quiz_prompt), style = CTFont.body, color = CTColor.textDim)
                    stage.indices.forEach { i ->
                        WordChoice(
                            label = stringResource(R.string.recovery_quiz_word_n, i + 1),
                            options = stage.options[i].orEmpty(),
                            picked = ui.quizAnswers[i],
                            onPick = { viewModel.setQuizAnswer(i, it) },
                        )
                    }
                    ErrorLine(ui.errorRes)
                    Button(
                        shape = OutlinedTextFieldDefaults.shape,
                        onClick = viewModel::submitSetup,
                        enabled = stage.indices.all { ui.quizAnswers[it] != null },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.recovery_confirm_action)) }
                }
                RecoveryStage.BackupIntro -> {
                    val unlock = rememberHeldUnlock(
                        reason = stringResource(R.string.recovery_backup_auth_reason),
                        unlock = viewModel::unlock,
                        onOpen = viewModel::openHeld,
                        onFailed = viewModel::openFailed,
                        onLost = viewModel::heldLost,
                    )
                    ErrorLine(ui.errorRes)
                    Button(
                        shape = OutlinedTextFieldDefaults.shape,
                        onClick = unlock,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.recovery_backup_show)) }
                }
                RecoveryStage.BackupLost -> Unit
                is RecoveryStage.AlreadySet -> {
                    stage.fingerprint?.takeIf { it.isNotBlank() }?.let { fingerprint ->
                        Column(verticalArrangement = Arrangement.spacedBy(CTSpace.xs)) {
                            Text(stringResource(R.string.recovery_fingerprint), style = CTFont.caption, color = CTColor.textDim)
                            Text(fingerprint, style = CTFont.caption, color = CTColor.text)
                        }
                    }
                    Button(
                        shape = OutlinedTextFieldDefaults.shape,
                        onClick = onDismiss,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.done)) }
                }
                RecoveryStage.Unavailable -> {
                    Text(stringResource(R.string.restore_error_network), style = CTFont.secondary, color = CTColor.danger)
                    Button(
                        shape = OutlinedTextFieldDefaults.shape,
                        onClick = viewModel::retryStatus,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.retry)) }
                }
                RecoveryStage.Confirm -> {
                    Text(stringResource(R.string.recovery_gate_confirm_note), style = CTFont.secondary, color = CTColor.textDim)
                    OutlinedTextField(
                        value = ui.confirmPhrase,
                        onValueChange = viewModel::setConfirmPhrase,
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(stringResource(R.string.recovery_confirm_placeholder)) },
                        singleLine = true,
                        // The phrase is the account: a password field, so the keyboard neither
                        // suggests the words nor learns them into a dictionary it may sync.
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Password,
                        ),
                    )
                    ErrorLine(ui.errorRes)
                    Button(
                        shape = OutlinedTextFieldDefaults.shape,
                        onClick = viewModel::submitConfirm,
                        enabled = ui.confirmPhrase.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.recovery_confirm_action)) }
                }
            }
        }
    }
}

/** The words, whose account they open, and the two ways to copy them. */
@Composable
private fun ColumnScope.WordsToCopy(
    words: List<String>,
    account: PhraseAccount?,
    errorRes: Int?,
    onWritten: () -> Unit,
    onSaveFile: () -> Unit,
) {
    var asking by remember { mutableStateOf(false) }
    Text(stringResource(R.string.recovery_write_down), style = CTFont.headline, color = CTColor.text)
    WordGrid(words)
    Text(stringResource(R.string.recovery_never_share), style = CTFont.secondary, color = CTColor.danger)
    account?.let {
        Column(verticalArrangement = Arrangement.spacedBy(CTSpace.xs)) {
            Text(stringResource(R.string.recovery_account_opened), style = CTFont.secondary, color = CTColor.textDim)
            SelectionContainer { Text(it.identifier, style = CTFont.body, color = CTColor.text) }
        }
    }
    ErrorLine(errorRes)
    Button(
        shape = OutlinedTextFieldDefaults.shape,
        onClick = onWritten,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.recovery_words_written)) }
    SettingsOutlinedButton(
        shape = OutlinedTextFieldDefaults.shape,
        onClick = { asking = true },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.recovery_file_save)) }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(R.string.recovery_file_ask_title)) },
            text = { Text(stringResource(R.string.recovery_file_ask_body)) },
            confirmButton = {
                TextButton(onClick = {
                    asking = false
                    onSaveFile()
                }) { Text(stringResource(R.string.recovery_file_ask_action)) }
            },
            dismissButton = {
                TextButton(onClick = { asking = false }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
private fun ColumnScope.PhraseFileSaved(errorRes: Int?, onElsewhere: () -> Unit, onBack: () -> Unit) {
    Text(stringResource(R.string.recovery_file_saved_title), style = CTFont.title, color = CTColor.text)
    Text(stringResource(R.string.recovery_file_saved_body), style = CTFont.body, color = CTColor.textDim)
    ErrorLine(errorRes)
    Button(
        shape = OutlinedTextFieldDefaults.shape,
        onClick = onElsewhere,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.recovery_file_elsewhere)) }
    SettingsOutlinedButton(
        shape = OutlinedTextFieldDefaults.shape,
        onClick = onBack,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.recovery_file_again)) }
}

@Preview
@Composable
private fun WordsToCopyPreview() {
    Column(
        Modifier.background(CTColor.bg).padding(CTLayout.edgePad),
        verticalArrangement = Arrangement.spacedBy(CTLayout.sectionGap),
    ) {
        WordsToCopy(
            words = listOf(
                "abandon", "ability", "able", "about", "above", "absent",
                "absorb", "abstract", "absurd", "abuse", "access", "accident",
            ),
            account = PhraseAccount("0b9f3c1e-1111-4222-8333-444455556666", username = null),
            errorRes = R.string.recovery_file_on_this_phone,
            onWritten = {},
            onSaveFile = {},
        )
    }
}

@Preview
@Composable
private fun PhraseFileSavedPreview() {
    Column(
        Modifier.background(CTColor.bg).padding(CTLayout.edgePad),
        verticalArrangement = Arrangement.spacedBy(CTLayout.sectionGap),
    ) { PhraseFileSaved(errorRes = null, onElsewhere = {}, onBack = {}) }
}

@Composable
private fun WordGrid(words: List<String>) {
    Column(verticalArrangement = Arrangement.spacedBy(CTSpace.s)) {
        words.chunked(3).forEachIndexed { row, chunk ->
            Row(horizontalArrangement = Arrangement.spacedBy(CTSpace.s)) {
                chunk.forEachIndexed { col, word ->
                    Text(
                        text = "${row * 3 + col + 1}. $word",
                        style = CTFont.ui(14),
                        color = CTColor.text,
                        modifier = Modifier
                            .weight(1f)
                            .background(CTColor.bgMsg)
                            .padding(horizontal = CTSpace.s, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

/** One of the three checks: which of these is word N. Picking, not typing. */
@Composable
private fun WordChoice(label: String, options: List<String>, picked: String?, onPick: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(CTSpace.s)) {
        Text(label, style = CTFont.secondary, color = CTColor.textDim)
        options.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(CTSpace.s)) {
                pair.forEach { word ->
                    val chosen = word == picked
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(CornerRadius.small))
                            .background(CTColor.bgMsg)
                            .border(1.dp, if (chosen) CTColor.accent else CTColor.noise, RoundedCornerShape(CornerRadius.small))
                            .semantics { selected = chosen }
                            .clickable { onPick(word) }
                            .padding(horizontal = CTSpace.s, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(word, style = CTFont.body, color = CTColor.text, modifier = Modifier.weight(1f))
                        if (chosen) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = CTColor.accent, modifier = Modifier.size(CTIcon.row))
                        }
                    }
                }
                // An odd last row keeps its cell the width of the others.
                if (pair.size == 1) Box(Modifier.weight(1f))
            }
        }
    }
}

/**
 * Opens the held phrase after the person authenticates. API 30+: the system prompt with the key's
 * cipher as its `CryptoObject`, strong biometric or the device credential. API 26–29: the device
 * credential first, always — a key unlocked by time would otherwise open within seconds of the
 * phone being unlocked, with nobody asked.
 */
@Composable
internal fun rememberHeldUnlock(
    reason: String,
    unlock: () -> RecoveryPhraseVault.Unlock,
    onOpen: (Cipher) -> Unit,
    onFailed: () -> Unit,
    onLost: () -> Unit,
): () -> Unit {
    val context = LocalContext.current
    val credential = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
        when (val opens = unlock()) {
            is RecoveryPhraseVault.Unlock.Prompt -> onOpen(opens.cipher)
            RecoveryPhraseVault.Unlock.Lost -> onLost()
            RecoveryPhraseVault.Unlock.Credential -> onFailed()
        }
    }
    return remember(reason, context) {
        {
            val opens = unlock()
            when {
                opens == RecoveryPhraseVault.Unlock.Lost -> onLost()
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && opens is RecoveryPhraseVault.Unlock.Prompt -> {
                    val activity = context as? FragmentActivity
                    if (activity == null) {
                        onFailed()
                    } else {
                        BiometricPrompt(
                            activity,
                            ContextCompat.getMainExecutor(activity),
                            object : BiometricPrompt.AuthenticationCallback() {
                                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                                    result.cryptoObject?.cipher?.let(onOpen) ?: onFailed()
                                }
                            },
                        ).authenticate(
                            BiometricPrompt.PromptInfo.Builder()
                                .setTitle(reason)
                                .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
                                .build(),
                            BiometricPrompt.CryptoObject(opens.cipher),
                        )
                    }
                }
                else -> context.getSystemService(KeyguardManager::class.java)
                    ?.createConfirmDeviceCredentialIntent(reason, null)
                    ?.let(credential::launch)
                    ?: onFailed()
            }
        }
    }
}

@Composable
private fun ErrorLine(errorRes: Int?) {
    if (errorRes == null) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(CTSpace.s)) {
        Icon(Icons.Default.Warning, contentDescription = null, tint = CTColor.danger, modifier = Modifier.size(CTIcon.row))
        Text(stringResource(errorRes), style = CTFont.body, color = CTColor.danger)
    }
}
