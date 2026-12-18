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
fun UnsupportedMessageRow(message: Message) {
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
                text = stringResource(R.string.unsupported_message_row),
                style = CTFont.secondary,
                color = CTColor.textDim,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f, fill = false),
            )
            Text(
                text = DateFormat.getTimeFormat(context).format(Date(message.timestamp)),
                style = CTFont.caption,
                color = CTColor.textDim,
            )
        }
    }
}
