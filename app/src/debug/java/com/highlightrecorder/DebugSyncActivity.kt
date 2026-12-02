package com.highlightrecorder

import android.app.Activity
import android.content.Intent
import com.highlightrecorder.service.RecordingService
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioTimestamp
import com.highlightrecorder.capture.AudioSyncDiagnostics
import com.highlightrecorder.capture.SecondaryMixProbe
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import com.highlightrecorder.data.FileLogger
import kotlin.math.PI
import kotlin.math.sin

/** Debug reference source; schedules flashes from AudioTrack's monotonic timestamp.
 * Logs playback timestamps and PCM onsets to verify source phase independently.
 */
class DebugSyncActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var root: View
    private var track: AudioTrack? = null
    private var feed: Thread? = null
    private val sampleRate = 44_100
    private lateinit var pattern: ShortArray
    @Volatile private var running = false
    private var nextFlashFrame = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FileLogger.log(TAG, "create")
        val hz = intent.getIntExtra("tone_hz", 1_000).coerceIn(200, 3_000)
        val mode = intent.getStringExtra("burst_mode")
        pattern = ShortArray(sampleRate * 2) { index ->
            val frame = index / 2
            val burst = frame % sampleRate
            val burstOn = when (mode) {
                "double" -> burst < sampleRate / 20 || burst in sampleRate / 4 until sampleRate / 4 + sampleRate / 20
                "sparse" -> burst in sampleRate / 2 until sampleRate / 2 + sampleRate / 20
                else -> burst < sampleRate / 20
            }
            if (burstOn) {
                val seconds = frame.toDouble() / sampleRate
                (sin(2 * PI * hz * seconds) * 0.75 * Short.MAX_VALUE).toInt().toShort()
            } else 0
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
        root = if (intent.getBooleanExtra("motion_load", false)) DebugCaptureLoad(this) else View(this)
        root.setBackgroundColor(Color.BLACK)
        setContentView(root)
        if (intent.getBooleanExtra("aac_probe", false)) {
            Thread { DebugAacProbe.run(applicationContext) }.start()
        }
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            // Two seconds of headroom; a blocking writer keeps it topped up.
            .setBufferSizeInBytes(pattern.size * 2 * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    override fun onStart() {
        super.onStart()
        val audio = track ?: return
        running = true
        if (intent.getBooleanExtra("secondary_probe", false)) {
            SecondaryMixProbe.onSpanAppended = { startUs, frames ->
                val data = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
                repeat(frames) {
                    val value = (sin(2 * PI * 1_000 * it / sampleRate) * 0.6 * Short.MAX_VALUE).toInt().toShort()
                    data.putShort(value)
                }
                AudioSyncDiagnostics.onPcmProbe(
                    data, frames * 2, startUs + intent.getLongExtra("secondary_delay_us", 100_000L),
                    -1L, 0L, 0L, 0L,
                )
            }
        }
        AudioSyncDiagnostics.enabled = true
        handler.postDelayed({ startFeed(audio) }, intent.getLongExtra("source_delay_ms", 3_000L).coerceIn(0L, 3_000L))
        val revokeAfterMs = intent.getLongExtra("revoke_after_ms", 0L)
        if (revokeAfterMs in 1_000L..60_000L) {
            handler.postDelayed({
                if (running) startService(Intent(this, RecordingService::class.java)
                    .setAction("com.highlightrecorder.action.DIAGNOSTIC_REVOKE"))
            }, revokeAfterMs)
        }
        val baselineAfterMs = intent.getLongExtra("baseline_after_ms", 0L)
        if (baselineAfterMs in 10_000L..120_000L) {
            handler.postDelayed({
                if (running) startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_SAVE))
            }, baselineAfterMs)
        }
        val compareAfterMs = intent.getLongExtra("compare_after_ms", 0L)
        if (compareAfterMs >= 300_000L && baselineAfterMs == 0L) {
            handler.postDelayed({
                if (running) startService(Intent(this, RecordingService::class.java).setAction(RecordingService.ACTION_SAVE))
            }, 45_000L)
        }
        if (compareAfterMs in 10_000L..1_800_000L) {
            handler.postDelayed({
                if (running) startService(
                    Intent(this, RecordingService::class.java)
                        .setAction("com.highlightrecorder.action.DIAGNOSTIC_SAVE"),
                )
            }, compareAfterMs)
        }
    }

    private fun startFeed(audio: AudioTrack) {
        if (!running) return
        // Prefill before play and finish partial writes before starting the next period.
        check(audio.write(pattern, 0, pattern.size) == pattern.size)
        audio.play()
        feed = Thread {
            while (running) {
                var offset = 0
                while (running && offset < pattern.size) {
                    val written = audio.write(pattern, offset, pattern.size - offset)
                    if (written <= 0) return@Thread
                    offset += written
                }
            }
        }.apply { name = "DebugSyncAudio"; start() }

        val head = audio.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
        nextFlashFrame = (head / sampleRate + 1) * sampleRate
        handler.post(flashTick)
    }

    private val flashTick = object : Runnable {
        override fun run() {
            val audio = track
            if (!running || audio == null) return
            val timestamp = AudioTimestamp()
            if (audio.getTimestamp(timestamp)) {
                val targetNs = timestamp.nanoTime +
                    (nextFlashFrame - timestamp.framePosition) * 1_000_000_000L / sampleRate
                val nowNs = System.nanoTime()
                if (nowNs >= targetNs) {
                    if (nowNs - targetNs > 100_000_000L) {
                        // Missing a source period must not create a burst of fake events.
                        val missed = (nowNs - targetNs) / 1_000_000_000L + 1
                        FileLogger.log(TAG, "source missed periods=$missed lateNs=${nowNs - targetNs}")
                        nextFlashFrame += missed * sampleRate
                    } else {
                        nextFlashFrame += sampleRate
                        flash()
                    }
                }
            }
            handler.postDelayed(this, 2)
        }
    }

    private fun flash() {
        val audio = track
        val timestamp = AudioTimestamp()
        val timestampOk = audio?.getTimestamp(timestamp) == true
        FileLogger.log(
            TAG,
            "flash ns=${System.nanoTime()} head=${audio?.playbackHeadPosition} " +
                "timestampOk=$timestampOk frame=${timestamp.framePosition} timestampNs=${timestamp.nanoTime} " +
                "underruns=${audio?.underrunCount}",
        )
        val load = root as? DebugCaptureLoad
        if (load != null) {
            load.pulse(50L)
        } else {
            root.setBackgroundColor(Color.WHITE)
            handler.postDelayed({
                if (running) root.setBackgroundColor(Color.BLACK)
            }, 50)
        }
    }

    override fun onStop() {
        FileLogger.log(TAG, "stop")
        running = false
        AudioSyncDiagnostics.enabled = false
        SecondaryMixProbe.onSpanAppended = null
        handler.removeCallbacksAndMessages(null)
        runCatching { feed?.join(300) }
        feed = null
        runCatching { track?.pause() }
        runCatching { track?.flush() }
        super.onStop()
    }

    override fun onDestroy() {
        FileLogger.log(TAG, "destroy")
        runCatching { track?.release() }
        track = null
        super.onDestroy()
    }

    private companion object {
        const val TAG = "DebugSync"
    }
}