package com.highlightrecorder.data

import android.content.Context
import androidx.core.util.AtomicFile
import java.net.URI
import java.io.File
import java.util.UUID
import org.json.JSONObject

/** One private media item. IDs are persistent aliases, never MediaStore row IDs. */
internal data class MaterialRecord(
    val key: String,
    val id: Long,
    val filename: String,
    val name: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val createdAtMs: Long,
    val trashedAtMs: Long = 0L,
    val exportedUri: String? = null,
    val exportOperation: String? = null,
    val deleting: Boolean = false,
) {
    val isTrashed get() = trashedAtMs > 0L
}

internal interface MaterialIndexStorage {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
}

private class AtomicMaterialIndexStorage(private val file: File) : MaterialIndexStorage {
    private val atomic = AtomicFile(file)

    override fun read(): ByteArray? {
        val backup = File(file.parentFile, "${file.name}.bak")
        if (!file.exists() && !backup.exists()) return null
        return atomic.readFully()
    }

    override fun write(bytes: ByteArray) {
        val output = atomic.startWrite()
        try {
            output.write(bytes)
            output.flush()
            atomic.finishWrite(output)
        } catch (t: Throwable) {
            atomic.failWrite(output)
            throw t
        }
    }
}

/**
 * Versioned material index. A candidate snapshot is persisted before replacing memory,
 * so a failed disk write cannot leave the process disagreeing with its durable state.
 */
