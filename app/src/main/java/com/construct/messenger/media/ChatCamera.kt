package com.construct.messenger.media

import android.annotation.SuppressLint
import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.video.AudioConfig
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.construct.messenger.diagnostics.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** In-chat camera. There is one writer and one unfinished capture; callbacks run on main. */
internal class ChatCamera(context: Context, private val onCapture: (CapturedChatMedia) -> Unit) {
    enum class Mode(val useCase: Int) { PHOTO(CameraController.IMAGE_CAPTURE), VIDEO(CameraController.VIDEO_CAPTURE) }
    enum class Phase { OPENING, READY, MAKING_PHOTO, RECORDING, FINALIZING, UNAVAILABLE }

    private val context = context.applicationContext
    private val executor = ContextCompat.getMainExecutor(context)
    val controller = LifecycleCameraController(context).apply { setEnabledUseCases(Mode.PHOTO.useCase) }
    private val _mode = MutableStateFlow(Mode.PHOTO)
    val mode = _mode.asStateFlow()
    private val _phase = MutableStateFlow(Phase.OPENING)
    val phase = _phase.asStateFlow()
    private val _canFlip = MutableStateFlow(false)
    val canFlip = _canFlip.asStateFlow()
    private val _captureFailed = MutableStateFlow(false)
    val captureFailed = _captureFailed.asStateFlow()
    private val _elapsedSeconds = MutableStateFlow(0L)
    val elapsedSeconds = _elapsedSeconds.asStateFlow()
    private var recording: Recording? = null
    private var pending: CapturedChatMedia? = null
    private var closed = false

    fun open(owner: LifecycleOwner) {
        val future = controller.initializationFuture
        future.addListener({
            if (closed) return@addListener
            try {
                future.get()
                val back = controller.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)
                val front = controller.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                check(back || front) { "no capture camera" }
                controller.cameraSelector = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                controller.bindToLifecycle(owner)
                _canFlip.value = back && front
                _phase.value = Phase.READY
            } catch (e: Exception) {
                Log.w(TAG, "camera unavailable", e)
                _phase.value = Phase.UNAVAILABLE
            }
        }, executor)
    }

    fun select(mode: Mode) {
        if (_phase.value != Phase.READY || mode == _mode.value) return
        _captureFailed.value = !configure { controller.setEnabledUseCases(mode.useCase) }
        if (!_captureFailed.value) _mode.value = mode
    }

    fun flip() {
        if (_phase.value != Phase.READY || !_canFlip.value) return
        val current = controller.cameraSelector
        _captureFailed.value = !configure {
            controller.cameraSelector =
                if (current == CameraSelector.DEFAULT_BACK_CAMERA) CameraSelector.DEFAULT_FRONT_CAMERA
                else CameraSelector.DEFAULT_BACK_CAMERA
        }
    }

    private inline fun configure(action: () -> Unit): Boolean = try {
        action()
        true
    } catch (e: Exception) {
        Log.w(TAG, "camera adjustment failed", e)
        false
    }

    fun takePhoto() = begin(Mode.PHOTO, Phase.MAKING_PHOTO) { shot ->
        val options = ImageCapture.OutputFileOptions.Builder(shot.file).build()
        controller.takePicture(options, executor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) = finish(shot, true)
            override fun onError(error: ImageCaptureException) {
                Log.w(TAG, "still capture failed", error)
                finish(shot, false)
            }
        })
    }

    @SuppressLint("MissingPermission") // The camera screen requests RECORD_AUDIO on tapping Record.
    fun startVideo() = begin(Mode.VIDEO, Phase.RECORDING) { shot ->
        _elapsedSeconds.value = 0
        val options = FileOutputOptions.Builder(shot.file).setFileSizeLimit(PickedFiles.MAX_BYTES).build()
        recording = controller.startRecording(options, AudioConfig.create(true), executor) { event ->
            when (event) {
                is VideoRecordEvent.Status ->
                    _elapsedSeconds.value = event.recordingStats.recordedDurationNanos / 1_000_000_000L
                is VideoRecordEvent.Finalize -> {
                    val usable = !event.hasError() || event.error == VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED
                    if (!usable && !closed) Log.w(TAG, "video capture failed: ${event.error}")
                    finish(shot, usable)
                }
            }
        }
    }

    fun stopVideo() {
        val current = recording ?: return
        if (_phase.value != Phase.RECORDING) return
        _phase.value = Phase.FINALIZING
        current.stop()
    }

    private inline fun begin(mode: Mode, busy: Phase, start: (CapturedChatMedia) -> Unit) {
        if (closed || _phase.value != Phase.READY || _mode.value != mode) return
        _captureFailed.value = false
        _phase.value = busy
        val shot = try {
            CapturedChatMedia.create(context, mode == Mode.VIDEO)
        } catch (e: Exception) {
            Log.w(TAG, "capture file unavailable", e)
            _captureFailed.value = true
            _phase.value = Phase.READY
            return
        }
        pending = shot
        try {
            start(shot)
        } catch (e: Exception) {
            Log.w(TAG, "camera did not capture", e)
            finish(shot, false)
        }
    }

    private fun finish(shot: CapturedChatMedia, usable: Boolean) {
        if (pending !== shot) return
        pending = null
        recording = null
        if (closed || !usable || shot.file.length() <= 0L) {
            shot.discard()
            if (!closed) {
                _captureFailed.value = true
                _phase.value = Phase.READY
            }
        } else {
            // Clear ownership before the callback dismisses the camera. The composer owns the file.
            onCapture(shot)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        // Some devices finish writing after stop/unbind. Remove the output now and again in the
        // callback; it will never be attached after this lifecycle has closed.
        try {
            recording?.stop()
            controller.unbind()
        } finally {
            pending?.discard()
        }
    }

    private companion object {
        const val TAG = "ChatCamera"
    }
}
