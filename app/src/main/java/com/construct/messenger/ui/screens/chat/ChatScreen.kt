package com.construct.messenger.ui.screens.chat

import com.construct.messenger.ui.theme.forScriptOf
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.GppMaybe
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.Phone
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.data.model.DeliveryStatus
import com.construct.messenger.data.model.Message
import com.construct.messenger.media.VoiceRecorder
import com.construct.messenger.ui.components.LocalMatchedWords
import com.construct.messenger.ui.components.MediaViewingHost
import com.construct.messenger.ui.components.keepScreenOnWhileCapturing
import com.construct.messenger.ui.components.rememberMediaViewing
import com.construct.messenger.ui.components.MessageBubble
import com.construct.messenger.ui.components.MessageInputView
import com.construct.messenger.ui.components.VideoNoteActions
import com.construct.messenger.ui.components.VideoNoteUi
import com.construct.messenger.ui.components.SuspendedAccountBar
import com.construct.messenger.ui.components.VoiceComposerBar
import com.construct.messenger.ui.components.TrackPlayback
import com.construct.messenger.ui.components.VoicePlayback
import com.construct.messenger.ui.components.glassCapsule
import com.construct.messenger.ui.theme.CTColor
import com.construct.messenger.ui.theme.CTFont
import com.construct.messenger.ui.theme.CTIcon
import com.construct.messenger.ui.theme.CTLayout
import com.construct.messenger.ui.theme.CTSpace
import com.construct.messenger.viewmodel.ChatViewModel
import com.construct.messenger.viewmodel.TranscriptJump
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun ChatScreen(
    onNavigateBack: () -> Unit,
    onOpenSafetyNumbers: () -> Unit,
    onOpenProfile: () -> Unit,
    /** Another chat, opened over this one — where a forward went. */
    onOpenChat: (String) -> Unit = {},
    /** The chat went on with this account (todo 459): its screen takes this one's place. */
    onChatContinued: (String) -> Unit = {},
    viewModel: ChatViewModel = hiltViewModel(),
    /** The call log, for the calls that stand in this conversation (`CallTranscript`). */
    callsViewModel: com.construct.messenger.viewmodel.CallsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val recording = viewModel.recording.collectAsStateWithLifecycle()
    val incomingShareId by viewModel.incomingShareId.collectAsStateWithLifecycle()
    val incomingConflict by viewModel.incomingConflict.collectAsStateWithLifecycle()
    val submittingShare by viewModel.submittingShare.collectAsStateWithLifecycle()
    fun leaveChat() {
        if (incomingShareId != null) viewModel.cancelIncomingShare()
        onNavigateBack()
    }
    androidx.activity.compose.BackHandler(enabled = incomingShareId != null, onBack = ::leaveChat)
    val playing by viewModel.playing.collectAsStateWithLifecycle()
    val voiceRate by viewModel.voiceRate.collectAsStateWithLifecycle()
    val videoNote by viewModel.videoNote.collectAsStateWithLifecycle()
    val reactionRow by viewModel.reactionRow.collectAsStateWithLifecycle()
    val voiceLoading by viewModel.voiceLoading.collectAsStateWithLifecycle()
    val voiceUnavailable by viewModel.voiceUnavailable.collectAsStateWithLifecycle()
    val fileLoading by viewModel.fileLoading.collectAsStateWithLifecycle()
    val fileUnavailable by viewModel.fileUnavailable.collectAsStateWithLifecycle()
    val transcribing by viewModel.transcribing.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(Unit) {
        viewModel.transcriptionProblem.collect { android.widget.Toast.makeText(context, context.getString(it), android.widget.Toast.LENGTH_LONG).show() }
    }
    val micDenied = stringResource(R.string.voice_mic_denied)
    val noApp = stringResource(R.string.no_app_to_open)
    val tooLarge = stringResource(R.string.attachment_too_large)
    val unreadable = stringResource(R.string.attachment_unreadable)
    val shareActive = stringResource(R.string.incoming_share_finish_first)
    val suspendedText = stringResource(R.string.account_suspended)
    val isSuspended by viewModel.isSuspended.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        viewModel.attachmentProblem.collect { problem ->
            val text = when (problem) {
                ChatViewModel.AttachmentProblem.TOO_LARGE -> tooLarge
                ChatViewModel.AttachmentProblem.UNREADABLE -> unreadable
                ChatViewModel.AttachmentProblem.SHARE_ACTIVE -> shareActive
                ChatViewModel.AttachmentProblem.SUSPENDED -> suspendedText
            }
            android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    LaunchedEffect(Unit) {
        viewModel.openFile.collect { open ->
            val view = android.content.Intent(android.content.Intent.ACTION_VIEW)
                .setDataAndType(open.uri, open.mime)
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                context.startActivity(android.content.Intent.createChooser(view, null))
            } catch (e: android.content.ActivityNotFoundException) {
                android.widget.Toast.makeText(context, noApp, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
    fun startRecording() {
        if (!viewModel.startRecording()) {
            android.widget.Toast.makeText(context, micDenied, android.widget.Toast.LENGTH_LONG).show()
        }
    }
    // Asked for the first time the microphone is tapped, never before (AGENTS.md: permissions).
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRecording() else android.widget.Toast.makeText(context, micDenied, android.widget.Toast.LENGTH_LONG).show()
    }
    // A video note: the camera and the microphone, asked for the first time one is recorded.
    var recordingNote by remember { mutableStateOf(false) }
    var cameraOpen by remember { mutableStateOf(false) }
    val cameraActive = recordingNote || cameraOpen
    DisposableEffect(viewModel, cameraActive) {
        viewModel.setCameraActive(cameraActive)
        onDispose { viewModel.setCameraActive(false) }
    }
    val canOpenCamera = remember(context) {
        context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)
    }
    val cameraDenied = stringResource(R.string.chat_camera_permission_needed)
    val captureNotAttached = stringResource(R.string.chat_camera_attach_failed)
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && incomingShareId == null) cameraOpen = true
        else if (!granted) android.widget.Toast.makeText(context, cameraDenied, android.widget.Toast.LENGTH_LONG).show()
    }
    fun openCamera() {
        val permission = android.Manifest.permission.CAMERA
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) cameraOpen = true else askCamera.launch(permission)
    }
    if (incomingConflict != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = viewModel::cancelIncomingShare,
            title = { Text(stringResource(R.string.incoming_share_draft_conflict)) },
            text = { Text(stringResource(R.string.incoming_share_draft_conflict_body)) },
            confirmButton = {
                TextButton(onClick = { recordingNote = false; cameraOpen = false; viewModel.acceptIncomingShare() }) {
                    Text(stringResource(R.string.incoming_share_replace))
                }
            },
            dismissButton = {
                Column {
                    TextButton(onClick = viewModel::changeIncomingChat) { Text(stringResource(R.string.incoming_share_choose_another)) }
                    TextButton(onClick = viewModel::cancelIncomingShare) { Text(stringResource(R.string.action_cancel)) }
                }
            },
        )
    }
    val noteUnavailable = stringResource(R.string.video_note_camera_unavailable)
    val askNote = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.all { it }) recordingNote = true
        else android.widget.Toast.makeText(context, noteUnavailable, android.widget.Toast.LENGTH_LONG).show()
    }
    fun startVideoNote() {
        val needed = arrayOf(android.Manifest.permission.CAMERA, android.Manifest.permission.RECORD_AUDIO)
        val held = needed.all {
            androidx.core.content.ContextCompat.checkSelfPermission(context, it) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (held) recordingNote = true else askNote.launch(needed)
    }
    val listState = rememberLazyListState()
    // iOS `ChatViewport.mode`: following the newest message, or reading history — kept across a
    // rotation (rememberTranscriptFollow).
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val nearBottomSlack = with(androidx.compose.ui.platform.LocalDensity.current) { NEAR_BOTTOM.roundToPx() }
    // On the way to the newest message: the list moves, and nobody is reading history.
    var leaving by remember { mutableStateOf(false) }
    var following by rememberTranscriptFollow(listState, nearBottomSlack) { leaving }
    // Sending is an explicit return to the newest message, as on iOS: whoever sent something
    // means to see it land, even from deep in history.
    fun followNext() {
        following = true
        viewModel.reading.answered()
    }
    val clipboard = LocalClipboardManager.current
    var menuMessageId by remember { mutableStateOf<String?>(null) }
    // Bright for a moment while the rest is dimmed, so the eye finds what the chat was taken to.
    var pointedOut by remember { mutableStateOf<Set<String>>(emptySet()) }
    var reactingTo by remember { mutableStateOf<Message?>(null) }
    val stickersVm: com.construct.messenger.viewmodel.StickersViewModel = hiltViewModel()
    // Read so the transcript recomposes when a pack lands and an emoji becomes its picture.
    val stickerGeneration by stickersVm.generation.collectAsStateWithLifecycle()
    var pickingSticker by remember { mutableStateOf(false) }
    // The pack a tapped sticker bubble opens (todo 227): title, publisher, grid, Add/Remove.
    var packPreview by remember { mutableStateOf<com.construct.messenger.stickers.StickerReference?>(null) }
    val stickerWord = stringResource(R.string.sticker)
    val saved = stringResource(R.string.media_saved)
    val saveFailed = stringResource(R.string.media_save_failed)
    LaunchedEffect(Unit) {
        viewModel.galleryResult.collect { ok ->
            android.widget.Toast.makeText(context, if (ok) saved else saveFailed, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    LaunchedEffect(Unit) {
        viewModel.shareFile.collect { file ->
            val send = android.content.Intent(android.content.Intent.ACTION_SEND)
                .setType(file.mime)
                .putExtra(android.content.Intent.EXTRA_STREAM, file.uri)
                .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            context.startActivity(android.content.Intent.createChooser(send, null))
        }
    }
    var quoting by remember { mutableStateOf<Message?>(null) }
    // iOS `forwarding`: what the chat picker on screen will send.
    var forwarding by remember { mutableStateOf<List<Message>?>(null) }
    var forwardFailed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { viewModel.forwardFailed.collect { forwardFailed = true } }
    LaunchedEffect(Unit) {
        viewModel.savedToNotes.collect { outcome ->
            val text = when (outcome) {
                com.construct.messenger.domain.usecase.SaveToNotesUseCase.Outcome.SAVED -> R.string.notes_saved
                com.construct.messenger.domain.usecase.SaveToNotesUseCase.Outcome.SAVED_WITHOUT_FILES -> R.string.notes_saved_without_files
                com.construct.messenger.domain.usecase.SaveToNotesUseCase.Outcome.FAILED -> R.string.notes_not_saved
            }
            android.widget.Toast.makeText(context, context.getString(text), android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    // iOS `isEditMode`: a tap selects, the menu and the composer give way to the selection bar.
    var selectedIds by remember { mutableStateOf<Set<String>?>(null) }
    // Search takes the nav bar's place; the transcript stays whole and goes to the matches.
    val search by viewModel.search.state.collectAsStateWithLifecycle()
    val placed by viewModel.reading.placed.collectAsStateWithLifecycle()
    val unreadLine by viewModel.reading.unreadLine.collectAsStateWithLifecycle()
    val jump by viewModel.reading.jump.collectAsStateWithLifecycle()
    // Nothing is drawn before it is known where the chat opens: its end would show for a moment.
    val rows = if (placed) uiState.messages else emptyList()
    val today = rememberToday()
    val sections = remember(rows, unreadLine, today) { TranscriptSections(rows, unreadLine, today) }
    androidx.activity.compose.BackHandler(enabled = selectedIds != null || search != null) {
        if (selectedIds != null) selectedIds = null else viewModel.search.close()
    }
    val reactionFailed = stringResource(R.string.reaction_failed)
    LaunchedEffect(Unit) {
        viewModel.reactionFailed.collect {
            android.widget.Toast.makeText(context, reactionFailed, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    val nextAccount by viewModel.nextAccount.collectAsStateWithLifecycle()
    LaunchedEffect(nextAccount) { nextAccount?.let(onChatContinued) }

    // Visible means started, not merely composed: a chat left open behind the home screen is
    // not being read (iOS learned this the hard way — see ChatPresence).
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onShown()
                Lifecycle.Event.ON_STOP -> viewModel.onHidden()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.onHidden()
        }
    }

    LaunchedEffect(rows.size) {
        if (following && rows.isNotEmpty() && jump == null) listState.scrollToEnd(rows.lastIndex)
    }

    // The keyboard (imePadding) and a growing composer shrink the viewport, and a list keeps its
    // top: the newest message went under the keyboard until the next send (testers, 2026-10-03).
    // While following, the tail stays at the bottom through every frame of the inset — iOS gets
    // this from `.defaultScrollAnchor(.bottom)`. Reading history is left where it is.
    val lastIndex by androidx.compose.runtime.rememberUpdatedState(rows.lastIndex)
    LaunchedEffect(listState) {
        androidx.compose.runtime.snapshotFlow { listState.layoutInfo.viewportSize.height }
            .collect { if (following && lastIndex >= 0 && viewModel.reading.jump.value == null) listState.scrollToEnd(lastIndex) }
    }

    // A video note expanding in place grows downward; bring the whole of it into view once it has
    // (iOS `ChatView` `.onChange(of: VideoNotePlayback.expanded)`).
    LaunchedEffect(videoNote.expanded) {
        val key = videoNote.expanded ?: return@LaunchedEffect
        delay(VIDEO_NOTE_EXPAND_MS)
        val index = rows.indexOfFirst { it.id == key.messageId }
        val info = listState.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return@LaunchedEffect
        val viewportCenter = (info.viewportStartOffset + info.viewportEndOffset) / 2
        listState.animateScrollBy((item.offset + item.size / 2 - viewportCenter).toFloat())
    }

    // Continuous playback moved on to the next voice note: bring it into view (iOS
    // `voicePlaybackScrollTarget`), unless it already is.
    val currentRows by androidx.compose.runtime.rememberUpdatedState(rows)
    LaunchedEffect(Unit) {
        viewModel.voiceFollow.collect { id ->
            val index = currentRows.indexOfFirst { it.id == id }
            if (index >= 0 && listState.layoutInfo.visibleItemsInfo.none { it.index == index }) listState.animateScrollToItem(index)
        }
    }

    LaunchedEffect(jump, rows.isNotEmpty()) {
        val to = jump ?: return@LaunchedEffect
        if (rows.isEmpty()) return@LaunchedEffect
        val index = rows.indexOfFirst { it.id.equals(to.messageId, ignoreCase = true) }
        // The reader's finger may take the list over on the way; the jump is over then too.
        try {
            when {
                to is TranscriptJump.ToLine && to.onlyIfFollowing && !following -> Unit
                // Deleted meanwhile: a chat that opens for it opens as any other.
                index < 0 -> if (following) listState.scrollToEnd(rows.lastIndex)
                else -> {
                    if (to is TranscriptJump.ToMessage) pointedOut = setOfNotNull(rows[index].id, to.from)
                    listState.goTo(index, to)
                    following = listState.isNearBottom(nearBottomSlack)
                }
            }
        } finally {
            viewModel.reading.arrived(to)
        }
    }
    LaunchedEffect(pointedOut) {
        if (pointedOut.isEmpty()) return@LaunchedEffect
        delay(POINT_OUT_MS)
        pointedOut = emptySet()
    }
    ReportSeen(listState, viewModel.reading::noteSeen)
    val floatingDay by rememberFloatingDay(listState, sections) { !following && !leaving }

    val actionPalette = rememberChatActionPaletteHost()
    val viewing = rememberMediaViewing()
    Column(
        modifier = Modifier
            .keepScreenOnWhileCapturing(recording, camera = cameraActive)
            .fillMaxSize()
            .background(CTColor.bg)
            // Edge-to-edge (MainActivity): without these the title sits under the status bar and
            // the composer under the opaque navigation bar. navigationBars before imePadding,
            // which then pads only what the keyboard adds beyond the bar.
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
    ) {
        val openSearch = search
        if (openSearch != null) {
            ChatSearchBar(
                search = openSearch,
                onQueryChange = viewModel.search::type,
                onOlder = viewModel.search::older,
                onNewer = viewModel.search::newer,
                onClose = viewModel.search::close,
            )
        } else {
            ChatNavBar(
                title = uiState.title,
                onBack = ::leaveChat,
                onOpenProfile = onOpenProfile,
                selecting = selectedIds != null,
                onDoneSelecting = { selectedIds = null },
                onSearch = viewModel.search::open,
                onCall = com.construct.messenger.ui.screens.calls.rememberCallAction(uiState.contactId),
                onVideoCall = com.construct.messenger.ui.screens.calls.rememberCallAction(uiState.contactId, video = true),
                alerted = uiState.trustAlert != null,
                ktVerified = uiState.ktVerified,
                onVerify = onOpenSafetyNumbers,
                actionPalette = actionPalette,
            )
        }

        SecurityNoticeBanner(
            alert = uiState.trustAlert,
            contactName = uiState.contactName,
            onVerify = onOpenSafetyNumbers,
            onAcknowledge = viewModel::acknowledgeSecurityNotice,
            onHide = viewModel::hideSecurityNotice,
        )
        AtRiskSessionBanner(visible = uiState.sessionAtRisk)

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
        val callsById by callsViewModel.byId.collectAsStateWithLifecycle()
        val callBack = com.construct.messenger.ui.screens.calls.rememberCallAction(uiState.contactId)
        androidx.compose.runtime.CompositionLocalProvider(LocalMatchedWords provides search?.answered) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = listState,
            verticalArrangement = TranscriptArrangement,
        ) {
            itemsIndexed(rows, key = { _, message -> message.id }) { index, message ->
              // A mark is part of the row under it, so a row's index is its message's.
              Column {
              Column(Modifier.pointedOut(pointedOut, message.id)) {
                TranscriptMark(
                    day = sections.dayAbove(index)?.let { dayText(it) },
                    unreadLine = sections.isUnreadLine(index),
                    accountLine = sections.isAccountLine(index),
                    copyLine = sections.copyLine(index),
                    copyOf = uiState.contactName,
                )
                // A message of a type this version does not know: the row says so (todo 427).
                if (message.isUnsupported) {
                    UnsupportedMessageRow(message)
                    return@Column
                }
                if (message.isAccountRestored) {
                    AccountRestoredLine(message, uiState.contactName)
                    return@Column
                }
                // A call stands in its conversation (`CallTranscript`); the log says what it was.
                if (message.callId != null) {
                    CallTranscriptRow(message, entry = callsById[message.callId], onCallBack = callBack)
                    return@Column
                }
                val voice = message.media as? com.construct.messenger.data.model.MessageMedia.Voice
                // Settings → Transcription → automatic: a voice note is read when it comes on screen.
                if (voice != null && message.transcript == null) LaunchedEffect(message.id) { viewModel.autoTranscribe(message) }
                val voiceId = voice?.audio?.mediaId
                MessageBubble(
                    voicePlayback = if (voice == null) VoicePlayback() else VoicePlayback(
                        progress = playing?.takeIf { it.mediaId == voiceId }?.progress,
                        paused = playing?.takeIf { it.mediaId == voiceId }?.paused ?: false,
                        playingDurationMs = playing?.takeIf { it.mediaId == voiceId }?.durationMs ?: 0,
                        loading = voiceId in voiceLoading,
                        unavailable = voiceId in voiceUnavailable,
                        uploading = voiceId!!.startsWith(com.construct.messenger.util.MediaWire.LOCAL_PREFIX),
                        rate = voiceRate,
                    ),
                    onToggleVoice = { voice?.let { viewModel.toggleVoice(it, message.id) } },
                    onSeekVoice = { fraction -> voice?.let { viewModel.seekVoice(it, message.id, fraction) } },
                    onCycleVoiceRate = viewModel::cycleVoiceRate,
                    transcribing = message.id in transcribing,
                    onTranscribe = if (viewModel.canTranscribe) { { viewModel.transcribe(message) } } else null,
                    videoNote = videoNote.takeIf { it.expanded?.messageId == message.id }?.let {
                        VideoNoteUi(expanded = true, paused = it.paused, progress = it.progress, rate = it.rate)
                    } ?: VideoNoteUi(),
                    videoNoteActions = remember(message.id) {
                        val key = com.construct.messenger.media.VideoNotePlayback.Key(message.id)
                        VideoNoteActions(
                            tap = { viewModel.tapVideoNote(key, it) },
                            cycleRate = viewModel::cycleVideoNoteRate,
                            collapse = { viewModel.collapseVideoNote(key) },
                            attach = viewModel::attachVideoNote,
                            detach = viewModel::detachVideoNote,
                        )
                    },
                    fileLoading = fileLoading,
                    fileUnavailable = fileUnavailable,
                    tracks = TrackPlayback(
                        playing = playing?.let { TrackPlayback.Playing(it.mediaId, it.progress, it.durationMs, it.paused) },
                        loading = voiceLoading,
                        unavailable = voiceUnavailable,
                    ),
                    onToggleTrack = { viewModel.toggleTrack(it, message.id) },
                    onSeekTrack = { item, fraction -> viewModel.seekTrack(item, message.id, fraction) },
                    onOpenFile = viewModel::openFile,
                    loadMedia = viewModel::mediaBytes,
                    message = message,
                    isLastInGroup = sections.nextInGroup(index) == null,
                    showsStatusLine = showsStatusLine(message, sections.nextInGroup(index)),
                    replyLabel = replyLabel(message, uiState.messages),
                    onLongPress = { menuMessageId = message.id },
                    menuExpanded = menuMessageId == message.id,
                    onDismissMenu = { menuMessageId = null },
                    onReply = {
                        val sticker = message.media as? com.construct.messenger.data.model.MessageMedia.Sticker
                        viewModel.startReply(message, sticker?.let { "${it.ref.emoji} $stickerWord" })
                        menuMessageId = null
                    },
                    stickerFile = { ref -> stickerGeneration.let { stickersVm.file(ref) } },
                    onStickerMissing = stickersVm::ensure,
                    onOpenStickerPack = { packPreview = it },
                    onCopy = {
                        clipboard.setText(AnnotatedString(message.body))
                        menuMessageId = null
                    },
                    onEdit = {
                        viewModel.startEdit(message)
                        menuMessageId = null
                    },
                    onDelete = {
                        viewModel.delete(message)
                        menuMessageId = null
                    },
                    onJumpToReply = { message.replyToId?.let { viewModel.reading.show(it, from = message.id) } },
                    onReact = { emoji ->
                        viewModel.react(message, emoji)
                        menuMessageId = null
                    },
                    reactionRow = reactionRow,
                    onPickMoreReactions = {
                        reactingTo = message
                        menuMessageId = null
                    },
                    onQuoteReply = {
                        quoting = message
                        menuMessageId = null
                    },
                    mayWrite = !isSuspended,
                    onForward = if (!isSuspended && com.construct.messenger.data.model.ForwardItem.of(message) != null) {
                        {
                            forwarding = listOf(message)
                            menuMessageId = null
                        }
                    } else {
                        null
                    },
                    onSaveToNotes = if (com.construct.messenger.domain.usecase.SaveToNotesUseCase.keeps(message)) {
                        {
                            viewModel.saveToNotes(message)
                            menuMessageId = null
                        }
                    } else {
                        null
                    },
                    onSelectMessages = {
                        viewModel.search.close()
                        selectedIds = setOf(message.id)
                        menuMessageId = null
                    },
                    onViewMedia = { viewing.open(message.id, it) },
                    onRetry = {
                        viewModel.retry(message)
                        menuMessageId = null
                    },
                    selected = selectedIds?.let { message.id in it },
                    onToggleSelected = {
                        selectedIds = selectedIds?.let { if (message.id in it) it - message.id else it + message.id }
                    },
                )
              }
              if (message.endsPastAccount) AccountLine()
              }
            }
        }
        }
        FloatingDate(
            day = floatingDay?.let { dayText(it) },
            modifier = Modifier.align(Alignment.TopCenter).padding(top = CTSpace.xs),
        )
        if (!following && selectedIds == null) {
            val newBelow by viewModel.reading.newBelow.collectAsStateWithLifecycle()
            JumpToNewestButton(
                newBelow = newBelow,
                onClick = {
                    leaving = true
                    following = true
                    // Finished, or taken over by the reader's own finger.
                    scope.launch { listState.scrollToEnd(rows.lastIndex, animated = true) }.invokeOnCompletion { leaving = false }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(CTLayout.edgePad),
            )
        }
        }

        forwarding?.let { chosen ->
            ForwardPickerSheet(
                onPick = { chat ->
                    viewModel.forward(chosen, chat.contactId)
                    selectedIds = null
                    // This chat takes it at once; any other when it opens, over this one.
                    if (chat.contactId != viewModel.contactId) onOpenChat(chat.contactId)
                },
                onDismiss = { forwarding = null },
            )
        }
        if (forwardFailed) {
            com.construct.messenger.ui.components.CTConfirmDialog(
                title = stringResource(R.string.forward),
                message = stringResource(R.string.forward_failed),
                confirmLabel = stringResource(android.R.string.ok),
                dismissLabel = null,
                onConfirm = { forwardFailed = false },
                onDismiss = { forwardFailed = false },
            )
        }

        quoting?.let { target ->
            QuoteSelectionSheet(
                text = target.body,
                onConfirm = { viewModel.startReply(target, it) },
                onDismiss = { quoting = null },
            )
        }

        if (pickingSticker) {
            com.construct.messenger.ui.components.StickerPickerSheet(
                stickers = stickersVm,
                onSend = { followNext(); viewModel.sendSticker(it) },
                onDismiss = { pickingSticker = false },
            )
        }

        packPreview?.let { ref ->
            com.construct.messenger.ui.components.StickerPackPreviewSheet(
                ref = ref,
                stickers = stickersVm,
                onSend = { followNext(); viewModel.sendSticker(it) },
                onDismiss = { packPreview = null },
            )
        }

        reactingTo?.let { target ->
            com.construct.messenger.ui.components.ReactionPickerSheet(
                onPick = { viewModel.react(target, it) },
                onDismiss = { reactingTo = null },
            )
        }

        // The system photo picker: no permission, nothing but what the user picks is readable.
        val pickPhotos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) {
            viewModel.attach(it)
        }
        // The system document picker: any file, nothing else readable.
        val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
            viewModel.attachFiles(it)
        }
        var attachMenuOpen by remember { mutableStateOf(false) }
        val videoQuality by viewModel.videoQuality.collectAsStateWithLifecycle()
        // The picker hands back content URIs; their type says which are videos.
        val videoAttachments = remember(uiState.attachments, context) {
            uiState.attachments.filterTo(mutableSetOf()) { uri ->
                runCatching { context.contentResolver.getType(uri)?.startsWith("video/") == true }.getOrDefault(false)
            }
        }
        selectedIds?.let { chosen ->
            SelectionBar(
                count = chosen.size,
                onDelete = {
                    viewModel.deleteAll(chosen)
                    selectedIds = null
                },
                // In the transcript's order, whatever order they were picked in.
                onForward = { forwarding = uiState.messages.filter { it.id in chosen } },
            )
            return@Column
        }
        if (incomingShareId != null) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = CTLayout.edgePad)) {
                Text(stringResource(R.string.incoming_share_from), style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = viewModel::changeIncomingChat, enabled = !submittingShare) { Text(stringResource(R.string.incoming_share_change_chat)) }
                TextButton(onClick = viewModel::cancelIncomingShare, enabled = !submittingShare) { Text(stringResource(R.string.action_cancel)) }
            }
            if (uiState.attachments.isNotEmpty() && uiState.files.isNotEmpty()) {
                Text(stringResource(R.string.incoming_share_mixed), style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = CTLayout.edgePad, vertical = CTSpace.xs))
            }
        }
        if (isSuspended) {
            SuspendedAccountBar(deviceId = viewModel.ownDeviceId)
            return@Column
        }
        MessageInputView(
            enabled = !submittingShare,
            onMic = if (uiState.editingOriginal == null && incomingShareId == null) {
                {
                    val granted = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (granted) startRecording() else askMic.launch(android.Manifest.permission.RECORD_AUDIO)
                }
            } else {
                null
            },
            onVideoNote = if (uiState.editingOriginal == null && incomingShareId == null) ({ startVideoNote() }) else null,
            voiceBar = when (val r = recording.value) {
                is VoiceRecorder.State.Recording -> {
                    { VoiceComposerBar(true, r.durationMs, r.recent, viewModel::cancelRecording, viewModel::stopRecording) }
                }
                is VoiceRecorder.State.Recorded -> {
                    { VoiceComposerBar(false, r.durationMs, r.waveform, viewModel::cancelRecording, { followNext(); viewModel.sendRecording() }) }
                }
                VoiceRecorder.State.Idle -> null
            },
            attachments = uiState.attachments,
            videoAttachments = videoAttachments,
            videoQuality = videoQuality.takeIf { videoAttachments.isNotEmpty() },
            onVideoQuality = viewModel::setVideoQuality,
            onAttach = if (uiState.editingOriginal == null && incomingShareId == null) {
                { attachMenuOpen = true }
            } else {
                null
            },
            attachMenu = {
                // iOS `MediaPickerSheet` has Gallery and Files tabs; here the two are a menu.
                // Not focusable: a focusable popup takes focus from the field, the keyboard closes,
                // the screen resizes under the menu and it jumps — then the keyboard comes back on
                // dismiss (a tester's video, 0.23.x). So it does not catch Back either; this does.
                androidx.activity.compose.BackHandler(enabled = attachMenuOpen) { attachMenuOpen = false }
                DropdownMenu(
                    expanded = attachMenuOpen,
                    onDismissRequest = { attachMenuOpen = false },
                    properties = PopupProperties(focusable = false),
                ) {
                    if (canOpenCamera) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_camera_title), style = CTFont.ui(14), color = CTColor.text) },
                            leadingIcon = { Icon(Icons.Filled.PhotoCamera, null, tint = CTColor.text) },
                            onClick = {
                                attachMenuOpen = false
                                openCamera()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.attach_photo_video), style = CTFont.ui(14), color = CTColor.text) },
                        leadingIcon = { Icon(Icons.Filled.Image, null, tint = CTColor.text) },
                        onClick = {
                            attachMenuOpen = false
                            pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                        },
                    )
                    // iOS: stickers are the picker sheet's tab next to Gallery; here the sheet is a menu.
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.media_picker_tab_stickers), style = CTFont.ui(14), color = CTColor.text) },
                        leadingIcon = { Icon(Icons.Outlined.EmojiEmotions, null, tint = CTColor.text) },
                        onClick = {
                            attachMenuOpen = false
                            pickingSticker = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.attach_file), style = CTFont.ui(14), color = CTColor.text) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.InsertDriveFile, null, tint = CTColor.text) },
                        onClick = {
                            attachMenuOpen = false
                            pickFiles.launch(arrayOf("*/*"))
                        },
                    )
                }
            },
            files = uiState.files.map { file ->
                file.uri to if (file.sizeBytes >= 0) "${file.name} · ${android.text.format.Formatter.formatShortFileSize(context, file.sizeBytes)}" else file.name
            },
            onRemoveAttachment = viewModel::removeAttachment,
            value = uiState.draft,
            onValueChange = viewModel::onDraftChange,
            onSend = { followNext(); viewModel.send() },
            replyPreview = uiState.replyingTo?.let { reply ->
                reply.preview.ifBlank { quoteFallback(reply.mediaType, reply.videoNote) }
            },
            onCancelReply = viewModel::cancelReply,
            editingPreview = uiState.editingOriginal?.ifBlank { stringResource(R.string.photo) },
            onCancelEdit = viewModel::cancelEdit,
        )
    }
    if (recordingNote) {
        VideoNoteRecordingOverlay(
            onSend = { followNext(); viewModel.sendVideoNote(it) },
            onClose = { recordingNote = false },
        )
    }
    if (cameraOpen) {
        ChatCameraScreen(
            onCapture = { capture ->
                cameraOpen = false
                if (!viewModel.attachCapture(capture)) {
                    android.widget.Toast.makeText(context, captureNotAttached, android.widget.Toast.LENGTH_LONG).show()
                }
            },
            onClose = { cameraOpen = false },
        )
    }
    MediaViewingHost(
        viewing,
        messages = uiState.messages,
        loadVideo = viewModel::mediaBytes,
        onSave = viewModel::saveToGallery,
        onShare = viewModel::share,
    )
    ChatActionPaletteOverlay(actionPalette)
}

