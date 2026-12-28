@file:OptIn(ExperimentalFoundationApi::class)

package com.construct.messenger.ui.components

import com.construct.messenger.ui.theme.forScriptOf
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.absolutePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Forward
import androidx.compose.material.icons.automirrored.outlined.NoteAdd
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Circle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import com.construct.messenger.R
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.data.model.Message
import com.construct.messenger.data.model.MessageMedia
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.util.ReactionQuickSet
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.roundToInt
import uniffi.construct_core.reactionLike

/**
 * Simple E2EE message bubble.
 *
 * **Canon:** iOS `MessageBubbleRegularView` + `ANDROID_ONBOARDING.md` §5.4.
 * - Incoming: `CTColor.bgMsg` background + 0.5dp `CTColor.noise` border.
 * - Outgoing: `CTColor.accent` background.
 * - 10dp rounded corners.
 *
 * Long-press opens the iOS menu in its order: the reaction quick set, Reply, Quote & Reply,
 * Edit (our text or photo caption), Copy, Select Messages, Delete (this phone only), Retry (ours
 * that failed). A double tap is ❤️; swipe left to reply or right to edit your own editable message.
 * [replyLabel] is the quoted message's one or two lines; null
 * means this message is not a reply. The quote strip jumps to the original.
 *
 * @param message Message to display.
 * @param isLastInGroup Whether this bubble is the last one in a consecutive group. The gap after
 *   it follows this; the line under it follows [showsStatusLine].
 * @param showsStatusLine Whether the status, "edited" and time line is under this bubble.
 */
