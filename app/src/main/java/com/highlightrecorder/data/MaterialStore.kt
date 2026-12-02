package com.highlightrecorder.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class PendingExport(val uri: Uri, val pending: Boolean, val sizeBytes: Long)

internal interface MaterialExportTarget {
    fun exists(uri: Uri): Boolean
    fun find(name: String, relativePath: String): PendingExport?
    fun create(name: String, relativePath: String): Uri?
    fun copy(source: File, uri: Uri)
    fun publish(uri: Uri, expectedBytes: Long)
    fun delete(uri: Uri)
}

private class AndroidMaterialExportTarget(private val context: Context) : MaterialExportTarget {
    override fun exists(uri: Uri): Boolean = runCatching {
        context.contentResolver.query(uri, arrayOf(MediaStore.Video.Media._ID), null, null, null)
            ?.use { it.moveToFirst() } == true
    }.getOrDefault(false)

    override fun find(name: String, relativePath: String): PendingExport? {
        if (Build.VERSION.SDK_INT < 29) return null
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.IS_PENDING,
        )
        return context.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.Video.Media.DISPLAY_NAME}=? AND ${MediaStore.Video.Media.RELATIVE_PATH}=?",
            arrayOf(name, "$relativePath/"),
            "${MediaStore.Video.Media.DATE_ADDED} DESC",
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            PendingExport(
                ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0)),
                cursor.getInt(2) != 0,
                cursor.getLong(1),
            )
        }
    }

    override fun create(name: String, relativePath: String): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
    }

    override fun copy(source: File, uri: Uri) {
        context.contentResolver.openOutputStream(uri, "w")?.use { output ->
            source.inputStream().use { input -> input.copyTo(output) }
        } ?: throw IOException("cannot open exported clip")
    }

    override fun publish(uri: Uri, expectedBytes: Long) {
        val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        check(context.contentResolver.update(uri, done, null, null) > 0) { "publish exported clip failed" }
        val actual = context.contentResolver.query(uri, arrayOf(MediaStore.Video.Media.SIZE), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else null }
        check(actual == expectedBytes) { "exported clip size mismatch: $actual != $expectedBytes" }
    }

    override fun delete(uri: Uri) {
        context.contentResolver.delete(uri, null, null)
    }
}