/**
 * What the quote strip says. The stored preview wins; otherwise the quoted row's own
 * text, if it is in this transcript; otherwise the media kind iOS sent with the quote.
 */
@Composable
private fun replyLabel(message: Message, transcript: List<Message>): String? {
    val quotedId = message.replyToId ?: return null
    val preview = message.replyPreview?.takeIf { it.isNotBlank() }
    if (preview != null) return preview
    val quoted = transcript.firstOrNull { it.id.equals(quotedId, ignoreCase = true) }
    val local = quoted?.body
    if (!local.isNullOrBlank()) return local
    // The wire names a note a video; the quoted row here knows better (iOS, locally only).
    val note = (quoted?.media as? com.construct.messenger.data.model.MessageMedia.Album)?.videoNote != null
    return quoteFallback(message.replyMediaType, note)
}

@Composable
private fun quoteFallback(mediaType: String?, videoNote: Boolean = false): String = when {
    videoNote -> stringResource(R.string.video_note)
    else -> quoteKind(mediaType)
}

@Composable
private fun quoteKind(mediaType: String?): String = when (mediaType) {
    "MEDIA_TYPE_IMAGE", "MEDIA_TYPE_ANIMATED" -> stringResource(R.string.photo)
    "MEDIA_TYPE_VIDEO" -> stringResource(R.string.video)
    "MEDIA_TYPE_AUDIO" -> stringResource(R.string.voice_message)
    "MEDIA_TYPE_FILE" -> stringResource(R.string.file_attachment)
    "MEDIA_TYPE_STICKER" -> stringResource(R.string.sticker)
    else -> stringResource(R.string.message_unavailable)
}

