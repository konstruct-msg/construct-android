package com.construct.messenger.ui.screens.chat

import android.text.format.DateFormat
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import com.construct.messenger.R
import com.construct.messenger.data.model.Message
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.ui.theme.CornerRadius
import java.util.Date

/**
 * A message of a type this version does not know (core `UnsupportedMessage`, 0.106): centred, the
 * words that say so, the time — never its bytes as text (vault todo 427). Drawn like a call's row.
 * **Canon:** iOS `UnsupportedMessageRow`, shown as a system row.
 */
@Composable
fun UnsupportedMessageRow(message: Message) = SystemRow(stringResource(R.string.unsupported_message_row), message.timestamp)

/** [contactName] restored their account by the recovery phrase: said, and no alarm (vault todo 465). */
@Composable
fun AccountRestoredLine(message: Message, contactName: String) =
    SystemRow(stringResource(R.string.account_restored_row_fmt, contactName), message.timestamp)

/** What the app says in the transcript, in words of its own. */
@Composable
private fun SystemRow(text: String, timestamp: Long) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(CornerRadius.control)
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = CTSpace.xs), contentAlignment = Alignment.Center) {
        Row(
            modifier = Modifier
                .clip(shape)
                .background(CTColor.bgMsg)
                .border(androidx.compose.ui.unit.Dp.Hairline, CTColor.noise, shape)
                .padding(horizontal = CTSpace.m, vertical = CTSpace.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CTSpace.xs),
        ) {
            Text(
                text = text,
                style = CTFont.secondary,
                color = CTColor.textDim,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                text = DateFormat.getTimeFormat(context).format(Date(timestamp)),
                style = CTFont.caption,
                color = CTColor.textDim,
            )
        }
    }
}

@Preview(widthDp = 360)
@Composable
private fun AccountRestoredLinePreview() =
    AccountRestoredLine(Message(id = "m", chatId = "c", body = "", isOutgoing = false, timestamp = 1_767_100_000_000), "Bob")
