package com.construct.messenger.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import com.construct.messenger.R
import com.construct.messenger.ui.components.CTConfirmDialog
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.viewmodel.Deletion

/**
 * Delete the account: the undo window of [UndoWindowSheet], then the server is asked, and on its
 * yes everything on this device is erased. If the server cannot confirm, a local-only erase is
 * offered, with the warning that the account may live on.
 *
 * **Canon:** iOS `DeleteAccountConfirmationView`.
 */
@Composable
fun DeleteAccountSheet(
    deletion: Deletion,
    onDelete: () -> Unit,
    onAbort: () -> Unit,
    onDeleteLocally: () -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmLocal by remember { mutableStateOf(false) }
    if (confirmLocal) {
        CTConfirmDialog(
            title = stringResource(R.string.delete_account_local_title),
            message = stringResource(R.string.delete_account_local_warning),
            confirmLabel = stringResource(R.string.delete_account_local_confirm),
            dismissLabel = stringResource(R.string.action_cancel),
            isDestructive = true,
            onConfirm = { confirmLocal = false; onDeleteLocally() },
            onDismiss = { confirmLocal = false },
        )
    }
    UndoWindowSheet(
        title = stringResource(R.string.delete_account_title),
        message = stringResource(R.string.delete_account_message),
        actionLabel = stringResource(R.string.delete_account_button),
        secondsLeft = (deletion as? Deletion.Counting)?.secondsLeft,
        busy = deletion is Deletion.Requesting,
        onStart = onDelete,
        onAbort = onAbort,
        onDismiss = onDismiss,
    ) {
        if (deletion is Deletion.Failed) {
            Text(
                text = stringResource(deletion.text),
                style = CTFont.secondary,
                color = CTColor.danger,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(R.string.delete_account_local_only),
                style = CTFont.secondary.copy(textDecoration = TextDecoration.Underline),
                color = CTColor.danger.copy(alpha = 0.8f),
                modifier = Modifier.clickable { confirmLocal = true },
            )
        }
    }
}