/**
 * iOS `Message.isLastInGroup`: a group ends where the sender changes or the next message comes
 * more than five minutes later. The gap after a bubble follows this, not whether its line shows.
 */
internal fun isLastInGroup(index: Int, messages: List<Message>): Boolean {
    val next = messages.getOrNull(index + 1) ?: return true
    val current = messages[index]
    return current.isOutgoing != next.isOutgoing || next.timestamp - current.timestamp > 5 * 60 * 1000
}

/** The message after this one in its group, or null when this one ends it. */
internal fun nextInGroup(index: Int, messages: List<Message>): Message? =
    if (isLastInGroup(index, messages)) null else messages[index + 1]

/**
 * Whether this message shows the line under its bubble: status, "edited", time.
 *
 * A group shows one line for the messages it speaks for alike. Until 2026-12-10 it showed only
 * the last, so a message that failed, followed by one that arrived, looked delivered.
 *
 * [nextInGroup] is null for the group's last. A call row is drawn without the line
 * (`CallTranscriptRow`). Android's transcript has no SYSTEM row (iOS `fromUserId == "SYSTEM"`).
 */
internal fun showsStatusLine(message: Message, nextInGroup: Message?): Boolean {
    val next = nextInGroup
    if (next == null || !next.hasStatusLine) return true
    if (message.isEdited) return true
    if (!message.isOutgoing) return false
    return when (message.deliveryStatus) {
        DeliveryStatus.FAILED, DeliveryStatus.QUEUED -> true
        DeliveryStatus.SENDING, DeliveryStatus.SENT, DeliveryStatus.DELIVERED ->
            message.deliveryStatus != next.deliveryStatus
    }
}