/** Private material storage. Only completed MP4 files receive an index entry. */
class MaterialStore internal constructor(
    private val context: Context,
    internal val index: MaterialIndex,
    private val exportTarget: MaterialExportTarget = AndroidMaterialExportTarget(context),
) {
    internal constructor(context: Context) : this(context, MaterialIndex(context))

    companion object {
        @Volatile private var instance: MaterialStore? = null
        fun get(context: Context): MaterialStore = instance ?: synchronized(this) {
            instance ?: MaterialStore(context.applicationContext).also { instance = it }
        }
    }

    private val root = File(context.filesDir, "material-box/media")
    private val exportLock = Any()

    init {
        recoverUncommittedFiles()
    }

    internal class Target(
        val key: String,
        val id: Long,
        val filename: String,
        val fileDescriptor: java.io.FileDescriptor,
        private val handle: android.os.ParcelFileDescriptor,
    ) {
        val sizeBytes get() = handle.statSize.coerceAtLeast(0L)
        fun close() = runCatching { handle.close() }
    }

    internal fun newTarget(): Target {
        if (!root.isDirectory && !root.mkdirs()) error("material directory unavailable")
        val key = index.newKey()
        val id = index.allocateId()
        val file = File(root, ".$key.part")
        val handle = android.os.ParcelFileDescriptor.open(
            file,
            android.os.ParcelFileDescriptor.MODE_CREATE or android.os.ParcelFileDescriptor.MODE_READ_WRITE,
        )
        return Target(key, id, file.name, handle.fileDescriptor, handle)
    }

    internal fun commit(target: Target, durationMs: Long): Uri {
        val file = File(root, "${target.key}.mp4")
        val part = File(root, target.filename)
        check(part.isFile) { "private staging file missing" }
        check(part.renameTo(file)) { "private clip rename failed" }
        val record = MaterialRecord(target.key, target.id, file.name, file.name, durationMs, file.length(), System.currentTimeMillis())
        try {
            index.put(record)
        } catch (t: Throwable) {
            // Keep an unfinished file out of the visible library; startup reclaims it.
            if (!file.renameTo(part)) FileLogger.log("MaterialStore", "cannot restore staging after index failure: ${target.key}", t)
            throw t
        }
        return Uri.fromFile(file)
    }

    internal fun discard(target: Target) {
        File(root, target.filename).delete()
    }

    private fun recoverUncommittedFiles() {
        root.listFiles()?.forEach { file ->
            if (file.name.matches(Regex("\\.[0-9a-fA-F-]{36}\\.part"))) {
                if (!file.delete()) FileLogger.log("MaterialStore", "unfinished private file retained: ${file.name}")
            }
        }
        index.snapshot().filter { it.deleting }.forEach { record ->
            val file = index.fileFor(record)
            if (file.exists() && !file.delete()) return@forEach
            runCatching { index.deletePermanently(record.key) }
                .onFailure { FileLogger.log("MaterialStore", "private deletion remains recoverable: ${record.key}", it) }
        }
    }

    suspend fun list(trashed: Boolean = false): List<VideoItem> = withContext(Dispatchers.IO) {
        index.snapshot()
            .filter { !it.deleting && it.isTrashed == trashed }
            .mapNotNull { item(it) }
    }

    fun get(key: String): VideoItem? = index.get(key)?.takeUnless { it.deleting }?.let { item(it) }

    fun getById(id: Long): VideoItem? = index.snapshot().firstOrNull { it.id == id && !it.deleting }?.let { item(it) }

    fun exportedUri(key: String): Uri? = index.get(key)?.exportedUri?.let { Uri.parse(it) }

    fun hasExport(uri: Uri): Boolean = index.hasEverExported(uri.toString())

    fun storageBytes(): Pair<Long, Long> {
        val used = root.listFiles()?.filter { it.isFile && it.name.matches(Regex("[0-9a-fA-F-]{36}\\.mp4")) }?.sumOf { it.length() } ?: 0L
        return used to root.usableSpace.coerceAtLeast(0L)
    }

    suspend fun saveToPrivate(uri: Uri, name: String, durationMs: Long, sizeBytes: Long): VideoItem? = withContext(Dispatchers.IO) {
        val key = index.newKey()
        val id = index.allocateId()
        val file = File(root, "$key.mp4")
        if (!root.isDirectory && !root.mkdirs()) return@withContext null
        val staging = File(root, ".$key.part")
        var published = false
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                staging.outputStream().use { output -> input.copyTo(output) }
            } ?: return@withContext null
            check(staging.length() == sizeBytes || sizeBytes <= 0L) { "source size changed" }
            check(staging.renameTo(file)) { "private clip rename failed" }
            val record = MaterialRecord(key, id, file.name, name, durationMs, file.length(), System.currentTimeMillis())
            try {
                index.put(record)
                published = true
                item(record)
            } catch (t: Throwable) {
                file.renameTo(staging)
                throw t
            }
        } catch (t: Throwable) {
            if (!published) {
                staging.delete()
                file.delete()
            }
            null
        }
    }

    /** Exporting never replaces the private item's identity or playback URI. */
    suspend fun exportToAlbum(item: VideoItem): VideoItem? = withContext(Dispatchers.IO) {
        synchronized(exportLock) { exportToAlbumLocked(item) }
    }

    private fun exportToAlbumLocked(item: VideoItem): VideoItem? {
        val record = index.get(item.sourceKey)?.takeUnless { it.deleting } ?: return null
        val source = index.fileFor(record)
        if (!source.isFile) return null
        record.exportedUri?.let { uriString ->
            val uri = Uri.parse(uriString)
            if (exportTarget.exists(uri)) return item
        }
        val op = record.exportOperation ?: UUID.randomUUID().toString()
        index.update(record.key) { it.copy(exportOperation = op) }
        if (Build.VERSION.SDK_INT < 29) return exportLegacy(record, source, op)
        val destName = "高光_$op.mp4"
        val relativePath = "${Environment.DIRECTORY_MOVIES}/${VideoRepository.MAIN_DIR}"
        var newUri: Uri? = null
        var published = false
        try {
            val found = exportTarget.find(destName, relativePath)
            val uri = found?.uri ?: exportTarget.create(destName, relativePath)?.also { newUri = it }
                ?: return null
            if (found?.pending != false || found.sizeBytes != source.length()) exportTarget.copy(source, uri)
            exportTarget.publish(uri, source.length())
            published = true
            index.update(record.key) { it.copy(exportedUri = uri.toString(), exportOperation = null) }
            return item
        } catch (t: Throwable) {
            FileLogger.log("MaterialStore", "export failed key=${record.key}", t)
            // Only a row created by this invocation may be removed. A published clip
            // or a recovered pending row is retained and found by the operation UUID.
            if (!published && newUri != null && record.exportedUri == null) runCatching { exportTarget.delete(newUri!!) }
            return null
        }
    }

    private fun exportLegacy(record: MaterialRecord, source: File, op: String): VideoItem? {
        @Suppress("DEPRECATION")
        val directory = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), VideoRepository.MAIN_DIR)
        if (!directory.isDirectory && !directory.mkdirs()) return null
        val target = File(directory, "高光_$op.mp4")
        val staging = File(directory, ".$op.part")
        return try {
            if (!target.isFile || target.length() != source.length()) {
                source.copyTo(staging, overwrite = true)
                check(staging.length() == source.length()) { "legacy export size mismatch" }
                check(staging.renameTo(target)) { "legacy export rename failed" }
            }
            index.update(record.key) { it.copy(exportedUri = Uri.fromFile(target).toString(), exportOperation = null) }
            get(record.key)
        } catch (t: Throwable) {
            FileLogger.log("MaterialStore", "legacy export failed key=${record.key}", t)
            staging.delete()
            null
        }
    }

    fun removeToTrash(item: VideoItem): Boolean = index.remove(item.sourceKey) != null

    fun restore(item: VideoItem): Boolean = index.update(item.sourceKey) { it.copy(trashedAtMs = 0L) } != null

    /**
     * 清理超过 [days] 天且从未导出到相册的素材。
     * 若素材已被用户导出到系统相册，则认为已经安全备份，不作自动清除。
     * @return 自动清理的素材数量
     */
    suspend fun purgeUnexportedExpired(days: Int): Int = withContext(Dispatchers.IO) {
        if (days <= 0) return@withContext 0
        val now = System.currentTimeMillis()
        var count = 0
        val candidates = index.snapshot().filter {
            !it.deleting && !it.isTrashed && it.exportedUri == null &&
                (now - it.createdAtMs > days * 86_400_000L)
        }
        candidates.forEach { record ->
            item(record)?.let { videoItem ->
                if (deletePermanently(videoItem)) count++
            }
        }
        count
    }

    /** 重命名素材项名称(原子持久化到索引)。 */
    fun rename(item: VideoItem, newName: String): Boolean {
        val clean = newName.trim().ifBlank { return false }
        val record = index.update(item.sourceKey) { it.copy(name = clean) }
        return record != null
    }

    /** Mark deletion durably before touching the file, so an interrupted delete never reappears as a clip. */
    fun deletePermanently(item: VideoItem): Boolean {
        val record = index.get(item.sourceKey) ?: return false
        if (index.update(record.key) { it.copy(deleting = true) } == null) return false
        val file = index.fileFor(record)
        if (file.exists() && !file.delete()) return false
        return runCatching { index.deletePermanently(record.key) }.getOrElse {
            FileLogger.log("MaterialStore", "private deletion will resume at startup: ${record.key}", it)
            false
        }
    }

    private fun item(record: MaterialRecord): VideoItem? {
        val file = index.fileFor(record)
        if (!file.isFile) return null
        return VideoItem(
            id = record.id,
            uri = Uri.fromFile(file),
            name = record.name,
            durationMs = record.durationMs,
            sizeBytes = file.length(),
            dateAddedSec = record.createdAtMs / 1000,
            trashedAtMs = record.trashedAtMs,
            filePath = file.absolutePath,
            sourceKey = record.key,
            source = VideoItem.Source.MATERIAL,
        )
    }
}