@Composable
fun MessageBubble(
    message: Message,
    modifier: Modifier = Modifier,
    isLastInGroup: Boolean = true,
    showsStatusLine: Boolean = true,
    replyLabel: String? = null,
    onLongPress: () -> Unit = {},
    menuExpanded: Boolean = false,
    onDismissMenu: () -> Unit = {},
    /** False while this account is suspended: nothing can be said to the person. */
    mayWrite: Boolean = true,
    onReply: () -> Unit = {},
    onCopy: () -> Unit = {},
    onEdit: () -> Unit = {},
    onDelete: () -> Unit = {},
    onJumpToReply: () -> Unit = {},
    onReact: (String) -> Unit = {},
    /** The emoji heading the menu, in display order; the user's own once learned. */
    reactionRow: List<String> = ReactionQuickSet.DEFAULTS,
    onPickMoreReactions: () -> Unit = {},
    onQuoteReply: () -> Unit = {},
    onSelectMessages: () -> Unit = {},
    /** Null when this message has nothing to forward. */
    onForward: (() -> Unit)? = null,
    /** Null when this message has nothing to keep. */
    onSaveToNotes: (() -> Unit)? = null,
    onRetry: () -> Unit = {},
    /** Open the album full screen at this item (`MediaViewing`). */
    onViewMedia: (Int) -> Unit = {},
    stickerFile: (com.construct.messenger.stickers.StickerReference) -> java.io.File? = { null },
    onStickerMissing: (com.construct.messenger.stickers.StickerReference) -> Unit = {},
    /** Open the sticker's pack sheet (todo 227). */
    onOpenStickerPack: (com.construct.messenger.stickers.StickerReference) -> Unit = {},
    /** Null outside selection mode; otherwise whether this message is among the chosen. */
    selected: Boolean? = null,
    onToggleSelected: () -> Unit = {},
    voicePlayback: VoicePlayback = VoicePlayback(),
    onToggleVoice: () -> Unit = {},
    /** Play the voice note from this fraction of it (a tap or drag on its waveform). */
    onSeekVoice: (Float) -> Unit = {},
    onCycleVoiceRate: () -> Unit = {},
    /** This note is being read on the device now (TODO 116). */
    transcribing: Boolean = false,
    /** Read a voice or video note; null where there is no engine. */
    onTranscribe: (() -> Unit)? = null,
    fileLoading: Set<String> = emptySet(),
    fileUnavailable: Set<String> = emptySet(),
    tracks: TrackPlayback = TrackPlayback(),
    onToggleTrack: (com.construct.messenger.data.model.MediaItem) -> Unit = {},
    onSeekTrack: (com.construct.messenger.data.model.MediaItem, Float) -> Unit = { _, _ -> },
    onOpenFile: (com.construct.messenger.data.model.MediaItem) -> Unit = {},
    loadMedia: suspend (com.construct.messenger.data.model.MediaItem) -> ByteArray = { error("no loader") },
    videoNote: VideoNoteUi = VideoNoteUi(),
    videoNoteActions: VideoNoteActions = VideoNoteActions(),
) {
    val isOutgoing = message.isOutgoing
    val answerable = mayWrite && message.isAnswerable
    val editMessage = onEdit.takeIf { mayWrite && message.isEditable }
    val react: (String) -> Unit = if (answerable) onReact else { _ -> }
    val shape = RoundedCornerShape(10.dp)
    // iOS `CTMessageBubbleTheme`: outgoing is the dark-grey `outMsgBg` (light 0xE9E9E9) with
    // `outMsgText`, no stroke; only the text colour differs from incoming.
    val backgroundColor = if (isOutgoing) CTColor.outMsgBg else CTColor.bgMsg
    val contentColor = if (isOutgoing) CTColor.outMsgText else CTColor.text
    val metaColor = CTColor.textDim
    val quoteColor = CTColor.textDim
    val quoteBar = CTColor.accent

    // iOS `MessageBubbleRegularView`: the bubble at most 70 % of the row (and 360), 12/8 padding,
    // 15pt text; the meta line — status, edited, time — sits under the bubble, in 10pt, when
    // [showsStatusLine]. The gap still follows the group, not the line.
    BubbleFrame(
        modifier = modifier,
        selected = selected,
        onToggleSelected = onToggleSelected,
        onSwipeReply = onReply.takeIf { answerable },
        onSwipeEdit = editMessage,
    ) { swipe ->
    BoxWithConstraints(
        modifier = swipe
            .fillMaxWidth()
            .padding(horizontal = CTSpace.m)
            .padding(top = 2.dp, bottom = if (isLastInGroup) 8.dp else 2.dp),
    ) {
        val maxBubble = minOf(360.dp, maxWidth * 0.7f)
        // The whole row: this box's width plus its 12 dp padding on each side.
        val noteWidth = VideoNoteLayout.expandedWidth(maxWidth + 24.dp)
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = if (isOutgoing) Alignment.TopEnd else Alignment.TopStart) {
        Column(horizontalAlignment = if (isOutgoing) Alignment.End else Alignment.Start) {
            // iOS `badgeOverlap`: the chip hangs below the bubble on the corner away from the time,
            // and the row keeps room for it so it never sits on the next line.
            Box(
                modifier = Modifier.padding(bottom = if (message.reactions.isEmpty()) 0.dp else REACTION_OVERHANG),
                contentAlignment = if (isOutgoing) Alignment.BottomStart else Alignment.BottomEnd,
            ) {
            Column(horizontalAlignment = if (isOutgoing) Alignment.End else Alignment.Start) {
            val album = (message.media as? MessageMedia.Album)?.takeUnless { it.isFiles }
            val voice = message.media as? MessageMedia.Voice
            val files = (message.media as? MessageMedia.Album)?.takeIf { it.isFiles }
            val sticker = message.media as? MessageMedia.Sticker
            if (sticker != null) {
                // iOS: the sticker stands alone, no bubble; a reply to it shows above.
                StickerBubble(
                    ref = sticker.ref,
                    file = stickerFile(sticker.ref),
                    onMissing = { onStickerMissing(sticker.ref) },
                    onLongPress = onLongPress,
                    onDoubleTap = { react(reactionLike()) },
                    onTap = { onOpenStickerPack(sticker.ref) },
                )
            } else if (files != null) {
                if (replyLabel != null) {
                    Box(Modifier.widthIn(max = maxBubble)) {
                        ReplyQuoteStrip(replyLabel, quoteBar, quoteColor, onJumpToReply, onLongPress)
                    }
                }
                Box(
                    Modifier.combinedClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                        onLongClick = onLongPress,
                        onDoubleClick = { react(reactionLike()) },
                    ),
                ) {
                    FilesBubble(files, message.body, isOutgoing, maxBubble, fileLoading, fileUnavailable, onOpenFile, onLongPress, tracks, onToggleTrack, onSeekTrack)
                }
            } else if (voice != null) {
                if (replyLabel != null) {
                    Box(Modifier.widthIn(max = maxBubble)) {
                        ReplyQuoteStrip(replyLabel, quoteBar, quoteColor, onJumpToReply, onLongPress)
                    }
                }
                VoiceBubble(
                    voice = voice,
                    outgoing = isOutgoing,
                    playback = voicePlayback,
                    maxWidth = maxBubble,
                    onToggle = onToggleVoice,
                    onSeek = onSeekVoice,
                    onCycleRate = onCycleVoiceRate,
                    onLongPress = onLongPress,
                    onDoubleTap = { react(reactionLike()) },
                    transcript = message.transcript,
                    transcribing = transcribing,
                    onTranscribe = onTranscribe,
                )
            } else if (album != null) {
                // iOS: photos stand on their own, no bubble; the quote above, the caption below.
                if (replyLabel != null) {
                    Box(Modifier.widthIn(max = maxBubble)) {
                        ReplyQuoteStrip(replyLabel, quoteBar, quoteColor, onJumpToReply, onLongPress)
                    }
                }
                val note = album.videoNote
                if (note != null) {
                    VideoNoteBubble(
                        item = note,
                        load = loadMedia,
                        playback = videoNote,
                        actions = videoNoteActions,
                        expandedWidth = noteWidth,
                        onOpenFullScreen = { onViewMedia(0) },
                        onLongPress = onLongPress,
                        onDoubleTap = { react(reactionLike()) },
                    )
                    // iOS `VideoNoteBubbleView`: the captions button, the text below the card.
                    if (onTranscribe != null && !note.mediaId.startsWith(com.construct.messenger.util.MediaWire.LOCAL_PREFIX)) {
                        var shown by remember(message.transcript) { mutableStateOf(message.transcript != null) }
                        TranscribeButton(
                            hasTranscript = message.transcript != null,
                            shown = shown,
                            transcribing = transcribing,
                            tint = CTColor.accent,
                            dim = CTColor.textDim,
                            onClick = { if (message.transcript != null) shown = !shown else onTranscribe() },
                        )
                        if (message.transcript != null && shown) {
                            Box(Modifier.widthIn(max = maxBubble)) { TranscriptText(message.transcript, outgoing = false) }
                        }
                    }
                } else {
                    MediaAlbumView(
                        album = album,
                        onOpen = onViewMedia,
                        onLongPress = onLongPress,
                        onDoubleTap = { react(reactionLike()) },
                    )
                }
                if (message.body.isNotBlank()) {
                    LinkedText(
                        text = message.body,
                        style = CTFont.message(CTFont.MESSAGE_SIZE),
                        color = CTColor.text,
                        linkColor = CTColor.accent,
                        onLongPress = onLongPress,
                        onDoubleTap = { react(reactionLike()) },
                        modifier = Modifier.widthIn(max = 260.dp).padding(top = 2.dp),
                    )
                }
            } else Column(
                modifier = Modifier
                    .widthIn(max = maxBubble)
                    .background(backgroundColor, shape)
                    .then(
                        if (!isOutgoing) {
                            Modifier.border(width = 0.5.dp, color = CTColor.noise, shape = shape)
                        } else {
                            Modifier
                        }
                    )
                    .combinedClickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                        onLongClick = onLongPress,
                        // iOS: a double tap is the like — the first of the quick set.
                        onDoubleClick = { react(reactionLike()) },
                    )
                    .padding(horizontal = CTSpace.m, vertical = CTSpace.s),
            ) {
                if (replyLabel != null) {
                    ReplyQuoteStrip(
                        label = replyLabel,
                        barColor = quoteBar,
                        textColor = quoteColor,
                        onJump = onJumpToReply,
                        onLongPress = onLongPress,
                    )
                }
                if (message.body.isNotBlank() || message.media == null) {
                    LinkedText(
                        text = message.body,
                        style = CTFont.message(CTFont.MESSAGE_SIZE),
                        color = contentColor,
                        // iOS: links in the accent on an incoming bubble, in the text colour on ours.
                        linkColor = if (isOutgoing) contentColor else CTColor.accent,
                        onLongPress = onLongPress,
                        onDoubleTap = { react(reactionLike()) },
                    )
                }
            }
            }
            ReactionBadgeRow(
                reactions = message.reactions,
                onTap = react,
                modifier = Modifier.offset(y = REACTION_OVERHANG),
            )
            }
            if (showsStatusLine) {
                Row(
                    modifier = Modifier.padding(horizontal = CTSpace.xs, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(CTSpace.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isOutgoing) DeliveryStatusIcon(status = message.deliveryStatus)
                    if (message.copiedFrom != null) {
                        Text(text = stringResource(R.string.shared_chat_copy_mark), style = CTFont.micro, color = metaColor)
                    }
                    if (message.isEdited) {
                        Text(text = stringResource(R.string.edited), style = CTFont.micro, color = metaColor)
                    }
                    Text(
                        text = formatMessageTime(message.timestamp),
                        style = CTFont.micro,
                        color = metaColor,
                    )
                }
            }
        }
            // Keep the composer's window (and its open keyboard) focused during long-press.
            BackHandler(enabled = menuExpanded, onBack = onDismissMenu)
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = onDismissMenu,
                properties = PopupProperties(focusable = false),
            ) {
                if (answerable) {
                    ReactionQuickRow(row = reactionRow, current = message.myReaction, onPick = react, onPickMore = onPickMoreReactions)
                    HorizontalDivider(color = CTColor.noise, thickness = 0.5.dp)
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.reply), style = CTFont.ui(14), color = CTColor.text) },
                        leadingIcon = {
                            Icon(Icons.AutoMirrored.Filled.Reply, contentDescription = null, tint = CTColor.text)
                        },
                        onClick = onReply,
                    )
                }
                if (answerable && message.body.isNotBlank()) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.quote_reply), style = CTFont.ui(14), color = CTColor.text) },
                        leadingIcon = { Icon(Icons.Filled.FormatQuote, contentDescription = null, tint = CTColor.text) },
                        onClick = onQuoteReply,
                    )
                }
                if (editMessage != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.edit_message), style = CTFont.ui(14), color = CTColor.text) },
                        leadingIcon = {
                            Icon(Icons.Filled.Edit, contentDescription = null, tint = CTColor.text)
                        },
                        onClick = editMessage,
                    )
                }
                if (message.body.isNotBlank()) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.copy), style = CTFont.ui(14), color = CTColor.text) },
                        leadingIcon = {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null, tint = CTColor.text)
                        },
                        onClick = onCopy,
                    )
                }
                if (onForward != null) {
                    // The content alone goes (`ForwardItem`): no author, no mark, no quote.
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.forward), style = CTFont.ui(14), color = CTColor.text) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.Forward, contentDescription = null, tint = CTColor.text) },
                        onClick = onForward,
                    )
                }
                if (onSaveToNotes != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.notes_save_message), style = CTFont.ui(14), color = CTColor.text) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Outlined.NoteAdd, contentDescription = null, tint = CTColor.text) },
                        onClick = onSaveToNotes,
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.select_messages), style = CTFont.ui(14), color = CTColor.text) },
                    leadingIcon = { Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = CTColor.text) },
                    onClick = onSelectMessages,
                )
                HorizontalDivider(color = CTColor.noise, thickness = 0.5.dp)
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.delete), style = CTFont.ui(14), color = CTColor.danger) },
                    leadingIcon = {
                        Icon(Icons.Filled.Delete, contentDescription = null, tint = CTColor.danger)
                    },
                    onClick = onDelete,
                )
                if (answerable && message.isOutgoing && message.deliveryStatus == DeliveryStatus.FAILED) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.retry), style = CTFont.ui(14), color = CTColor.text) },
                        leadingIcon = { Icon(Icons.Filled.Refresh, contentDescription = null, tint = CTColor.text) },
                        onClick = onRetry,
                    )
                }
            }
        }
    }
    }
}