/** A call and the line of a restored account stand in the transcript without the time line. */
private val Message.hasStatusLine: Boolean
    get() = callId == null && !isAccountRestored

/**
 * iOS `ChatNavBarView`: a floating glass capsule — back disc, the name upper-cased and tracked
 * (tapping it opens the profile), search on the trailing side; while messages are being selected,
 * Done in its place. The call button sits before search, and only while no call is on (iOS
 * `canStartCall`).
 */
@Composable
private fun ChatNavBar(
    title: String,
    onBack: () -> Unit,
    onOpenProfile: () -> Unit,
    selecting: Boolean,
    onDoneSelecting: () -> Unit,
    onSearch: () -> Unit,
    onCall: (() -> Unit)?,
    onVideoCall: (() -> Unit)?,
    alerted: Boolean,
    ktVerified: Boolean,
    onVerify: () -> Unit,
    actionPalette: ChatActionPaletteHost,
) {
    Row(
        modifier = Modifier
            .padding(horizontal = CTSpace.s, vertical = CTSpace.xs)
            .fillMaxWidth()
            .height(CTLayout.navBarHeight)
            .glassCapsule()
            .padding(horizontal = CTSpace.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
        }
        Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title.uppercase(),
                style = CTFont.headline.forScriptOf(title),
                color = CTColor.text,
                letterSpacing = 4.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clickable(onClick = onOpenProfile)
                    .padding(vertical = 10.dp),
            )
            KtBadge(alerted = alerted, verified = ktVerified, onAlertTap = onVerify)
        }
        if (selecting) {
            TextButton(onClick = onDoneSelecting) {
                Text(stringResource(R.string.done))
            }
        } else {
            // Search, call, video call — one button, one palette (decisions/chat-header-actions-are-one-palette).
            ChatActionButton(
                actions = ChatAction.available(canCall = onCall != null && onVideoCall != null),
                host = actionPalette,
                onAction = { action ->
                    when (action) {
                        ChatAction.SEARCH -> onSearch()
                        ChatAction.CALL -> onCall?.invoke()
                        ChatAction.VIDEO_CALL -> onVideoCall?.invoke()
                    }
                },
            )
        }
    }
}

