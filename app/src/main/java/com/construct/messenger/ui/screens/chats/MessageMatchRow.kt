package com.construct.messenger.ui.screens.chats

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import com.construct.messenger.R
import com.construct.messenger.data.model.ChatSummary
import com.construct.messenger.data.model.MessageMatch
import com.construct.messenger.ui.components.CTAvatar
import com.construct.messenger.ui.components.rememberAvatar
import com.construct.messenger.ui.components.styled
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.ui.theme.forScriptOf

/** One message found by a search over the chats: whose chat it is in, the words around the match, when. */
@Composable
internal fun MessageMatchRow(match: MessageMatch, chat: ChatSummary, query: String, onClick: () -> Unit) {
    val context = LocalContext.current
    val matched = SpanStyle(color = CTColor.text)
    val excerpt = remember(match, query, matched) { styled(AnnotatedString(match.excerpt), query, matched) }
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = CTSpace.l, vertical = CTSpace.m), verticalAlignment = Alignment.CenterVertically) {
            CTAvatar(userId = chat.contactId, displayName = chat.displayName, image = rememberAvatar(chat.avatar), size = AvatarSize)
            Spacer(Modifier.width(CTLayout.chromeGap))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(CTSpace.xs)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val name = chat.displayName.ifBlank { chat.username }
                    Text(
                        text = name,
                        style = CTFont.bodyEmphasis.forScriptOf(name),
                        color = CTColor.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(CTSpace.xs))
                    Text(rowTimestamp(context, match.timestamp), style = CTFont.caption, color = CTColor.textDim, maxLines = 1)
                }
                Text(
                    text = excerpt,
                    style = CTFont.secondary.forScriptOf(match.excerpt),
                    color = CTColor.textDim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        HorizontalDivider(Modifier.padding(start = CTSpace.l + AvatarSize + CTLayout.chromeGap, end = CTSpace.l))
    }
}

@Composable
internal fun MatchesHeader() {
    Text(
        text = stringResource(R.string.chats_search_messages),
        style = CTFont.badge,
        color = CTColor.accent,
        modifier = Modifier.fillMaxWidth().padding(horizontal = CTSpace.l, vertical = CTSpace.s).semantics { heading() },
    )
}

@Composable
internal fun NothingFound() {
    Text(
        text = stringResource(R.string.search_nothing_found),
        style = CTFont.body,
        color = CTColor.textDim,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(CTLayout.sectionGap),
    )
}

@Preview(backgroundColor = 0xFF090909, showBackground = true, widthDp = 360)
@Composable
private fun MessageMatchPreview() {
    val fox = ChatSummary(contactId = "14f28d31-aaaa-bbbb-cccc-000000000001", displayName = "Silent Fox")
    Column {
        MatchesHeader()
        MessageMatchRow(
            MessageMatch("1", fox.contactId, 1790856000000L, "…before that, the keys are rotated once a week, and the old keys stay for a while"),
            fox, "keys",
        ) {}
        MessageMatchRow(MessageMatch("2", fox.contactId, 1790769600000L, "Keys"), fox, "keys") {}
        NothingFound()
    }
}
