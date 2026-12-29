package com.highlightrecorder.data

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.work.WorkManager
import com.highlightrecorder.upload.UploadScheduler
import com.highlightrecorder.upload.UploadWorker
import java.io.File
import java.nio.file.Files
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.write
import kotlinx.coroutines.runBlocking

/** A read lease spans native muxing/copy, rename and index commit. */
internal object RecordingFiles {
    val transactions = ReentrantReadWriteLock(true)
    private val sessions = mutableSetOf<String>()
    @Synchronized fun claim(id: String) {
        sessions.add(id)
    }

    @Synchronized fun release(id: String) {
        sessions.remove(id)
    }

    fun cleanSessions(root: File, cleaner: TransientCacheCleaner) {
        // IDs are claimed before mkdir and never reused. New directories cannot enter this listing.
        cleaner.children(root) { synchronized(this) { it.name !in sessions } }
    }
}

internal class TransientCacheCleaner {
    var files = 0
        private set
    var bytes = 0L
        private set
    var failures = 0
        private set

    fun children(root: File, eligible: (File) -> Boolean) {
        if (!root.exists() || root.canonicalFile != root.absoluteFile) return
        val children = root.listFiles() ?: run {
            failures++
            return
        }
        children.filter(eligible).forEach(::remove)
    }

    private fun remove(file: File) {
        val link = Files.isSymbolicLink(file.toPath())
        if (!link && file.isDirectory) {
            children(file) { true }
            if (!file.delete()) failures++
        } else {
            val size = if (link) 0 else file.length()
            if (file.delete()) {
                files++
                bytes += size
            } else {
                failures++
            }
        }
    }

    fun cleanMedia(root: File, indexed: () -> Set<String>) {
        RecordingFiles.transactions.write { media(root, indexed()) }
    }

    private fun media(root: File, indexed: Set<String>) = children(root) {
        it.isFile && it.name !in indexed && it.extension in setOf("tmp", "part", "mp4")
    }

    fun cache(root: File) {
        children(root) {
            it.isFile && (it.extension in setOf("part", "tmp") ||
                (it.name.startsWith("full-game-") && it.extension == "mp4"))
        }
        synchronized(VideoThumbnailDiskCache.writeLock) {
            children(File(root, "video-thumbnails-v1")) { it.name.startsWith(".thumbnail-") && it.extension == "tmp" }
        }
    }

    fun uploads(root: File, pending: Set<String>) {
        children(File(root, "upload-pending")) { file ->
            pending.none { file.name == it || file.name.startsWith("$it.") } &&
                !(pending.isNotEmpty() && file.name.startsWith("manifest-"))
        }
        if (pending.isEmpty()) children(File(root, "oss-record")) { true }
    }

    @Suppress("DEPRECATION")
    private fun album(context: Context) {
        val relative = "${Environment.DIRECTORY_MOVIES}/${VideoRepository.MAIN_DIR}/"
        if (Build.VERSION.SDK_INT < 29) {
            children(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES).canonicalFile, VideoRepository.MAIN_DIR)) {
                it.isFile && it.name.matches(Regex("\\.[0-9a-fA-F-]{36}\\.part"))
            }
            return
        }
        val collection = MediaStore.setIncludePending(MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
        val where = "owner_package_name=? AND relative_path=? AND is_pending=1"
        val args = arrayOf(context.packageName, relative)
        val resolver = context.contentResolver
        resolver.query(collection, arrayOf("_id", "_size"), where, args, null)?.use { rows ->
            while (rows.moveToNext()) {
                val uri = ContentUris.withAppendedId(collection, rows.getLong(0))
                if (resolver.delete(uri, where, args) == 1) {
                    files++
                    bytes += rows.getLong(1)
                }
            }
        }
    }

    companion object {
        fun run(context: Context, reason: String) {
            val cleaner = TransientCacheCleaner()
            fun attempt(name: String, action: () -> Unit) {
                runCatching(action).onFailure {
                    cleaner.failures++
                    FileLogger.log("TransientCacheCleaner", "$reason: $name", it)
                }
            }
            attempt("sessions") {
                RecordingFiles.cleanSessions(File(context.filesDir.canonicalFile, "material-box/sessions"), cleaner)
            }
            attempt("media") {
                val store = MaterialStore.get(context)
                cleaner.cleanMedia(File(context.filesDir.canonicalFile, "material-box/media")) {
                    store.index.snapshot().map { it.filename }.toSet()
                }
            }
            attempt("album") { RecordingFiles.transactions.write { cleaner.album(context) } }
            attempt("cache") {
                (listOf(context.cacheDir) + context.externalCacheDirs.filterNotNull()).distinct().forEach { cleaner.cache(it.canonicalFile) }
            }
            attempt("uploads") {
                runBlocking {
                    UploadScheduler.withEnqueueLock {
                        val work = WorkManager.getInstance(context).getWorkInfosByTag(UploadWorker::class.java.name)
                            .get().filterNot { it.state.isFinished }
                        val names = work.map { info ->
                            info.tags.singleOrNull { it.startsWith(UploadScheduler.CACHE_TAG) }
                                ?.removePrefix(UploadScheduler.CACHE_TAG) ?: return@withEnqueueLock
                        }
                        cleaner.uploads(context.cacheDir.canonicalFile, names.toSet())
                    }
                }
            }
            FileLogger.log("TransientCacheCleaner", "$reason files=${cleaner.files} bytes=${cleaner.bytes} failures=${cleaner.failures}")
        }
    }
}
