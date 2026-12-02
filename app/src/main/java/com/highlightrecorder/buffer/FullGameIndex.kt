package com.highlightrecorder.buffer

import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Durable metadata for a segmented full-game session. */
data class FullGameSegment(
    val filename: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val videoFormatKey: String,
    val startPtsUs: Long = 0L,
)

data class FullGameRecord(
    val id: String,
    val startedAtMs: Long,
    val stopped: Boolean,
    val segments: List<FullGameSegment>,
    val publishedKey: String? = null,
    val pendingConfirmation: Boolean = false,
    val discarded: Boolean = false,
    /** A completed, independently committed volume. Older records have an empty list. */
    val completedVolumes: List<Int> = emptyList(),
)

internal class FullGameIndex(private val root: File) {
    private val file = File(root, "session.json")
    private val lock = Any()

    fun write(record: FullGameRecord) {
        synchronized(lock) {
            val json = JSONObject()
                .put("version", 1)
                .put("id", record.id)
                .put("startedAtMs", record.startedAtMs)
                .put("stopped", record.stopped)
                .put("publishedKey", record.publishedKey)
                .put("pendingConfirmation", record.pendingConfirmation)
                .put("discarded", record.discarded)
                .put("completedVolumes", JSONArray().apply {
                    record.completedVolumes.forEach { put(it) }
                })
                .put("segments", JSONArray().apply {
                    record.segments.forEach {
                        put(JSONObject()
                            .put("filename", it.filename)
                            .put("sizeBytes", it.sizeBytes)
                            .put("durationMs", it.durationMs)
                            .put("videoFormatKey", it.videoFormatKey)
                            .put("startPtsUs", it.startPtsUs))
                    }
                })
            val temp = File(root, "session.json.new")
            temp.writeText(json.toString())
            check(temp.renameTo(file) || (file.delete() && temp.renameTo(file))) { "cannot commit full-game index" }
        }
    }

    fun read(): FullGameRecord {
        synchronized(lock) {
            val json = JSONObject(file.readText())
            require(json.getInt("version") == 1)
            val segments = json.getJSONArray("segments")
            val parsed = buildList {
                repeat(segments.length()) {
                    val item = segments.getJSONObject(it)
                    val filename = item.getString("filename")
                    require(filename.matches(Regex("segment-[0-9]+\\.mp4")))
                    add(FullGameSegment(
                        filename,
                        item.getLong("sizeBytes"),
                        item.getLong("durationMs"),
                        item.getString("videoFormatKey"),
                        item.optLong("startPtsUs", 0L),
                    ))
                }
            }
            return FullGameRecord(
                id = json.getString("id"),
                startedAtMs = json.getLong("startedAtMs"),
                stopped = json.getBoolean("stopped"),
                segments = parsed,
                publishedKey = if (json.has("publishedKey") && !json.isNull("publishedKey")) json.getString("publishedKey") else null,
                pendingConfirmation = json.optBoolean("pendingConfirmation", false),
                discarded = json.optBoolean("discarded", false),
                completedVolumes = buildList {
                    val volumes = json.optJSONArray("completedVolumes")
                    if (volumes != null) repeat(volumes.length()) {
                        val volume = volumes.optInt(it, -1)
                        if (volume >= 0) add(volume)
                    }
                },
            )
        }
    }
}