/**
 * What surrounds a bubble: in selection mode a check at the leading edge and the whole row one
 * target that toggles it; otherwise a leftward swipe replies and a rightward swipe edits, each
 * if offered by the menu. The bubble trails behind the finger, revealing the action before release.
 */
@Composable
private fun BubbleFrame(
    modifier: Modifier,
    selected: Boolean?,
    onToggleSelected: () -> Unit,
    onSwipeReply: (() -> Unit)?,
    onSwipeEdit: (() -> Unit)?,
    content: @Composable (Modifier) -> Unit,
) {
    if (selected != null) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .background(if (selected) CTColor.accent.copy(alpha = 0.08f) else Color.Transparent)
                .toggleable(selected, role = Role.Checkbox, onValueChange = { onToggleSelected() }),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (selected) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                contentDescription = null,
                tint = if (selected) CTColor.accent else CTColor.textDim,
                modifier = Modifier.padding(start = CTSpace.m).size(CTIcon.nav),
            )
            Box(Modifier.weight(1f)) {
                content(Modifier)
                // Above the bubble's own gestures, so a tap anywhere toggles and nothing else.
                Box(Modifier.matchParentSize().clearAndSetSemantics {}.clickable(onClick = onToggleSelected))
            }
        }
        return
    }
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val reply by rememberUpdatedState(onSwipeReply)
    val edit by rememberUpdatedState(onSwipeEdit)
    var travel by remember { mutableFloatStateOf(0f) }
    val maxOffset = with(density) { SWIPE_MAX.toPx() }
    val commit = with(density) { SWIPE_COMMIT.toPx() }
    fun swipeOffset() = (travel * 0.5f).coerceIn(if (reply != null) -maxOffset else 0f, if (edit != null) maxOffset else 0f)
    Box(
        modifier = modifier.pointerInput(maxOffset, commit, haptics) {
            detectHorizontalDragGestures(
                onDragEnd = {
                    val action = when (swipeOffset()) {
                        in commit..maxOffset -> edit
                        in -maxOffset..-commit -> reply
                        else -> null
                    }
                    travel = 0f
                    if (action != null) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        action()
                    }
                },
                onDragCancel = { travel = 0f },
                onHorizontalDrag = { change, amount ->
                    travel += amount
                    change.consume()
                },
            )
        },
    ) {
        content(Modifier.absoluteOffset { IntOffset(swipeOffset().roundToInt(), 0) })
        val offset = swipeOffset()
        val distance = kotlin.math.abs(offset)
        if (distance > with(density) { SWIPE_INDICATOR.toPx() }) {
            val editing = offset > 0f
            Icon(
                imageVector = if (editing) Icons.Filled.Edit else Icons.AutoMirrored.Filled.Reply,
                contentDescription = null,
                tint = CTColor.accent,
                modifier = Modifier
                    .align(if (editing) AbsoluteAlignment.CenterLeft else AbsoluteAlignment.CenterRight)
                    .absolutePadding(left = if (editing) CTSpace.s else 0.dp, right = if (editing) 0.dp else CTSpace.s)
                    .size(CTIcon.row)
                    .alpha((distance / commit).coerceIn(0f, 1f)),
            )
        }
    }
}

