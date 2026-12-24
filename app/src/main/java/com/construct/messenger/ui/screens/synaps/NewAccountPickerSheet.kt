package com.construct.messenger.ui.screens.synaps

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import com.construct.messenger.R
import com.construct.messenger.domain.usecase.ChatContinuationUseCase.Candidate
import com.construct.messenger.ui.components.CTAvatar
import com.construct.messenger.ui.components.FilterSearchBar
import com.construct.messenger.ui.components.rememberAvatar
import com.construct.messenger.ui.screens.chat.dateText
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import java.time.Instant
import java.time.ZoneId

/** Which contact is the new account of the person whose card this is (todo 459). **Canon:** iOS `NewAccountPicker`. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NewAccountPickerSheet(candidates: List<Candidate>, onPick: (Candidate) -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = CTColor.bg,
    ) {
        NewAccountPicker(candidates, onPick)
    }
}

@Composable
private fun NewAccountPicker(candidates: List<Candidate>, onPick: (Candidate) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    val needle = query.trim()
    val shown = if (needle.isEmpty()) candidates else candidates.filter { it.name.contains(needle, ignoreCase = true) }
    Column(Modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.chat_continue_picker_title),
            style = MaterialTheme.typography.titleMedium,
            color = CTColor.text,
            modifier = Modifier.padding(horizontal = CTLayout.edgePad),
        )
        FilterSearchBar(
            query = query,
            onQueryChange = { query = it },
            modifier = Modifier.padding(horizontal = CTLayout.edgePad).padding(top = CTSpace.s, bottom = CTSpace.s),
        )
        LazyColumn {
            items(shown, key = { it.accountId }) { CandidateRow(it, onClick = { onPick(it) }) }
            item {
                Text(
                    stringResource(R.string.chat_continue_picker_note),
                    style = CTFont.caption,
                    color = CTColor.textDim,
                    modifier = Modifier.padding(horizontal = CTLayout.edgePad, vertical = CTSpace.m),
                )
            }
        }
    }
}

@Composable
private fun CandidateRow(candidate: Candidate, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = CTLayout.edgePad, vertical = CTSpace.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CTSpace.m),
    ) {
        CTAvatar(userId = candidate.accountId, displayName = candidate.name, image = rememberAvatar(candidate.avatar))
        Column(verticalArrangement = Arrangement.spacedBy(CTSpace.xs)) {
            Text(candidate.name, style = CTFont.body, color = CTColor.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            candidate.addedAtMs?.let {
                Text(stringResource(R.string.chat_continue_added, dayOf(it)), style = CTFont.caption, color = CTColor.textDim)
            }
        }
    }
}

/** The day of [ms] in the reader's zone and language: "24 Dec 2026". */
@Composable
internal fun dayOf(ms: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(ms, locale) { dateText(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate(), "dMMMy", locale) }
}

@Preview(backgroundColor = 0xFF090909, showBackground = true, widthDp = 360)
@Composable
private fun NewAccountPickerPreview() {
    NewAccountPicker(
        listOf(
            Candidate("11111111-1111-4111-8111-111111111111", "Kim", null, 1_798_100_000_000),
            Candidate("22222222-2222-4222-8222-222222222222", "Kim", null, 1_760_000_000_000),
            Candidate("33333333-3333-4333-8333-333333333333", "Alex", null, null),
        ),
        onPick = {},
    )
}
