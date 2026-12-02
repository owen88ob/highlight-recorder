package com.highlightrecorder.data

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import com.highlightrecorder.buffer.FullGameIndex
import com.highlightrecorder.buffer.FullGameRecord
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Recovers sealed segments and publishes one material after a full-game session ends. */
class FullGameRepository(private val context: Context) {
    private val root = File(context.filesDir, "material-box/sessions")

    fun recoverable(includePendingConfirmation: Boolean = true): List<FullGameRecord> = root.listFiles()?.mapNotNull { dir ->
        runCatching { FullGameIndex(dir).read() }.getOrNull()
    }?.filter {
        !it.discarded &&
            it.segments.isNotEmpty() &&
            it.publishedKey == null &&
            (includePendingConfirmation || !it.pendingConfirmation)
    } ?: emptyList()

    /** 彻底舍弃未保存的整局会话分段文件，零合并耗时直接清理磁盘。 */
    suspend fun discard(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        if (sessionId.isBlank() || sessionId.contains('/') || sessionId.contains('\\') || sessionId.contains("..")) {
            return@withContext false
        }
        val sourceDir = File(root, sessionId)
        if (!sourceDir.exists()) return@withContext true
        runCatching {
            val index = FullGameIndex(sourceDir)
            val existing = runCatching { index.read() }.getOrNull()
            if (existing != null) {
                index.write(existing.copy(stopped = true, pendingConfirmation = false, discarded = true))
            }
        }
        sourceDir.deleteRecursively()
    }

