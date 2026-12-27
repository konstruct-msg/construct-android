package com.construct.messenger.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.ui.components.InviteQrImage
import com.construct.messenger.ui.components.inviteQrSize
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.DeviceCodeUiState
import com.construct.messenger.viewmodel.DeviceCodeViewModel

/** This device's code, for another device of the account that does not know it (TODO 465). */
@Composable
fun DeviceCodeRoute(onNavigateBack: () -> Unit, viewModel: DeviceCodeViewModel = hiltViewModel()) {
    val ui by viewModel.uiState.collectAsStateWithLifecycle()
    DeviceCodeScreen(ui, onNavigateBack)
}

@Composable
private fun DeviceCodeScreen(ui: DeviceCodeUiState, onNavigateBack: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(CTColor.settingsGround)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        SettingsBar(title = stringResource(R.string.device_code_title), onBack = onNavigateBack)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(CTLayout.edgePad),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CTSpace.l),
        ) {
            Text(
                stringResource(if (ui.failed) R.string.history_failed_this_device_not_ready else R.string.device_code_note),
                style = CTFont.body,
                color = CTColor.textDim,
                textAlign = TextAlign.Center,
            )
            ui.code?.let { code ->
                BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    InviteQrImage(payload = code, size = inviteQrSize(maxWidth), contentDescription = stringResource(R.string.device_code_title))
                }
                CopyLinkButton(code)
            }
        }
    }
}

@Preview(backgroundColor = 0xFF090909, showBackground = true, heightDp = 640, widthDp = 360)
@Composable
private fun DeviceCodePreview() = DeviceCodeScreen(DeviceCodeUiState("konstruct://check?id=0&fp=0"), onNavigateBack = {})
