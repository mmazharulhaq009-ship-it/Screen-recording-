package com.mazhar.dualcapture

import android.Manifest.permission.*
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.*
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    var library by remember { mutableStateOf(false) }
                    Column(Modifier.safeDrawingPadding().padding(20.dp)) {
                        TextButton({ library = !library }) { Text(if (library) "Back to recorder" else "Recordings") }
                        if (library) Library() else Home()
                    }
                }
            }
        }
    }

    @Composable
    private fun Home() {
        val state by RecordingService.state.collectAsState()
        var preset by remember { mutableIntStateOf(1) }
        var beep by remember { mutableStateOf(true) }
        var note by remember { mutableStateOf("") }
        var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
        LaunchedEffect(Unit) { while (true) { now = SystemClock.elapsedRealtime(); delay(500) } }

        val consent = rememberLauncherForActivityResult(StartActivityForResult()) { r ->
            val data = r.data
            if (r.resultCode == RESULT_OK && data != null)
                RecordingService.start(this, r.resultCode, data, preset, beep)
            else note = "Screen capture was not allowed."
        }
        fun askProjection() {
            val m = getSystemService(MediaProjectionManager::class.java)
            consent.launch(if (Build.VERSION.SDK_INT >= 34)
                m.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                else m.createScreenCaptureIntent())
        }
        val permissions = rememberLauncherForActivityResult(RequestMultiplePermissions()) {
            if (listOf(CAMERA, RECORD_AUDIO).all { p -> checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED })
                askProjection()
            else note = "Allow camera and microphone in Settings to record."
        }

        Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(16.dp), Alignment.CenterHorizontally) {
            val rec = state as? RecState.Recording
            val secs = rec?.let { ((now - it.since) / 1000).coerceAtLeast(0) } ?: 0
            Text("%02d:%02d:%02d".format(secs / 3600, secs / 60 % 60, secs % 60), fontSize = 56.sp)
            val gb = Storage.freeBytes() / 1e9
            Text("%.1f GB free".format(gb))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PRESETS.forEachIndexed { i, p ->
                    FilterChip(preset == i, { preset = i }, { Text(p.label) }, enabled = state is RecState.Idle)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Sync beep  "); Switch(beep, { beep = it }, enabled = state is RecState.Idle)
            }
            Button({
                note = ""
                if (gb < 0.5) note = "Free at least 0.5 GB first."
                else permissions.launch(if (Build.VERSION.SDK_INT >= 33)
                    arrayOf(CAMERA, RECORD_AUDIO, POST_NOTIFICATIONS) else arrayOf(CAMERA, RECORD_AUDIO))
            }, enabled = state is RecState.Idle) { Text("Start recording") }
            OutlinedButton({ RecordingService.stop(this@MainActivity) }, enabled = rec != null) { Text("Stop") }
            Text(rec?.warning ?: (state as? RecState.Idle)?.message.orEmpty())
            Text(note, color = MaterialTheme.colorScheme.error)
        }
    }

    @Composable
    private fun Library() {
        var clips by remember { mutableStateOf(Storage.list(this)) }
        var doomed by remember { mutableStateOf<Clip?>(null) }
        if (clips.isEmpty()) Text("No recordings yet. Record a take and it appears here.")
        fun open(action: String, c: Clip) {
            val i = Intent(action).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (action == Intent.ACTION_SEND) i.setType("video/mp4").putExtra(Intent.EXTRA_STREAM, c.uri)
            else i.setDataAndType(c.uri, "video/mp4")
            runCatching { startActivity(Intent.createChooser(i, c.name)) }
        }
        LazyColumn {
            items(clips) { c ->
                Column(Modifier.padding(vertical = 8.dp)) {
                    Text(c.name); Text("${c.bytes / 1_000_000} MB")
                    Row {
                        TextButton({ open(Intent.ACTION_VIEW, c) }) { Text("Play") }
                        TextButton({ open(Intent.ACTION_SEND, c) }) { Text("Share / export") }
                        TextButton({ doomed = c }) { Text("Delete") }
                    }
                }
            }
        }
        doomed?.let { c ->
            AlertDialog({ doomed = null },
                confirmButton = { TextButton({
                    runCatching { contentResolver.delete(c.uri, null, null) }
                    clips = Storage.list(this); doomed = null
                }) { Text("Delete") } },
                dismissButton = { TextButton({ doomed = null }) { Text("Keep") } },
                text = { Text("Delete ${c.name}? This cannot be undone.") })
        }
    }
}