/** iOS `ChatSelectionBarView`: Delete Selected, how many are chosen, Forward — in the composer's place. */
@Composable
private fun SelectionBar(count: Int, onDelete: () -> Unit, onForward: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = CTSpace.s, vertical = 6.dp)
            .background(CTColor.bgMsg, androidx.compose.foundation.shape.RoundedCornerShape(com.construct.messenger.ui.theme.CornerRadius.small))
            .height(CTLayout.controlHeight)
            .padding(horizontal = CTLayout.edgePad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = onDelete,
            enabled = count > 0,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) {
            Text(stringResource(R.string.delete_selected).uppercase())
        }
        Spacer(Modifier.weight(1f))
        Text(
            text = androidx.compose.ui.res.pluralStringResource(R.plurals.messages_selected, count, count),
            style = CTFont.secondary,
            color = CTColor.textDim,
        )
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onForward, enabled = count > 0) {
            Text(stringResource(R.string.forward).uppercase())
        }
    }
}

/**
 * iOS `QuoteSelectionSheet`: the message's text, selectable; the selection becomes the quote of
 * the reply. A read-only field and not a `SelectionContainer` — only a field says what is selected.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun QuoteSelectionSheet(text: String, onConfirm: (String) -> Unit, onDismiss: () -> Unit) {
    var value by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(text)) }
    val selected = value.text.substring(value.selection.min, value.selection.max)
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss, containerColor = CTColor.bg) {
        Column(Modifier.padding(horizontal = CTLayout.edgePad).padding(bottom = CTSpace.l)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.select_quote), style = CTFont.headline, color = CTColor.text, modifier = Modifier.weight(1f))
                Text(
                    text = stringResource(R.string.reply_with_selection),
                    style = CTFont.headline,
                    color = if (selected.isNotBlank()) CTColor.accent else CTColor.textDim,
                    modifier = Modifier
                        .clickable(enabled = selected.isNotBlank()) {
                            onConfirm(selected)
                            onDismiss()
                        }
                        .padding(vertical = 10.dp),
                )
            }
            Text(stringResource(R.string.quote_selection_hint), style = CTFont.secondary, color = CTColor.textDim)
            Spacer(Modifier.height(CTLayout.inlinePad))
            androidx.compose.foundation.text.BasicTextField(
                value = value,
                onValueChange = { value = it.copy(text = text) },
                readOnly = true,
                textStyle = CTFont.ui(15).copy(color = CTColor.text),
                modifier = Modifier
                    .fillMaxWidth()
                    .background(CTColor.bgMsg)
                    .padding(CTSpace.m),
            )
            if (selected.isNotBlank()) {
                Spacer(Modifier.height(CTLayout.inlinePad))
                Row(Modifier.background(CTColor.bgMsg).padding(CTSpace.s), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.width(2.dp).height(28.dp).background(CTColor.accent))
                    Text(
                        text = selected,
                        style = CTFont.secondary,
                        color = CTColor.textDim,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(start = CTSpace.s),
                    )
                }
            }
        }
    }
}

private val NEAR_BOTTOM = 60.dp

/** How long a message the chat was taken to stays pointed out. */
private const val POINT_OUT_MS = 2_500L