private val SWIPE_MAX = 60.dp
private val SWIPE_COMMIT = 40.dp
private val SWIPE_INDICATOR = 10.dp

/** Canon: iOS `MessageBubbleReplyPreview` — accent rule and up to two lines. Tap jumps. */
@Composable
private fun ReplyQuoteStrip(
    label: String,
    barColor: Color,
    textColor: Color,
    onJump: () -> Unit,
    onLongPress: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onJump,
                onLongClick = onLongPress,
                onClickLabel = stringResource(R.string.jump_to_replied_message),
            )
            .padding(bottom = CTSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(
            Modifier
                .width(2.dp)
                .height(28.dp)
                .background(barColor),
        )
        Text(
            text = label,
            style = CTFont.secondary.forScriptOf(label),
            color = textColor,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = CTSpace.xs),
        )
    }
}

/**
 * iOS `deliveryStatusView`: sending — an empty circle; sent — a filled one; delivered — a green
 * check in a circle (read renders the same: iOS has no separate read mark); queued — a dim
 * clockwise arrow (iOS `arrow.clockwise`); failed — danger.
 */
@Composable
private fun DeliveryStatusIcon(status: DeliveryStatus) {
    val (icon, color) = when (status) {
        DeliveryStatus.SENDING -> Icons.Outlined.Circle to CTColor.textDim
        DeliveryStatus.SENT -> Icons.Filled.Circle to CTColor.textDim
        DeliveryStatus.DELIVERED -> Icons.Outlined.CheckCircle to SYSTEM_GREEN
        DeliveryStatus.QUEUED -> Icons.Filled.Refresh to CTColor.textDim
        DeliveryStatus.FAILED -> Icons.Filled.Error to CTColor.danger
    }
    Icon(imageVector = icon, contentDescription = null, tint = color, modifier = Modifier.size(CTIcon.caption))
}

