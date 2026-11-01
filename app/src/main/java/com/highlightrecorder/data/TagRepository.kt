package com.highlightrecorder.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 本地视频标签:按 MediaStore 视频 ID 保存,标签可自定义、可筛选。 */
class TagRepository(context: Context) {
    private val prefs = context.getSharedPreferences("video_tags", Context.MODE_PRIVATE)

    fun tagsFor(videoId: Long): Set<String> {
        val raw = prefs.getString(key(videoId), null) ?: return emptySet()
        return runCatching {
            JSONArray(raw).let { arr -> (0 until arr.length()).map { arr.getString(it) }.toSet() }
        }.getOrDefault(emptySet())
    }

    suspend fun setTags(videoId: Long, tags: Set<String>) = withContext(Dispatchers.IO) {
        val normalized = tags.map { it.trim() }.filter { it.isNotEmpty() }.take(8).toSet()
        prefs.edit().putString(key(videoId), JSONArray(normalized.toList()).toString()).apply()
    }

    suspend fun addTag(videoId: Long, tag: String) {
        val clean = tag.trim().take(24)
        if (clean.isEmpty()) return
        setTags(videoId, tagsFor(videoId) + clean)
    }

    suspend fun removeTag(videoId: Long, tag: String) {
        setTags(videoId, tagsFor(videoId) - tag)
    }

    private fun key(videoId: Long) = "video_$videoId"
}
