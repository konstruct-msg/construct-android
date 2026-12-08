package com.construct.messenger.ui.screens.chat

import android.Manifest
import android.content.pm.PackageManager
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.construct.messenger.R
import com.construct.messenger.media.CapturedChatMedia
import com.construct.messenger.media.ChatCamera
import com.construct.messenger.ui.theme.CTSpace

/** The shutter hands one finished capture to the composer. It never sends from the camera. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatCameraScreen(onCapture: (CapturedChatMedia) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val captured by rememberUpdatedState(onCapture)
    val close by rememberUpdatedState(onClose)
    val camera = remember(context, owner) { ChatCamera(context) { captured(it) } }
    val phase by camera.phase.collectAsStateWithLifecycle()
    val mode by camera.mode.collectAsStateWithLifecycle()
    val canFlip by camera.canFlip.collectAsStateWithLifecycle()
    val captureFailed by camera.captureFailed.collectAsStateWithLifecycle()
    val seconds by camera.elapsedSeconds.collectAsStateWithLifecycle()
    val preview = remember(context, camera) {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
            controller = camera.controller
        }
    }
    var streaming by remember(preview) { mutableStateOf(false) }
    var micDenied by remember { mutableStateOf(false) }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        micDenied = !granted
        if (granted) camera.startVideo()
    }

    DisposableEffect(camera, owner) {
        val lifecycle = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                camera.close()
                close()
            }
        }
        val stream = androidx.lifecycle.Observer<PreviewView.StreamState> { state ->
            streaming = state == PreviewView.StreamState.STREAMING
        }
        owner.lifecycle.addObserver(lifecycle)
        preview.previewStreamState.observe(owner, stream)
        camera.open(owner)
        onDispose {
            owner.lifecycle.removeObserver(lifecycle)
            preview.previewStreamState.removeObserver(stream)
            camera.close()
            preview.controller = null
        }
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(modifier = Modifier.fillMaxSize().keepScreenOn()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                TopAppBar(
                    title = { Text(stringResource(R.string.chat_camera_title)) },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_cancel))
                        }
                    },
                )
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    if (phase == ChatCamera.Phase.UNAVAILABLE) {
                        Text(
                            stringResource(R.string.chat_camera_unavailable),
                            modifier = Modifier.padding(CTSpace.l),
                        )
                    } else {
                        AndroidView(factory = { preview }, modifier = Modifier.fillMaxSize())
                        if (phase == ChatCamera.Phase.OPENING || (phase == ChatCamera.Phase.READY && !streaming) || phase == ChatCamera.Phase.FINALIZING) {
                            CircularProgressIndicator()
                        }
                    }
                }
                if (phase == ChatCamera.Phase.UNAVAILABLE) return@Column

                Column(
                    Modifier.fillMaxWidth().padding(CTSpace.l),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(CTSpace.s),
                ) {
                    val ready = phase == ChatCamera.Phase.READY
                    SingleChoiceSegmentedButtonRow {
                        ChatCamera.Mode.entries.forEachIndexed { index, option ->
                            SegmentedButton(
                                selected = option == mode,
                                enabled = ready,
                                onClick = { micDenied = false; camera.select(option) },
                                shape = SegmentedButtonDefaults.itemShape(index, ChatCamera.Mode.entries.size),
                                label = { Text(stringResource(if (option == ChatCamera.Mode.PHOTO) R.string.photo else R.string.video)) },
                            )
                        }
                    }
                    val problem = when {
                        micDenied -> R.string.chat_camera_microphone_needed
                        captureFailed -> R.string.chat_camera_capture_failed
                        else -> null
                    }
                    if (problem != null) {
                        Text(
                            stringResource(problem),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (phase == ChatCamera.Phase.RECORDING || phase == ChatCamera.Phase.FINALIZING) {
                        Text(DateUtils.formatElapsedTime(seconds), style = MaterialTheme.typography.labelLarge)
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(CTSpace.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (canFlip) {
                            IconButton(enabled = ready && streaming, onClick = camera::flip) {
                                Icon(Icons.Filled.Cameraswitch, contentDescription = stringResource(R.string.video_note_switch_camera))
                            }
                        }
                        Button(
                            enabled = (ready && streaming) || phase == ChatCamera.Phase.RECORDING,
                            onClick = {
                                if (phase == ChatCamera.Phase.RECORDING) {
                                    camera.stopVideo()
                                } else if (mode == ChatCamera.Mode.PHOTO) {
                                    camera.takePhoto()
                                } else if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                                    PackageManager.PERMISSION_GRANTED
                                ) {
                                    micDenied = false
                                    camera.startVideo()
                                } else microphone.launch(Manifest.permission.RECORD_AUDIO)
                            },
                        ) {
                            Text(stringResource(
                                when (phase) {
                                    ChatCamera.Phase.RECORDING, ChatCamera.Phase.FINALIZING -> R.string.voice_stop
                                    else -> if (mode == ChatCamera.Mode.PHOTO) R.string.chat_camera_take_photo else R.string.chat_camera_record_video
                                },
                            ))
                        }
                    }
                }
            }
        }
    }
}
