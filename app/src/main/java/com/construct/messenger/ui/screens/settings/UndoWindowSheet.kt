package com.construct.messenger.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.construct.messenger.R
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.ui.theme.CornerRadius
import com.construct.messenger.viewmodel.UndoWindow
import kotlinx.coroutines.delay

/**
 * The confirmation for what erases this device: deleting the identity, signing out. One red
 * button; a tap opens a ten-second window in which the same button aborts (no separate cancel
 * beside it — a "cancel" next to "abort" would read as "go ahead"); the window running out does
 * the thing.
 *
 * **Canon:** iOS `UndoWindowConfirmationView`, vault todo 375. Stateless: [secondsLeft] is the
 * window (null outside it), [busy] the request after it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UndoWindowSheet(
    title: String,
    message: String,
    actionLabel: String,
    secondsLeft: Int?,
    busy: Boolean,
    onStart: () -> Unit,
    onAbort: () -> Unit,
    onDismiss: () -> Unit,
    extra: @Composable ColumnScope.() -> Unit = {},
) {
    val locked = busy || secondsLeft != null
    ModalBottomSheet(
        onDismissRequest = { if (!locked) onDismiss() },
        sheetState = rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { !locked },
        ),
        containerColor = CTColor.bg,
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = CTSpace.xl, vertical = CTSpace.xxl),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(CTSpace.l),
        ) {
            Text(title, style = CTFont.ui(20, FontWeight.Bold), color = CTColor.text, textAlign = TextAlign.Center)
            Text(
                text = message,
                style = CTFont.ui(14),
                color = CTColor.textDim,
                textAlign = TextAlign.Center,
            )
            extra()
            val shape = RoundedCornerShape(CornerRadius.small)
            when {
                busy -> Box(Modifier.height(52.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = CTColor.danger, strokeWidth = 2.dp, modifier = Modifier.size(CTIcon.control))
                }
                secondsLeft != null -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .background(CTColor.danger.copy(alpha = 0.08f), shape)
                            .border(1.dp, CTColor.danger.copy(alpha = 0.5f), shape)
                            .clickable(onClick = onAbort),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = stringResource(R.string.undo_abort_hint, secondsLeft),
                            style = CTFont.ui(15, FontWeight.Bold),
                            color = CTColor.danger,
                        )
                    }
                    LinearProgressIndicator(
                        progress = { 1f - (secondsLeft - 1).toFloat() / UndoWindow.SECONDS },
                        color = CTColor.danger,
                        trackColor = CTColor.noise,
                        modifier = Modifier.fillMaxWidth().height(2.dp),
                    )
                }
                else -> Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .background(CTColor.danger.copy(alpha = 0.15f), shape)
                        .border(1.dp, CTColor.danger, shape)
                        .clickable(onClick = onStart),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(actionLabel, style = CTFont.ui(16, FontWeight.Bold), color = CTColor.danger)
                }
            }
            if (!locked) {
                Text(
                    text = stringResource(R.string.action_cancel),
                    style = CTFont.ui(15),
                    color = CTColor.textDim,
                    modifier = Modifier.clickable(onClick = onDismiss),
                )
            }
        }
    }
}

/**
 * "Sign out of this device": everything here is erased, so it gets the window of deleting the
 * identity. The window runs here; [onSignOut] is called once when it runs out.
 */
@Composable
fun SignOutSheet(
    signingOut: Boolean,
    onSignOut: () -> Unit,
    onDismiss: () -> Unit,
) {
    val window = remember { UndoWindow() }
    var secondsLeft by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(secondsLeft != null) {
        while (window.secondsLeft != null) {
            delay(1_000)
            if (window.tick()) onSignOut()
            secondsLeft = window.secondsLeft
        }
    }
    UndoWindowSheet(
        title = stringResource(R.string.sign_out_this_device),
        message = stringResource(R.string.sign_out_this_device_message),
        actionLabel = stringResource(R.string.logout_confirm_action),
        secondsLeft = secondsLeft,
        busy = signingOut,
        onStart = { window.start(UndoWindow.SECONDS); secondsLeft = window.secondsLeft },
        onAbort = { window.abort(); secondsLeft = null },
        onDismiss = { window.abort(); onDismiss() },
    )
}
