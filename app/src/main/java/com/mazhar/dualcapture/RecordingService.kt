package com.mazhar.dualcapture

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.text.SimpleDateFormat
import java.util.*

sealed interface RecState {
    data class Idle(val message: String = "") : RecState
    data class Recording(val since: Long, val warning: String = "") : RecState
    data object Busy : RecState
}

class RecordingService : LifecycleService() {
    companion object {
        val state = MutableStateFlow<RecState>(RecState.Idle())
        private const val STOP = "stop"
        fun start(c: Context, code: Int, data: Intent, preset: Int, beep: Boolean) =
            c.startForegroundService(Intent(c, RecordingService::class.java)
                .putExtra("code", code).putExtra("data", data).putExtra("preset", preset).putExtra("beep", beep))
        fun stop(c: Context) = c.startService(Intent(c, RecordingService::class.java).setAction(STOP))
    }

    private var projection: MediaProjection? = null
    private var screen: ScreenRecorder? = null
    private var face: FaceCamRecorder? = null
    private var beep = false
    private var finishing = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == STOP) finish("Saved to Movies/DualCapture")
        else if (intent != null && state.value is RecState.Idle) begin(intent)
        return START_NOT_STICKY // a consent token cannot be reused after a restart
    }

    @Suppress("DEPRECATION")
    private fun begin(intent: Intent) {
        state.value = RecState.Busy
        finishing = false
        try {
            goForeground() // must precede getMediaProjection on Android 14+
            val p = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(intent.getIntExtra("code", 0), intent.getParcelableExtra("data")!!)!!
            projection = p
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() = finish("Android ended screen capture. Files saved.")
            }, Handler(Looper.getMainLooper()))
            beep = intent.getBooleanExtra("beep", false)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            screen = ScreenRecorder(this, p, PRESETS[intent.getIntExtra("preset", 1)]) { e ->
                mainExecutor.execute { finish("Screen recording failed: ${e.message}") }
            }
            screen!!.start("Screen_$stamp.mp4")
            face = FaceCamRecorder(this) { msg ->
                (state.value as? RecState.Recording)?.let { state.value = it.copy(warning = msg) }
            }
            state.value = RecState.Recording(SystemClock.elapsedRealtime())
            face!!.start("Facecam_$stamp.mp4") {
                if (beep) lifecycleScope.launch { delay(700); tone() }
            }
        } catch (e: Exception) {
            finish("Could not start: ${e.message}")
        }
    }

    private fun goForeground() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("rec", "Recording status", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0,
            Intent(this, RecordingService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, "rec").setSmallIcon(R.drawable.ic_rec)
            .setContentTitle("DualCapture is recording").setContentText("Screen and front camera")
            .setOngoing(true).setUsesChronometer(true).addAction(0, "Stop", stop).build()
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (Build.VERSION.SDK_INT >= 30) types = types or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        ServiceCompat.startForeground(this, 1, n, types)
    }

    private fun tone() = runCatching {
        val t = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
        t.startTone(ToneGenerator.TONE_PROP_BEEP, 200)
        Handler(Looper.getMainLooper()).postDelayed({ t.release() }, 400)
    }

    private fun finish(message: String) {
        if (finishing || state.value is RecState.Idle) return
        finishing = true
        val s = screen; val f = face
        screen = null; face = null
        state.value = RecState.Busy
        lifecycleScope.launch {
            if (beep && f != null) { tone(); delay(500) }
            withContext(NonCancellable) {
                f?.stop()
                withContext(Dispatchers.IO) { runCatching { s?.stop() } }
                runCatching { projection?.stop() }
                projection = null
                state.value = RecState.Idle(message)
                ServiceCompat.stopForeground(this@RecordingService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }
}
