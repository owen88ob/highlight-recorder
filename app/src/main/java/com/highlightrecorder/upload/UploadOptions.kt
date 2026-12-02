package com.highlightrecorder.upload

import com.highlightrecorder.network.TicketReq
import com.highlightrecorder.network.SessionOwner
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 只记录读到的源元数据。缺失时不推算、不采用录制设置冒充。 */
@Serializable
data class SourceVideoMetadata(
    val width: Int? = null,
    val height: Int? = null,
    val fps: Double? = null,
    val fpsEstimated: Boolean = false,
) {
    val shortSide: Int?
        get() = if (width != null && width > 0 && height != null && height > 0) minOf(width, height) else null
    val validFps: Double? get() = fps?.takeIf { it.isFinite() && it > 0 }
    val shortSideOptions: List<Int> get() = SHORT_SIDE_OPTIONS.filter { it <= (shortSide ?: 0) }
    val fpsOptions: List<Int> get() = FPS_OPTIONS.filter { it <= (validFps ?: 0.0) }

    companion object {
        val SHORT_SIDE_OPTIONS = listOf(480, 720, 1080, 1440, 2160)
        val FPS_OPTIONS = listOf(30, 60, 90, 120, 144, 165, 185)
    }
}

/** 用真实呈现时间戳估算,保留 59.94 等实际频率,不凑整为高一档。 */
internal fun estimateSampleFps(timesUs: List<Long>): Double? {
    val sorted = timesUs.filter { it >= 0 }.distinct().sorted()
    if (sorted.size < 12) return null
    val duration = sorted.last() - sorted.first()
    if (duration < 100_000L) return null
    return ((sorted.size - 1) * 1_000_000.0 / duration).takeIf { it.isFinite() && it in 1.0..1000.0 }
}

@Serializable
data class UploadOptions(
    val maxShortSide: Int? = null,
    val maxFps: Int? = null,
    val watermarkEnabled: Boolean = true,
) {
    fun forSource(source: SourceVideoMetadata) = copy(
        maxShortSide = maxShortSide?.takeIf { it in source.shortSideOptions },
        maxFps = maxFps?.takeIf { it in source.fpsOptions },
    )
}

/** 会话世代也参与任务标识,同账号重新登录后不继承旧会话的离线任务。 */
internal fun uploadWorkName(mediaStoreId: Long, owner: SessionOwner): String =
    "community-upload-${owner.userId}-${owner.generation}-$mediaStoreId"

/** 标签只做 trim 和精确去重,超限报错,不截断用户输入。 */
internal fun normalizeUploadTags(values: List<String>): List<String> {
    val tags = values.map { it.trim() }
    require(tags.all { it.isNotEmpty() && it.codePointCount(0, it.length) <= 20 }) { "每个标签需为 1–20 个字符" }
    val unique = tags.distinct()
    require(unique.size <= 5) { "最多添加 5 个标签，请移除后再添加" }
    return unique
}

internal fun parseUploadTags(input: String, existing: List<String> = emptyList()): List<String> = normalizeUploadTags(
    existing + input.split(',', '，', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() },
)

/** Retriever 时间使用微秒,媒体时长终点本身不含帧;预览和实际提交共用此边界。 */
internal fun lastCoverFrameTimeUs(durationMs: Long): Long =
    if (durationMs > 0) durationMs.coerceAtMost(Long.MAX_VALUE / 1000) * 1000 - 1 else 0

internal fun coverFrameTimeUs(timeSec: Double, durationMs: Long): Long {
    val requested = if (timeSec.isNaN() || timeSec <= 0) 0 else (timeSec * 1_000_000).toLong()
    return requested.coerceIn(0, lastCoverFrameTimeUs(durationMs))
}

internal fun coverPreviewDimensions(width: Int, height: Int): Pair<Int, Int> {
    if (width <= 0 || height <= 0) return 480 to 480
    val scale = minOf(1.0, 480.0 / maxOf(width, height))
    return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
}

/** 提交时生成不可变快照;重试和进程恢复始终读取同一份 WorkData。 */
@Serializable
data class UploadTaskSnapshot(
    val clientUploadId: String = "",
    val title: String,
    val description: String = "",
    val fileName: String,
    val sizeBytes: Long = 0,
    val source: SourceVideoMetadata = SourceVideoMetadata(),
    val options: UploadOptions = UploadOptions(),
    val coverTimeSec: Double = -1.0,
    val owner: SessionOwner? = null,
    val tags: List<String> = emptyList(),
) {
    fun canRunAs(userId: Int?, generation: Long): Boolean = owner?.matches(userId, generation) == true

    fun toTicket(): TicketReq {
        val safeOptions = options.forSource(source)
        return TicketReq(
            clientUploadId = clientUploadId.takeIf { it.isNotBlank() },
            title = title,
            description = description.ifBlank { null },
            width = source.width?.takeIf { it > 0 },
            height = source.height?.takeIf { it > 0 },
            fps = source.validFps,
            sizeBytes = sizeBytes.takeIf { it > 0 },
            maxShortSide = safeOptions.maxShortSide,
            maxFps = safeOptions.maxFps,
            watermarkEnabled = safeOptions.watermarkEnabled,
            tags = normalizeUploadTags(tags),
            appTranscoded = true,
        )
    }

    fun encode(): String = codec.encodeToString(this)

    companion object {
        private val codec = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun decode(value: String): UploadTaskSnapshot = codec.decodeFromString(value)
    }
}
