package com.construct.messenger.ui.screens.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.ui.components.CTNavBar
import com.construct.messenger.ui.components.CTStatus
import com.construct.messenger.ui.components.CTStatusBadge
import com.construct.messenger.ui.components.ctBackground
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.DeviceSafetyNumber
import com.construct.messenger.viewmodel.SafetyCheck
import com.construct.messenger.viewmodel.SafetyNumberUiState
import com.construct.messenger.viewmodel.SafetyNumberViewModel
import com.construct.messenger.viewmodel.SafetyNumbers
import kotlinx.coroutines.delay

/** iOS `SafetyNumberView` insets: blocks 20 from the edges, 16 above and below. */
private val EDGE = 20.dp

/** An account's number is six groups of five digits, a device's twelve: each fills its rows. */
private const val ACCOUNT_COLUMNS = 3
private const val DEVICE_COLUMNS = 4

/**
 * Safety numbers with a contact. With a key on their account, two numbers: our account's and
 * theirs, and comparing them is what takes a new key of theirs. Without one, a block per device of
 * theirs; with several each is headed by that device's key fingerprint, where iOS prints its id —
 * the fingerprint is what the profile shows, so the two can be matched. Every number is the core's.
 * **Canon:** iOS `SafetyNumberView`.
 */
@Composable
fun SafetyNumberScreen(
    onNavigateBack: () -> Unit,
    viewModel: SafetyNumberViewModel = hiltViewModel(),
) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    SafetyNumberContent(ui, onNavigateBack, onMatch = viewModel::numbersMatch, onRetry = viewModel::load)
}

@Composable
private fun SafetyNumberContent(ui: SafetyNumberUiState, onNavigateBack: () -> Unit, onMatch: () -> Unit, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .ctBackground()
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        CTNavBar(title = stringResource(R.string.safety_numbers), showBack = true, onBack = onNavigateBack)
        Divider()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            when (val numbers = ui.numbers) {
                SafetyNumbers.Loading -> CircularProgressIndicator(
                    color = CTColor.accent,
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(CTSpace.xl),
                )
                is SafetyNumbers.Accounts -> {
                    AccountNumbers(numbers, ui, onMatch)
                    if (!ui.check.isMatched) IfTheyDiffer()
                }
                is SafetyNumbers.Devices -> {
                    if (!numbers.loaded) NotLoaded(ui.contactName, onRetry)
                    DeviceNumbers(numbers.devices, ui.contactName)
                    IfTheyDiffer()
                }
            }
        }
    }
}

@Composable
private fun AccountNumbers(numbers: SafetyNumbers.Accounts, ui: SafetyNumberUiState, onMatch: () -> Unit) {
    Instruction(stringResource(R.string.safety_numbers_instruction_key_fmt, ui.contactName))
    Heading(stringResource(R.string.safety_numbers_yours))
    if (numbers.own == null) Note(stringResource(R.string.safety_numbers_own_missing)) else NumberGrid(numbers.own, ACCOUNT_COLUMNS)
    Heading(stringResource(R.string.safety_numbers_theirs_fmt, ui.contactName))
    NumberGrid(numbers.theirs, ACCOUNT_COLUMNS)
    Column(
        modifier = Modifier.padding(horizontal = EDGE),
        verticalArrangement = Arrangement.spacedBy(CTSpace.m),
    ) {
        if (ui.check.isMatched) {
            val left = ui.check == SafetyCheck.MATCHED_DEVICE_LEFT
            Row(horizontalArrangement = Arrangement.spacedBy(CTSpace.s)) {
                CTStatusBadge(status = if (left) CTStatus.ERROR else CTStatus.OK)
                Text(
                    text = stringResource(
                        if (left) R.string.safety_numbers_checked_device_fmt else R.string.safety_numbers_checked_fmt,
                        ui.contactName,
                    ),
                    style = CTFont.body,
                    color = if (left) CTColor.danger else CTColor.text,
                )
            }
        } else {
            if (ui.check == SafetyCheck.FAILED) {
                Text(stringResource(R.string.safety_numbers_check_failed), style = CTFont.secondary, color = CTColor.danger)
            }
            Button(
                onClick = onMatch,
                modifier = Modifier.fillMaxWidth(),
                enabled = ui.check != SafetyCheck.WORKING,
                shape = OutlinedTextFieldDefaults.shape,
            ) { Text(stringResource(R.string.safety_numbers_match)) }
        }
    }
}

@Composable
private fun DeviceNumbers(devices: List<DeviceSafetyNumber>, contactName: String) {
    Instruction(stringResource(R.string.safety_numbers_instruction, contactName))
    Divider()
    if (devices.isEmpty()) {
        Unavailable()
        Divider()
    }
    devices.forEach { device ->
        DeviceBlock(device, showDevice = devices.size > 1)
        Divider(alpha = 0.4f)
    }
}

@Composable
private fun Instruction(text: String) {
    Column(
        modifier = Modifier.padding(horizontal = EDGE, vertical = CTSpace.l),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Tracked("> ${stringResource(R.string.safety_numbers_verify_title).uppercase()}", CTFont.ui(12, FontWeight.Bold), CTColor.accent)
        Text(text = text, style = CTFont.body.copy(lineHeight = 21.sp), color = CTColor.textDim)
    }
}