/** The rest of the transcript meanwhile. */
private const val DIMMED = 0.48f

/** Dims the row unless [bright] is empty or names it. */
@Composable
private fun Modifier.pointedOut(bright: Set<String>, id: String): Modifier {
    val dimmed = bright.isNotEmpty() && bright.none { it.equals(id, ignoreCase = true) }
    val alpha by androidx.compose.animation.core.animateFloatAsState(if (dimmed) DIMMED else 1f, label = "pointed out")
    return graphicsLayer { this.alpha = alpha }
}

/** iOS `ChatUIConstants.VideoNote.expandDuration`: the expansion settles before the scroll. */
private const val VIDEO_NOTE_EXPAND_MS = 350L

/**
 * To the end of the last row, not its top: `scrollToItem` puts a row's top at the viewport's, and
 * a message taller than the screen then shows its beginning — the jump control stayed up.
 */
private suspend fun androidx.compose.foundation.lazy.LazyListState.scrollToEnd(lastIndex: Int, animated: Boolean = false) {
    if (lastIndex < 0) return
    if (animated) animateScrollToItem(lastIndex) else scrollToItem(lastIndex)
    val info = layoutInfo
    val last = info.visibleItemsInfo.lastOrNull { it.index == lastIndex } ?: return
    val below = (last.offset + last.size - info.viewportEndOffset).toFloat()
    if (below <= 0f) return
    if (animated) animateScrollBy(below) else scrollBy(below)
}