internal class MaterialIndex private constructor(
    private val filesDir: File,
    private val storage: MaterialIndexStorage,
) {
    constructor(context: Context) : this(
        context.filesDir,
        AtomicMaterialIndexStorage(File(context.filesDir, "material-box/index.json")),
    )

    internal constructor(root: File, storage: MaterialIndexStorage, testOnly: Boolean = true) : this(root, storage)

    private val lock = Any()
    private var loaded = false
    private var nextId = -1L
    private val entries = LinkedHashMap<String, MaterialRecord>()
    private val exportedUris = LinkedHashSet<String>()

    fun snapshot(): List<MaterialRecord> = synchronized(lock) {
        ensureLoaded()
        entries.values.toList()
    }

    /** 检查给定 URI 是否曾作为素材导出到系统相册。无论私有原片是否已在软件中删除，导出的相册副本始终永久记录为已导出，绝对独立。 */
    fun hasEverExported(uri: String): Boolean = synchronized(lock) {
        ensureLoaded()
        uri in exportedUris
    }

    fun get(key: String): MaterialRecord? = synchronized(lock) {
        ensureLoaded()
        entries[key]
    }

    fun put(record: MaterialRecord) = synchronized(lock) {
        ensureLoaded()
        validate(record)
        require(entries.values.none { it.id == record.id && it.key != record.key })
        if (record.exportedUri != null) exportedUris.add(record.exportedUri)
        val candidate = LinkedHashMap(entries).apply { this[record.key] = record }
        persistLocked(candidate, nextId)
    }

    fun remove(key: String): MaterialRecord? = synchronized(lock) {
        ensureLoaded()
        val old = entries[key] ?: return null
        val tombstone = old.copy(trashedAtMs = if (old.trashedAtMs > 0) old.trashedAtMs else System.currentTimeMillis())
        val candidate = LinkedHashMap(entries).apply { this[key] = tombstone }
        persistLocked(candidate, nextId)
        tombstone
    }

    fun deletePermanently(key: String): Boolean = synchronized(lock) {
        ensureLoaded()
        if (key !in entries) return false
        val candidate = LinkedHashMap(entries).apply { remove(key) }
        persistLocked(candidate, nextId)
        true
    }

    fun update(key: String, transform: (MaterialRecord) -> MaterialRecord): MaterialRecord? = synchronized(lock) {
        ensureLoaded()
        val old = entries[key] ?: return null
        val updated = transform(old)
        require(updated.key == key && updated.id == old.id) { "material identity is immutable" }
        validate(updated)
        if (updated.exportedUri != null) exportedUris.add(updated.exportedUri)
        val candidate = LinkedHashMap(entries).apply { this[key] = updated }
        persistLocked(candidate, nextId)
        updated
    }

    fun allocateId(): Long = synchronized(lock) {
        ensureLoaded()
        val id = nextId
        val following = if (nextId == Long.MIN_VALUE) Long.MAX_VALUE else nextId - 1
        if (following == Long.MAX_VALUE) error("material id space exhausted")
        persistLocked(LinkedHashMap(entries), following)
        id
    }

    fun newKey(): String = UUID.randomUUID().toString()

    fun fileFor(record: MaterialRecord): File {
        require(record.filename.matches(Regex("[A-Za-z0-9_-]+\\.mp4")))
        return File(File(filesDir, "material-box/media"), record.filename)
    }

    private fun ensureLoaded() {
        if (loaded) return
        val raw = storage.read()?.let { String(it, Charsets.UTF_8) } ?: run {
            loaded = true
            return
        }
        val candidate = LinkedHashMap<String, MaterialRecord>()
        val json = runCatching { JSONObject(raw) }.getOrElse { throw IllegalStateException("material index unreadable", it) }
        if (json.getInt("version") != 1) throw IllegalStateException("unsupported material index")
        val following = json.optLong("nextId", -1L).coerceAtMost(-1L)
        val arr = json.getJSONArray("items")
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val record = MaterialRecord(
                key = item.getString("key"),
                id = item.getLong("id"),
                filename = item.getString("filename"),
                name = item.getString("name"),
                durationMs = item.getLong("durationMs"),
                sizeBytes = item.getLong("sizeBytes"),
                createdAtMs = item.getLong("createdAtMs"),
                trashedAtMs = item.optLong("trashedAtMs", 0L),
                exportedUri = if (item.has("exportedUri")) item.getString("exportedUri") else null,
                exportOperation = if (item.has("exportOperation")) item.getString("exportOperation") else null,
                deleting = item.has("deleting") && item.getBoolean("deleting"),
            )
            validate(record)
            require(record.id < 0 && candidate.values.none { it.id == record.id }) { "duplicate material identity" }
            require(candidate.put(record.key, record) == null) { "duplicate material key" }
        }
        // Loading also happens only after the complete candidate has been validated.
        entries.clear()
        entries.putAll(candidate)
        exportedUris.clear()
        val exportsArr = json.optJSONArray("exportedUris")
        if (exportsArr != null) {
            for (i in 0 until exportsArr.length()) {
                val u = exportsArr.optString(i)
                if (u.isNotBlank()) exportedUris.add(u)
            }
        }
        candidate.values.mapNotNull { it.exportedUri }.forEach { exportedUris.add(it) }
        nextId = following
        loaded = true
    }

    private fun persistLocked(candidate: LinkedHashMap<String, MaterialRecord>, followingId: Long) {
        storage.write(encode(candidate, followingId))
        entries.clear()
        entries.putAll(candidate)
        nextId = followingId
    }

    private fun encode(candidate: LinkedHashMap<String, MaterialRecord>, followingId: Long): ByteArray {
        val json = JSONObject()
            .put("version", 1)
            .put("nextId", followingId)
            .put("items", org.json.JSONArray().apply {
                candidate.values.forEach { record ->
                    put(JSONObject().apply {
                        put("key", record.key)
                        put("id", record.id)
                        put("filename", record.filename)
                        put("name", record.name)
                        put("durationMs", record.durationMs)
                        put("sizeBytes", record.sizeBytes)
                        put("createdAtMs", record.createdAtMs)
                        put("trashedAtMs", record.trashedAtMs)
                        if (record.exportedUri != null) put("exportedUri", record.exportedUri)
                        if (record.exportOperation != null) put("exportOperation", record.exportOperation)
                        if (record.deleting) put("deleting", true)
                    })
                }
            })
            .put("exportedUris", org.json.JSONArray().apply {
                exportedUris.forEach { put(it) }
            })
        return json.toString().toByteArray(Charsets.UTF_8)
    }

    private fun validate(record: MaterialRecord) {
        require(record.key.matches(Regex("[0-9a-fA-F-]{36}"))) { "invalid material key" }
        require(record.id < 0 && record.filename == "${record.key}.mp4") { "invalid material identity" }
        require(record.durationMs >= 0 && record.sizeBytes >= 0 && record.createdAtMs >= 0) { "invalid material metadata" }
        require(record.exportedUri?.let { isOwnedMediaUri(it) } != false) { "unexpected exported media URI" }
        fileFor(record)
    }

    companion object {
        fun isOwnedMediaUri(value: String): Boolean = runCatching {
            val uri = URI(value)
            if (uri.scheme == "file") {
                val path = uri.path ?: return false
                val inOwnedDirectory = path.contains("/${VideoRepository.MAIN_DIR}/") ||
                    path.contains("/${VideoRepository.TRASH_DIR}/")
                return path.startsWith("/storage/") && inOwnedDirectory &&
                    path.substringAfterLast('/').matches(Regex("高光_[0-9a-fA-F-]{36}\\.mp4"))
            }
            if (uri.scheme != "content" || uri.authority != "media") return false
            val segments = uri.path.split('/').filter { it.isNotEmpty() }
            return segments.size >= 2 && segments[0] in setOf("internal", "external") &&
                segments[1] == "video" && (segments.size == 2 || segments[2] == "media") &&
                segments.last().toLongOrNull() != null
        }.getOrDefault(false)
    }
}