@Composable
private fun IfTheyDiffer() {
    Column(
        modifier = Modifier.padding(horizontal = EDGE, vertical = CTSpace.l),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Tracked(
            "! ${stringResource(R.string.safety_numbers_mismatch_header).uppercase()}",
            CTFont.badge,
            CTColor.accent.copy(alpha = 0.7f),
        )
        Text(
            text = stringResource(R.string.safety_numbers_mismatch_body),
            style = CTFont.secondary.copy(lineHeight = 20.sp),
            color = CTColor.textDim,
        )
    }
}

@Composable
private fun NotLoaded(contactName: String, onRetry: () -> Unit) {
    Note(stringResource(R.string.safety_numbers_load_failed_fmt, contactName))
    OutlinedButton(
        onClick = onRetry,
        modifier = Modifier.fillMaxWidth().padding(horizontal = EDGE),
        shape = OutlinedTextFieldDefaults.shape,
    ) { Text(stringResource(R.string.retry)) }
}

@Composable
private fun Heading(text: String) {
    Text(text, style = CTFont.bodyEmphasis, color = CTColor.text, modifier = Modifier.padding(start = EDGE, end = EDGE, top = CTSpace.m))
}

@Composable
private fun Note(text: String) {
    Text(text, style = CTFont.body, color = CTColor.textDim, modifier = Modifier.padding(horizontal = EDGE, vertical = CTSpace.m))
}

@Composable
private fun NumberGrid(number: String, columns: Int) {
    Column(
        modifier = Modifier.padding(CTSpace.l),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        number.split(" ").filter { it.isNotBlank() }.chunked(columns).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { chunk ->
                    Text(
                        text = chunk,
                        style = CTFont.ui(16, FontWeight.Bold),
                        color = CTColor.text,
                        modifier = Modifier
                            .weight(1f)
                            .background(CTColor.noise.copy(alpha = 0.25f))
                            .padding(vertical = 10.dp),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceBlock(device: DeviceSafetyNumber, showDevice: Boolean) {
    val clipboard = LocalClipboardManager.current
    var copied by remember(device.number) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(2_000)
            copied = false
        }
    }
    if (showDevice) {
        Tracked(
            text = stringResource(R.string.safety_numbers_device, device.fingerprint),
            style = CTFont.badge,
            color = CTColor.textDim,
            modifier = Modifier.padding(start = EDGE, end = EDGE, top = 14.dp),
        )
    }
    val number = device.number
    if (number == null) {
        Unavailable()
        return
    }
    NumberGrid(number, DEVICE_COLUMNS)
    Divider()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                clipboard.setText(AnnotatedString(number))
                copied = true
            }
            .padding(horizontal = EDGE, vertical = 14.dp),
    ) {
        Text(
            text = stringResource(if (copied) R.string.safety_numbers_copied else R.string.safety_numbers_copy),
            style = CTFont.body,
            color = if (copied) CTColor.accent else CTColor.text,
        )
        Spacer(Modifier.weight(1f))
        Icon(
            imageVector = if (copied) Icons.Default.Check else Icons.Outlined.ContentCopy,
            contentDescription = null,
            tint = if (copied) CTColor.accent else CTColor.textDim,
            modifier = Modifier.size(CTIcon.nav),
        )
    }
}

@Composable
private fun Unavailable() {
    Text(
        text = stringResource(R.string.safety_numbers_unavailable),
        style = CTFont.body,
        color = CTColor.textDim,
        modifier = Modifier.padding(horizontal = EDGE, vertical = 14.dp),
    )
}

/** iOS headers here are tracked 2 pt. */
@Composable
private fun Tracked(text: String, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    Text(text = text, style = style, color = color, letterSpacing = 2.sp, modifier = modifier)
}

/** A full-width `noise` rule, 1 dp — this screen's only separator. */
@Composable
private fun Divider(alpha: Float = 1f) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(CTColor.noise.copy(alpha = alpha)),
    )
}

private const val PREVIEW_OWN = "20841 55310 90827 11364 73005 48216"
private const val PREVIEW_THEIRS = "71536 02948 65187 39420 18073 56291"
private const val PREVIEW_DEVICE = "60993 27158 34470 81629 05713 96042 44806 93175 20664 87359 61024 35798"

@Preview(heightDp = 800, widthDp = 360)
@Composable
private fun SafetyNumberAccountsPreview() =
    SafetyNumberContent(SafetyNumberUiState("Bob", SafetyNumbers.Accounts(PREVIEW_OWN, PREVIEW_THEIRS)), {}, {}, {})

@Preview(heightDp = 800, widthDp = 360)
@Composable
private fun SafetyNumberCheckedPreview() = SafetyNumberContent(
    SafetyNumberUiState("Bob", SafetyNumbers.Accounts(own = null, theirs = PREVIEW_THEIRS), SafetyCheck.MATCHED_DEVICE_LEFT), {}, {}, {},
)

@Preview(heightDp = 800, widthDp = 360)
@Composable
private fun SafetyNumberDevicesPreview() = SafetyNumberContent(
    SafetyNumberUiState("Bob", SafetyNumbers.Devices(listOf(DeviceSafetyNumber("a1b2 c3d4", PREVIEW_DEVICE)), loaded = false)), {}, {}, {},
)