/**
 * Take the list to row [index]: the line to the top of the screen, a message a third down it, so
 * what was said before is in view. The way is shown when the reader asked for it from this chat.
 */
private suspend fun androidx.compose.foundation.lazy.LazyListState.goTo(index: Int, jump: TranscriptJump) {
    val above = -layoutInfo.viewportSize.height / 3
    when (jump) {
        is TranscriptJump.ToLine -> scrollToItem(index)
        is TranscriptJump.ToMessage -> if (jump.opening) scrollToItem(index, above) else animateScrollToItem(index, above)
    }
}

/**
 * Beside the name: a red shield while there is something to warn about (tap → safety numbers),
 * else an accent check when the key server's proof for their key verified.
 * **Canon:** iOS `ChatNavBarView.ktBadge`.
 */
@Composable
private fun KtBadge(alerted: Boolean, verified: Boolean, onAlertTap: () -> Unit) {
    when {
        alerted -> Box(
            modifier = Modifier
                .padding(start = CTLayout.inlinePad)
                .size(CTLayout.hitTarget * 0.7f)
                .clip(CircleShape)
                .clickable(onClickLabel = stringResource(R.string.key_change_verify), onClick = onAlertTap),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.GppMaybe,
                contentDescription = stringResource(R.string.kt_warning),
                tint = CTColor.danger,
                modifier = Modifier.size(CTLayout.navIconSize),
            )
        }
        verified -> Icon(
            Icons.Filled.CheckCircle,
            contentDescription = stringResource(R.string.kt_verified),
            tint = CTColor.accent,
            modifier = Modifier.padding(start = CTLayout.inlinePad).size(CTIcon.row),
        )
    }
}