    /** 清理上次被标记舍弃但未及删除完成的残余目录。 */
    fun cleanupDiscarded() {
        root.listFiles()?.forEach { dir ->
            val rec = runCatching { FullGameIndex(dir).read() }.getOrNull()
            if (rec?.discarded == true) {
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    suspend fun publish(record: FullGameRecord): VideoItem? = publishAll(record).firstOrNull()

    /**
     * Same-format runs keep the original lossless merge. A rotation creates a new video
     * format, so publish another playable volume instead of retrying an impossible merge
     * on every launch. Successfully committed volumes stay committed if a later one fails.
     */
    internal fun volumeRuns(segments: List<com.highlightrecorder.buffer.FullGameSegment>): List<List<com.highlightrecorder.buffer.FullGameSegment>> =
        segments.fold(mutableListOf<MutableList<com.highlightrecorder.buffer.FullGameSegment>>()) { groups, segment ->
            val run = groups.lastOrNull()
            if (run == null || run.last().videoFormatKey != segment.videoFormatKey) {
                groups += mutableListOf(segment)
            } else {
                run += segment
            }
            groups
        }

    suspend fun publishAll(record: FullGameRecord): List<VideoItem> = withContext(Dispatchers.IO) {
        val sourceDir = File(root, record.id)
        if (!sourceDir.isDirectory || record.segments.isEmpty()) return@withContext emptyList()
        val published = mutableListOf<VideoItem>()
        try {
            val readySegments = record.segments.filter {
                File(sourceDir, it.filename).isFile &&
                    it.filename.removePrefix("segment-").removeSuffix(".mp4").toIntOrNull() !in record.completedVolumes
            }
            if (readySegments.isEmpty()) {
                if (record.completedVolumes.isNotEmpty()) sourceDir.deleteRecursively()
                return@withContext emptyList()
            }
            val runs = volumeRuns(readySegments)
            val completed = record.completedVolumes.toMutableList()
            runs.forEachIndexed { index, segments ->
                val staging = if (segments.size == 1) null else File.createTempFile("full-game-", ".mp4", context.cacheDir)
                try {
                    val source = if (staging == null) File(sourceDir, segments.single().filename) else {
                        combine(sourceDir, segments, staging)
                        staging
                    }
                    val suffix = if (runs.size == 1) "" else "_${index + 1}of${runs.size}"
                    val item = MaterialStore.get(context).saveToPrivate(
                        Uri.fromFile(source), "整局_${record.startedAtMs}$suffix.mp4",
                        segments.sumOf { it.durationMs }, source.length(),
                    ) ?: return@withContext published
                    published += item
                    segments.forEach { File(sourceDir, it.filename).delete() }
                    completed += segments.mapNotNull {
                        it.filename.removePrefix("segment-").removeSuffix(".mp4").toIntOrNull()
                    }
                    // Commit volume identity and remaining progress before trying the next
                    // format. A restart must neither duplicate saved material nor lose it.
                    FullGameIndex(sourceDir).write(record.copy(
                        stopped = true, publishedKey = item.sourceKey,
                        pendingConfirmation = false, completedVolumes = completed.sorted(),
                    ))
                    FileLogger.log("FullGameRepository", "published volume session=${record.id} volume=${index + 1}/${runs.size}")
                } finally {
                    staging?.delete()
                }
            }
            sourceDir.deleteRecursively()
        } catch (t: Throwable) {
            FileLogger.log("FullGameRepository", "publish failed for session ${record.id}", t)
        }
        published
    }

    private fun combine(root: File, segments: List<com.highlightrecorder.buffer.FullGameSegment>, output: File) {
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var started = false
        val trackMap = mutableMapOf<String, Int>()
        var unifiedBaseUs = 0L
        try {
            segments.forEach { segment ->
                val extractor = MediaExtractor()
                extractor.setDataSource(File(root, segment.filename).absolutePath)
                val videoIndex = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                } ?: -1
                val audioIndex = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: -1
                val videoFormat = if (videoIndex >= 0) extractor.getTrackFormat(videoIndex) else null
                val audioFormat = if (audioIndex >= 0) extractor.getTrackFormat(audioIndex) else null
                if (!started) {
                    videoFormat?.let { trackMap["video"] = muxer.addTrack(it) }
                    audioFormat?.let { trackMap["audio"] = muxer.addTrack(it) }
                    muxer.start()
                    started = true
                }
                val segmentBaseUs = if (segment.startPtsUs > 0L) segment.startPtsUs else unifiedBaseUs
                var videoEnd = 0L
                var audioEnd = 0L
                if (videoIndex >= 0) {
                    extractor.selectTrack(videoIndex)
                    val videoTrack = checkNotNull(trackMap["video"])
                    videoEnd = copySamples(extractor, muxer, videoTrack, segmentBaseUs, true)
                }
                if (audioIndex >= 0) {
                    extractor.selectTrack(audioIndex)
                    val audioTrack = checkNotNull(trackMap["audio"])
                    audioEnd = copySamples(extractor, muxer, audioTrack, segmentBaseUs, false)
                }
                extractor.release()
                unifiedBaseUs = segmentBaseUs + maxOf(videoEnd, audioEnd)
            }
            if (started) muxer.stop()
        } finally {
            runCatching { muxer.release() }
        }
    }

    private fun copySamples(
        extractor: MediaExtractor, muxer: MediaMuxer, track: Int, baseUs: Long, video: Boolean,
    ): Long {
        val maxInputSize = runCatching {
            extractor.getTrackFormat(extractor.sampleTrackIndex).getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
        }.getOrDefault(1024 * 1024)
        var buffer = ByteBuffer.allocate(maxOf(maxInputSize, 4 * 1024 * 1024))
        val info = android.media.MediaCodec.BufferInfo()
        var lastUs = 0L
        var durationUs = 0L
        val sampleDurationUs = if (video) {
            1_000_000L / runCatching { extractor.getTrackFormat(extractor.sampleTrackIndex).getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(30).coerceAtLeast(1)
        } else 1024L * 1_000_000L / runCatching { extractor.getTrackFormat(extractor.sampleTrackIndex).getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(44_100).coerceAtLeast(1)
        while (true) {
            buffer.clear()
            val bytes = try {
                extractor.readSampleData(buffer, 0)
            } catch (e: IllegalArgumentException) {
                // 如果单帧超过当前缓冲(极端高码率IDR帧), 动态将缓冲扩容为两倍继续重试读取
                buffer = ByteBuffer.allocate(buffer.capacity() * 2)
                extractor.readSampleData(buffer, 0)
            }
            if (bytes < 0) break
            val pts = extractor.sampleTime + baseUs
            val flags = if (video && extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else 0
            info.set(0, bytes, pts, flags)
            muxer.writeSampleData(track, buffer, info)
            lastUs = extractor.sampleTime
            durationUs = sampleDurationUs
            extractor.advance()
        }
        return lastUs + durationUs
    }
}
