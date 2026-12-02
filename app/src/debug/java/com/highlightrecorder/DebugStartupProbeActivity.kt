package com.highlightrecorder

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import com.highlightrecorder.data.AudioSource
import com.highlightrecorder.service.RecordingService
import com.highlightrecorder.data.SettingsRepository
import com.highlightrecorder.data.SettingsHolder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** Debug-only launch ordering: projection service and tone source start together. */
class DebugStartupProbeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.highlightrecorder.data.FileLogger.log("DebugStartup", "create")
        if (savedInstanceState != null) {
            finish()
            return
        }
        if (savedInstanceState == null) {
            if (intent.getBooleanExtra("force_mixed", false) || intent.getBooleanExtra("material_save", false) || intent.getBooleanExtra("long_run", false)) {
                val repository = SettingsRepository(applicationContext)
                runBlocking {
                    val current = repository.settings.first()
                    val updated = current.copy(
                        audioSource = if (intent.getBooleanExtra("force_mixed", false)) AudioSource.INTERNAL_AND_MIC else current.audioSource,
                        saveDestination = if (intent.getBooleanExtra("material_save", false)) com.highlightrecorder.data.SaveDestination.MATERIAL_BOX else current.saveDestination,
                        rewindSeconds = when {
                            intent.getBooleanExtra("material_save", false) -> 10
                            intent.getBooleanExtra("long_run", false) -> 45
                            else -> current.rewindSeconds
                        },
                        resolutionShortEdge = if (intent.getBooleanExtra("long_run", false)) 1080 else current.resolutionShortEdge,
                        frameRate = if (intent.getBooleanExtra("long_run", false)) 60 else current.frameRate,
                        videoBitrateBps = if (intent.getBooleanExtra("long_run", false)) 16_000_000 else current.videoBitrateBps,
                        videoMime = if (intent.getBooleanExtra("long_run", false)) "video/avc" else current.videoMime,
                        audioOffsetMs = if (intent.getBooleanExtra("long_run", false)) 0 else current.audioOffsetMs,
                    )
                    SettingsHolder.current = updated
                    repository.update { updated }
                }
            }
            val manager = getSystemService(MediaProjectionManager::class.java)
            val projectionIntent = if (intent.getBooleanExtra("single_app", false) && android.os.Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForUserChoice())
            } else if (intent.getBooleanExtra("full_screen", false) && android.os.Build.VERSION.SDK_INT >= 34) {
                manager.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                @Suppress("DEPRECATION")
                manager.createScreenCaptureIntent()
            }
            startActivityForResult(projectionIntent, 72)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 72) return
        if (resultCode == RESULT_OK && data != null) {
            startForegroundService(Intent(this, RecordingService::class.java).apply {
                action = RecordingService.ACTION_START
                putExtra(RecordingService.EXTRA_RESULT_CODE, resultCode)
                putExtra(RecordingService.EXTRA_RESULT_DATA, data)
            })
            startActivity(Intent(this, DebugSyncActivity::class.java).apply {
                putExtra("source_delay_ms", 0L)
                putExtra("compare_after_ms", intent.getLongExtra("compare_after_ms", 12000L))
                putExtra("motion_load", intent.getBooleanExtra("motion_load", false))
                putExtra("source_delay_ms", intent.getLongExtra("source_delay_ms", 0L))
            })
        }
        finish()
    }
}
