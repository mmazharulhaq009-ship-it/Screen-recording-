package com.mazhar.dualcapture

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.net.Uri
import android.provider.MediaStore
import android.util.DisplayMetrics
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class Preset(val label: String, val longEdge: Int, val fps: Int, val bitrate: Int)
val PRESETS = listOf(
    Preset("720p30", 1280, 30, 6_000_000),
    Preset("1080p30", 1920, 30, 10_000_000),
    Preset("1080p60", 1920, 60, 16_000_000),
)

/** Screen video + internal (game/media) audio -> one MP4. Never touches the mic. */
class ScreenRecorder(
    private val context: Context,
    private val projection: MediaProjection,
    private val preset: Preset,
    private val onError: (Throwable) -> Unit,
) {
    @Volatile private var running = false
    @Volatile private var muxing = false
    private val tracksReady = CountDownLatch(2)
    private val threads = mutableListOf<Thread>()
    private var uri: Uri? = null
    private var display: VirtualDisplay? = null
    private lateinit var muxer: MediaMuxer
    private lateinit var video: MediaCodec
    private lateinit var audio: MediaCodec
    private lateinit var tap: AudioRecord

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun start(name: String) {
        val m = DisplayMetrics()
        context.getSystemService(DisplayManager::class.java).getDisplay(0).getRealMetrics(m)
        // Size is fixed here, which locks output orientation for the whole take.
        val scale = minOf(1f, preset.longEdge.toFloat() / maxOf(m.widthPixels, m.heightPixels))
        val w = (m.widthPixels * scale).toInt() / 16 * 16
        val h = (m.heightPixels * scale).toInt() / 16 * 16

        val vf = MediaFormat.createVideoFormat("video/avc", w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, preset.bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, preset.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }
        video = MediaCodec.createEncoderByType("video/avc")
        video.configure(vf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = video.createInputSurface()

        val pcm = AudioFormat.Builder().setSampleRate(44100)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build()
        tap = AudioRecord.Builder().setAudioFormat(pcm)
            .setAudioPlaybackCaptureConfig(capture).setBufferSizeInBytes(65536).build()
        val af = MediaFormat.createAudioFormat("audio/mp4a-latm", 44100, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        audio = MediaCodec.createEncoderByType("audio/mp4a-latm")
        audio.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

        val resolver = context.contentResolver
        uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            Storage.values(name).apply { put(MediaStore.MediaColumns.IS_PENDING, 1) })
        resolver.openFileDescriptor(uri!!, "rw")!!.use {
            muxer = MediaMuxer(it.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }

        video.start(); audio.start(); tap.startRecording()
        running = true
        display = projection.createVirtualDisplay("DualCapture", w, h, m.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null)
        threads += worker { drainVideo() }
        threads += worker { pumpAudio() }
    }

    private fun worker(block: () -> Unit) = thread {
        try { block() } catch (t: Throwable) { if (running) onError(t) }
    }

    private fun addTrack(f: MediaFormat): Int {
        val index = synchronized(this) { muxer.addTrack(f) }
        tracksReady.countDown()
        check(tracksReady.await(3, TimeUnit.SECONDS)) { "Encoder did not start" }
        synchronized(this) { if (!muxing) { muxer.start(); muxing = true } }
        return index
    }

    /** Writes one pending output; returns true at end of stream. */
    private fun drain(codec: MediaCodec, track: IntArray): Boolean {
        val info = MediaCodec.BufferInfo()
        val i = codec.dequeueOutputBuffer(info, 10_000)
        if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) track[0] = addTrack(codec.outputFormat)
        if (i < 0) return false
        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        if (!config && info.size > 0 && track[0] >= 0) synchronized(this) {
            muxer.writeSampleData(track[0], codec.getOutputBuffer(i)!!, info)
        }
        codec.releaseOutputBuffer(i, false)
        return info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
    }

    private fun drainVideo() {
        val track = intArrayOf(-1)
        var deadline = Long.MAX_VALUE
        while (System.nanoTime() < deadline) {
            if (!running && deadline == Long.MAX_VALUE) {
                video.signalEndOfInputStream()
                deadline = System.nanoTime() + 2_000_000_000
            }
            if (drain(video, track)) break
        }
    }

    private fun pumpAudio() {
        val track = intArrayOf(-1)
        val t0 = System.nanoTime() / 1000 // same clock as the video surface
        var frames = 0L
        var eosSent = false
        var deadline = Long.MAX_VALUE
        while (System.nanoTime() < deadline) {
            val i = if (eosSent) -1 else audio.dequeueInputBuffer(10_000)
            if (i >= 0) {
                val buf = audio.getInputBuffer(i)!!
                val pts = t0 + frames * 1_000_000 / 44100
                if (running) {
                    val n = tap.read(buf, minOf(buf.capacity(), 4096)).coerceAtLeast(0)
                    frames += n / 4
                    audio.queueInputBuffer(i, 0, n, pts, 0)
                } else {
                    audio.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    eosSent = true
                    deadline = System.nanoTime() + 2_000_000_000
                }
            }
            if (drain(audio, track)) break
        }
    }

    /** Blocking and safe to call after a partial start. Call off the main thread. */
    fun stop() {
        running = false
        threads.forEach { it.join(5000) }
        runCatching { display?.release() }
        runCatching { tap.stop() }; runCatching { tap.release() }
        runCatching { video.stop() }; runCatching { video.release() }
        runCatching { audio.stop() }; runCatching { audio.release() }
        val saved = muxing && runCatching { muxer.stop() }.isSuccess
        runCatching { muxer.release() }
        uri?.let {
            if (saved) context.contentResolver.update(it,
                android.content.ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            else context.contentResolver.delete(it, null, null)
        }
        uri = null
    }
}