/** iOS `Reaction.badgeOverlap` — more than the bubble's padding and the last line's glyphs. */
private val REACTION_OVERHANG = 18.dp

/** SwiftUI `.green` (dark variant 0x30D158) — iOS's "delivered" colour. */
private val SYSTEM_GREEN = CTColor.delivered

private fun formatMessageTime(timestamp: Long): String {
    val formatter = SimpleDateFormat("HH:mm", Locale.getDefault())
    return formatter.format(java.util.Date(timestamp))
}

/** Fixed, so the screenshot reference does not change with the clock: 2026-10-01 12:00 UTC. */
private const val PREVIEW_TIME = 1790856000000L

@Preview(backgroundColor = 0xFF090909, showBackground = true, widthDp = 360)
@Composable
private fun MessageBubblePreview() {
    Column(
        verticalArrangement = Arrangement.spacedBy(CTSpace.s),
        modifier = Modifier.padding(vertical = CTSpace.s),
    ) {
        MessageBubble(
            message = Message(
                id = "m1",
                chatId = "c1",
                body = "hey, are we still on for tonight?",
                isOutgoing = false,
                timestamp = PREVIEW_TIME,
            ),
        )
        MessageBubble(
            message = Message(
                id = "m2",
                chatId = "c1",
                body = "yeah, see you at 8.",
                isOutgoing = true,
                deliveryStatus = DeliveryStatus.DELIVERED,
                timestamp = PREVIEW_TIME,
            ),
        )
        MessageBubble(
            message = Message(
                id = "m3",
                chatId = "c1",
                body = "This one failed to send.",
                isOutgoing = true,
                deliveryStatus = DeliveryStatus.FAILED,
                timestamp = PREVIEW_TIME,
            ),
        )
    }
}
