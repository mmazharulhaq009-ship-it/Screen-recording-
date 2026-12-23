package com.mazhar.dualcapture

import android.annotation.SuppressLint
import android.provider.MediaStore
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Front camera + mic -> MP4. No Preview use case is bound, so nothing is drawn. */
class FaceCamRecorder(private val service: LifecycleService, private val onLost: (String) -> Unit) {
    private var provider: ProcessCameraProvider? = null
    private var recording: Recording? = null
    private var stopping = false
    private val done = CompletableDeferred<Unit>()

    @SuppressLint("MissingPermission")
    fun start(name: String, onStarted: () -> Unit) {
        val main = ContextCompat.getMainExecutor(service)
        val future = ProcessCameraProvider.getInstance(service)
        future.addListener({
            if (stopping) return@addListener
            runCatching {
                val recorder = Recorder.Builder().setQualitySelector(
                    QualitySelector.from(Quality.HD, FallbackStrategy.lowerQualityOrHigherThan(Quality.HD))).build()
                val capture = VideoCapture.withOutput(recorder)
                provider = future.get().also { it.bindToLifecycle(service, CameraSelector.DEFAULT_FRONT_CAMERA, capture) }
                val output = MediaStoreOutputOptions.Builder(service.contentResolver,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI).setContentValues(Storage.values(name)).build()
                recording = recorder.prepareRecording(service, output).withAudioEnabled().start(main) { e ->
                    if (e is VideoRecordEvent.Start) onStarted()
                    if (e is VideoRecordEvent.Finalize) {
                        done.complete(Unit)
                        if (!stopping) onLost("Facecam stopped (error ${e.error}). Screen is still recording.")
                    }
                }
            }.onFailure { done.complete(Unit); onLost("Camera unavailable: ${it.message}") }
        }, main)
    }

    suspend fun stop() {
        stopping = true
        val active = recording
        active?.stop()
        if (active != null) withTimeoutOrNull(5000) { done.await() }
        provider?.unbindAll()
    }
}
