package com.construct.messenger.ui.screens.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import com.construct.messenger.R
import com.construct.messenger.ui.components.glassCapsule
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.ChatSearch
import com.construct.messenger.viewmodel.TranscriptSearch

/** Search in the chat: the field and its close button; under them which match is shown and the steps to the others. */
@Composable
internal fun ChatSearchBar(
    search: ChatSearch,
    onQueryChange: (String) -> Unit,
    onOlder: () -> Unit,
    onNewer: () -> Unit,
    onClose: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Column(Modifier.padding(horizontal = CTSpace.s, vertical = CTSpace.xs)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(CTLayout.navBarHeight)
                .glassCapsule()
                .padding(start = CTLayout.edgePad),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Search, contentDescription = null, tint = CTColor.textDim, modifier = Modifier.size(CTIcon.nav))
            Spacer(Modifier.width(CTLayout.inlinePad))
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (search.query.isEmpty()) {
                    Text(stringResource(R.string.search_messages), style = CTFont.ui(14), color = CTColor.textDim)
                }
                BasicTextField(
                    value = search.query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    textStyle = CTFont.ui(14).copy(color = CTColor.text),
                    cursorBrush = SolidColor(CTColor.accent),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.Cancel, contentDescription = stringResource(R.string.close), tint = CTColor.textDim)
            }
        }
        if (search.query.isNotBlank()) {
            val steps = IconButtonDefaults.iconButtonColors(
                contentColor = CTColor.accent,
                disabledContentColor = CTColor.textDim.copy(alpha = 0.38f),
            )
            Row(Modifier.fillMaxWidth().padding(start = CTLayout.edgePad), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = searchStatus(search),
                    style = CTFont.secondary,
                    color = CTColor.textDim,
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                )
                IconButton(onClick = onOlder, enabled = search.canGoOlder, colors = steps) {
                    Icon(Icons.Filled.KeyboardArrowUp, contentDescription = stringResource(R.string.chat_search_older))
                }
                IconButton(onClick = onNewer, enabled = search.canGoNewer, colors = steps) {
                    Icon(Icons.Filled.KeyboardArrowDown, contentDescription = stringResource(R.string.chat_search_newer))
                }
            }
        }
    }
}

/** "3 of 17"; nothing before there is an answer. */
@Composable
private fun searchStatus(search: ChatSearch): String = when {
    search.answered == null -> ""
    search.hits.isEmpty() -> stringResource(R.string.search_nothing_found)
    else -> {
        val total = if (search.hits.size == TranscriptSearch.LIMIT) "${TranscriptSearch.LIMIT}+" else "${search.hits.size}"
        stringResource(R.string.chat_search_position, "${search.position + 1}", total)
    }
}

@Preview(backgroundColor = 0xFF090909, showBackground = true, widthDp = 360)
@Composable
private fun ChatSearchBarPreview() {
    Column {
        ChatSearchBar(ChatSearch("keys", List(17) { "$it" }, 2, "keys"), {}, {}, {}, {})
        ChatSearchBar(ChatSearch("nobody said this", answered = "nobody said this"), {}, {}, {}, {})
    }
}
