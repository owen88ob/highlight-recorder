package com.highlightrecorder

import android.app.Activity
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import com.highlightrecorder.data.MaterialStore
import com.highlightrecorder.data.SaveDestination
import com.highlightrecorder.data.SettingsHolder
import com.highlightrecorder.data.SettingsRepository
import kotlinx.coroutines.flow.first
import java.util.UUID
import kotlinx.coroutines.runBlocking

/** Debug-only import of an explicitly supplied synthetic content URI into private material storage. */
class DebugImportActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val source = intent.data
        Thread {
            runCatching {
                runBlocking {
                    val settings = SettingsRepository(applicationContext)
                    if (intent.getBooleanExtra("clean_sessions", false)) {
                        val sessionDir = java.io.File(filesDir, "material-box/sessions")
                        sessionDir.deleteRecursively()
                        val mediaDir = java.io.File(filesDir, "material-box/media")
                        val store = MaterialStore.get(applicationContext)
                        store.list().filter { it.name.startsWith("整局_") }.forEach { item ->
                            store.removeToTrash(item)
                            store.deletePermanently(item)
                        }
                        Log.i("DebugImport", "cleaned sessions and test full-game items")
                        return@runBlocking
                    }
                    if (intent.getBooleanExtra("full_game_trace", false)) {
                        val file = java.io.File(getExternalFilesDir(null), "highlight.log")
                        file.inputStream().bufferedReader().useLines { lines ->
                            lines.filter { it.contains("FullGameSession") }.toList().takeLast(120).forEach { Log.i("DebugImport", it) }
                        }
                        return@runBlocking
                    }
                    if (intent.getBooleanExtra("paths", false)) {
                        val external = getExternalFilesDir(null)
                        val file = java.io.File(external, "highlight.log")
                        Log.i("DebugImport", "external=$external usable=${external?.isDirectory} canWrite=${external?.canWrite()} logExists=${file.exists()} logSize=${file.length()}")
                        return@runBlocking
                    }
                    if (intent.getBooleanExtra("logs", false)) {
                        val file = java.io.File(getExternalFilesDir(null), "highlight.log")
                        file.inputStream().channel.use { channel ->
                            val bytes = java.io.ByteArrayOutputStream()
                            channel.transferTo(0, file.length(), java.nio.channels.Channels.newChannel(bytes))
                            val lines = String(bytes.toByteArray()).lines()
                            val writerFailure = lines.indexOfLast { it.contains("FullGameSession: writer failed") }
                            if (writerFailure >= 0) lines.drop(writerFailure).take(45).forEach { Log.i("DebugImport", it) }
                            val lastFailure = lines.indexOfLast { it.contains("FullGameSession: writer failed") }
                            if (lastFailure >= 0) lines.drop(lastFailure).take(60).forEach { Log.i("DebugImport", it) }
                            lines.filter { it.contains("FullGameSession") }.takeLast(60).forEach { Log.i("DebugImport", it) }
                            lines.filter {
                                (it.contains("CapturePipeline") && (it.contains("pipeline started") || it.contains("first video packet") || it.contains("audio output"))) ||
                                    (it.contains("RecordingService") && (it.contains("action=start") || it.contains("save_") || it.contains("action=stop") || it.contains("action=cleanup"))) ||
                                    (it.contains("AudioCaptureEncoder") && (it.contains("audio clock") || it.contains("startup phase") || it.contains("startup replay") || it.contains("first input")))
                            }.takeLast(80).forEach { Log.i("DebugImport", it) }
                            lines.filter { it.contains("RecordingService") && (it.contains("stop") || it.contains("action")) }
                                .takeLast(30).forEach { Log.i("DebugImport", it) }
                        }
                        return@runBlocking
                    }
                    if (intent.getBooleanExtra("save_trace", false)) {
                        val file = java.io.File(getExternalFilesDir(null), "highlight.log")
                        file.inputStream().bufferedReader().useLines { lines ->
                            lines.filter { it.contains("RecordingService") }.toList().takeLast(65).forEach { Log.i("DebugImport", it) }
                        }
                        return@runBlocking
                    }
                    if (intent.getBooleanExtra("cleanup", false)) {
                        val store = MaterialStore.get(applicationContext)
                        val item = store.getById(intent.getLongExtra("material_id", Long.MIN_VALUE))
                            ?.takeIf { it.name == "MaterialBoxE2E.mp4" }
                        if (item != null) {
                            store.removeToTrash(item)
                            Log.i("DebugImport", "synthetic material deleted=${store.deletePermanently(item)}")
                        }
                        val current = settings.settings.first()
                        SettingsHolder.current = current.copy(saveDestination = SaveDestination.ALBUM)
                        settings.update { it.copy(saveDestination = SaveDestination.ALBUM) }
                        java.io.File(getExternalFilesDir(null), "material-box-e2e.mp4").delete()
                        return@runBlocking
                    }
                    val current = settings.settings.first()
                    SettingsHolder.current = current.copy(saveDestination = SaveDestination.MATERIAL_BOX)
                    settings.update { it.copy(saveDestination = SaveDestination.MATERIAL_BOX) }
                    val stagingName = "MaterialBoxE2E-${UUID.randomUUID()}.mp4"
                    val stagingValues = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Video.Media.DISPLAY_NAME, stagingName)
                        put(android.provider.MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                        put(android.provider.MediaStore.Video.Media.RELATIVE_PATH, "Movies/高光回录")
                        put(android.provider.MediaStore.Video.Media.IS_PENDING, 1)
                    }
                    val staging = contentResolver.insert(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, stagingValues)
                        ?: error("cannot create synthetic staging")
                    try {
                        contentResolver.openOutputStream(staging, "w")?.use { output ->
                            java.io.File(getExternalFilesDir(null), "material-box-e2e.mp4").inputStream().use { input -> input.copyTo(output) }
                        } ?: error("cannot open synthetic staging")
                        contentResolver.update(staging, android.content.ContentValues().apply {
                            put(android.provider.MediaStore.Video.Media.IS_PENDING, 0)
                        }, null, null)
                        val size = contentResolver.query(staging, arrayOf(OpenableColumns.SIZE), null, null, null)
                            ?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
                        val item = MaterialStore.get(applicationContext).saveToPrivate(staging, "MaterialBoxE2E.mp4", 4_000, size)
                        contentResolver.delete(staging, null, null)
                        Log.i("DebugImport", "material id=${item?.id} size=${item?.sizeBytes} staging=$staging")
                    } catch (t: Throwable) {
                        contentResolver.delete(staging, null, null)
                        throw t
                    }
                }
            }.onFailure { Log.e("DebugImport", "synthetic import failed", it) }
            finish()
        }.start()
    }
}
