package com.construct.messenger.ui.screens.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow

/**
 * Whether the transcript in [listState] follows its newest message ([TranscriptFollow]), kept
 * across a rotation. A tester, 2026-10-20: turning the phone while reading history jumped to the
 * newest message. The list's position survived, but this was a plain `remember`, so it came
 * back as following and the chat was scrolled to its end.
 */
@Composable
internal fun rememberTranscriptFollow(
    listState: LazyListState,
    slackPx: Int,
    /** The list is on its way to the newest message on its own; that is no one's scroll. */
    leaving: () -> Boolean = { false },
): MutableState<Boolean> {
    val following = rememberSaveable { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow {
            listState.isNearBottom(slackPx) to (listState.isScrollInProgress && !leaving())
        }.collect { (near, scrolling) -> following.value = TranscriptFollow.next(following.value, near, scrolling) }
    }
    return following
}

/** Whether the newest message is on screen, or within [slackPx] of it. */
internal fun LazyListState.isNearBottom(slackPx: Int): Boolean {
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull()
    return TranscriptFollow.nearBottom(last?.index, last?.let { it.offset + it.size } ?: 0, info.totalItemsCount, info.viewportEndOffset, slackPx)
}

/**
 * A chat shorter than the screen sits on the composer and grows upward, as in every messenger.
 * A tester, 2026-10-21: the first messages of a conversation stuck to the top of an empty screen
 * until it filled. The list stays in reading order (not `reverseLayout`), so the follow mode,
 * the arrival scroll and the search jump keep their indices.
 */
internal val TranscriptArrangement = Arrangement.Bottom
