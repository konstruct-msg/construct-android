package com.construct.messenger.ui.screens.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.construct.messenger.R
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** A mark's height, and the room the floating date takes under the bar. */
private val MARK_HEIGHT = CTSpace.xxl

/** So much of a message on screen is a message seen: a tall one need not fit. */
private val SEEN_HEIGHT = 40.dp

/** The floating date stays this long after the list has stopped. */
private const val DATE_LINGER_MS = 1_000L

/** What stands above one row: the "new account" line, a copy's edge, its day, the "new messages" line, or nothing. */
@Composable
internal fun TranscriptMark(
    day: String?,
    unreadLine: Boolean,
    accountLine: Boolean = false,
    copyLine: CopyLine? = null,
    /** Who gave the copy: the person the chat is with. */
    copyOf: String = "",
) {
    if (accountLine) AccountLine()
    when (copyLine) {
        CopyLine.BEGINS -> TranscriptLine(stringResource(R.string.shared_chat_copy_line, copyOf), CTColor.textDim)
        CopyLine.ENDS -> TranscriptLine(stringResource(R.string.shared_chat_copy_end), CTColor.textDim)
        null -> Unit
    }
    if (day != null) {
        Box(
            Modifier.fillMaxWidth().heightIn(min = MARK_HEIGHT).semantics { heading() },
            contentAlignment = Alignment.Center,
        ) {
            Text(day, style = CTFont.secondary, color = CTColor.textDim)
        }
    }
    if (unreadLine) TranscriptLine(stringResource(R.string.new_messages), CTColor.accent)
}

/** From here on the chat is with another account of the same person (todo 459). */
@Composable
internal fun AccountLine() = TranscriptLine(stringResource(R.string.chat_continues_line), CTColor.textDim)

@Composable
private fun TranscriptLine(title: String, color: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = MARK_HEIGHT)
            .padding(horizontal = CTLayout.edgePad)
            .semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CTSpace.s),
    ) {
        HorizontalDivider(Modifier.weight(1f), color = color)
        Text(title, style = CTFont.secondary, color = color)
        HorizontalDivider(Modifier.weight(1f), color = color)
    }
}

/** A row on screen and where its top is, from the top of the transcript. */
internal data class RowPlace(val index: Int, val top: Int)

/**
 * The day to say over the top of the transcript: the one the first row belongs to. Null where a
 * mark already stands there — a day's own header, or the line the chat has just opened at.
 */
internal fun floatingDay(rows: List<RowPlace>, sections: TranscriptSections, markHeight: Int): TranscriptSections.Day? {
    val first = rows.firstOrNull() ?: return null
    val covered = rows.any { row ->
        val marks = sections.marksAbove(row.index)
        marks > 0 && row.top < markHeight && row.top + marks * markHeight > 0
    }
    return if (covered) null else sections.dayOf(first.index)
}

/**
 * The day under the bar while the reader moves the transcript, and a moment after. [browsing] is
 * false for a transcript that follows its newest message or is on the way to it: it moves on its
 * own, and says no date.
 */
@Composable
internal fun rememberFloatingDay(listState: LazyListState, sections: TranscriptSections, browsing: () -> Boolean): State<TranscriptSections.Day?> {
    val shown = remember { mutableStateOf<TranscriptSections.Day?>(null) }
    val current by rememberUpdatedState(sections)
    val isBrowsing by rememberUpdatedState(browsing)
    val markHeight = with(LocalDensity.current) { MARK_HEIGHT.roundToPx() }
    LaunchedEffect(listState, markHeight) {
        snapshotFlow {
            val day = if (isBrowsing()) {
                floatingDay(listState.layoutInfo.visibleItemsInfo.map { RowPlace(it.index, it.offset) }, current, markHeight)
            } else {
                null
            }
            day to listState.isScrollInProgress
        }.collectLatest { (day, scrolling) ->
            if (day != null && !scrolling) {
                // Stopped, or never moved: what is shown goes in a moment, and nothing comes up.
                if (shown.value != null) shown.value = day
                delay(DATE_LINGER_MS)
                shown.value = null
            } else {
                shown.value = day
            }
        }
    }
    return shown
}

/** The floating date itself. A day is a header in the transcript; this one follows the finger. */
@Composable
internal fun FloatingDate(day: String?, modifier: Modifier = Modifier) {
    // What fades out is the day that was shown.
    val last = remember { mutableStateOf("") }
    if (day != null) last.value = day
    AnimatedVisibility(visible = day != null, enter = fadeIn(), exit = fadeOut(), modifier = modifier.clearAndSetSemantics {}) {
        Surface(shape = androidx.compose.foundation.shape.CircleShape, color = CTColor.bgMsg, contentColor = CTColor.text) {
            Text(last.value, style = CTFont.secondary, modifier = Modifier.padding(horizontal = CTSpace.m, vertical = CTSpace.xs))
        }
    }
}

/** Tells [onSeen] the lowest message on screen, by its key, as the transcript moves. */
@Composable
internal fun ReportSeen(listState: LazyListState, onSeen: (String) -> Unit) {
    val report by rememberUpdatedState(onSeen)
    val seenHeight = with(LocalDensity.current) { SEEN_HEIGHT.roundToPx() }
    LaunchedEffect(listState, seenHeight) {
        snapshotFlow {
            val info = listState.layoutInfo
            info.visibleItemsInfo.lastOrNull { it.offset + minOf(it.size, seenHeight) <= info.viewportEndOffset }?.key as? String
        }.collect { key -> key?.let(report) }
    }
}

/** To the newest message, with how many new ones wait there. */
@Composable
internal fun JumpToNewestButton(newBelow: Int, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val action = stringResource(R.string.scroll_to_newest)
    val label = if (newBelow > 0) "$action, " + pluralStringResource(R.plurals.chat_new_below, newBelow, newBelow) else action
    BadgedBox(
        modifier = modifier,
        badge = {
            if (newBelow > 0) {
                Badge(containerColor = CTColor.accent, contentColor = CTColor.bg, modifier = Modifier.clearAndSetSemantics {}) {
                    Text(if (newBelow > 99) "99+" else newBelow.toString())
                }
            }
        },
    ) {
        SmallFloatingActionButton(
            onClick = onClick,
            shape = androidx.compose.foundation.shape.CircleShape,
            containerColor = CTColor.bgMsg,
            contentColor = CTColor.accent,
            modifier = Modifier.semantics { contentDescription = label },
        ) {
            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(CTLayout.callIconSize))
        }
    }
}

@Preview(backgroundColor = 0xFF090909, showBackground = true, widthDp = 360)
@Composable
private fun TranscriptMarksPreview() {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        TranscriptMark(day = "12 December", unreadLine = false)
        TranscriptMark(day = "Today", unreadLine = true)
        TranscriptMark(day = "Today", unreadLine = false, accountLine = true)
        TranscriptMark(day = "12 December", unreadLine = false, copyLine = CopyLine.BEGINS, copyOf = "Kim")
        TranscriptMark(day = null, unreadLine = false, copyLine = CopyLine.ENDS)
        FloatingDate("12 December 2025")
        Row(Modifier.padding(CTSpace.l), horizontalArrangement = Arrangement.spacedBy(CTSpace.xl)) {
            JumpToNewestButton(newBelow = 0, onClick = {})
            JumpToNewestButton(newBelow = 7, onClick = {})
            JumpToNewestButton(newBelow = 240, onClick = {})
        }
    }
}
