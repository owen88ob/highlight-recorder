package com.highlightrecorder.buffer

import android.content.Context
import android.media.MediaFormat
import com.highlightrecorder.data.FileLogger
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Independent full-game capture with bounded memory and durable completed segments. */
class FullGameSession(
    context: Context,
    private val scope: CoroutineScope,
    private val onError: (String) -> Unit,
    private val onSpaceCheck: () -> Boolean,
    private val onCompleted: (FullGameSession) -> Unit = {},
    private val segmentIntervalUs: Long = 60_000_000L,
) {
    val id: String = UUID.randomUUID().toString()
    private val root = File(context.filesDir, "material-box/sessions/$id")
    private val queue = SessionPacketQueue()
    private var writer: SessionSegmentWriter? = null
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private var videoFormatKey = ""
    private var audioFormatKey = ""
    private var segmentIndex = 0
    private var writerJob: Job? = null
    private val startedAtMs = System.currentTimeMillis()
    private val startedAtNs = System.nanoTime()
    private val totalBytes = AtomicLong(0)
    private val currentBytes = AtomicLong(0)
    private val completedSegments = mutableListOf<FullGameSegment>()
    @Volatile private var pendingVideoFormat: MediaFormat? = null
    @Volatile private var pendingAudioFormat: MediaFormat? = null
    @Volatile private var pendingFormat = false
    @Volatile private var stopping = false
    @Volatile private var closed = false
    @Volatile var pendingConfirmation = false
    @Volatile private var lastProgressNs = 0L
    private var sessionFirstBaseUs: Long? = null
    private var spaceCheckCounter = 0L

    val isActive: Boolean get() = !closed && !stopping
    val elapsedSeconds: Long get() = (System.nanoTime() - startedAtNs) / 1_000_000_000L
    val bytesWritten: Long get() = totalBytes.get() + currentBytes.get()

    fun start(videoFormat: MediaFormat, audioFormat: MediaFormat?) {
        check(!root.exists() && root.mkdirs()) { "cannot create full-game session directory" }
        this.videoFormat = videoFormat
        this.audioFormat = audioFormat
        this.videoFormatKey = formatKey(videoFormat, false)
        this.audioFormatKey = audioFormat?.let { formatKey(it, true) }.orEmpty()
        persistIndex()
        writerJob = scope.launch { drain() }
        FileLogger.log("FullGameSession", "started id=$id video=$videoFormatKey audio=$audioFormatKey")
    }

    fun onVideo(packet: EncodedPacket): Boolean = offer(packet, true)
    fun onAudio(packet: EncodedPacket): Boolean = offer(packet, false)

    private fun offer(packet: EncodedPacket, video: Boolean): Boolean {
        if (!isActive) return false
        val accepted = queue.offer(packet, video)
        if (!accepted) failSafely("整局写入跟不上，正在安全结束；回录继续")
        // 关键帧日志不在此处记录:offer 运行在 MediaCodec 编码器回调线程且持 snapshotLock,
        // 同步磁盘 IO 会阻塞输出缓冲归还→输入面背压→SurfaceFlinger 合成受阻→前台游戏掉帧、整局更卡。
        // 改由 drain() 在写盘线程记录(见下),回调线程只做有界队列入队这一纯内存操作。
        return accepted
    }

    /** A format change must never be written into a segment created with another format. */
    fun replaceFormat(videoFormat: MediaFormat, audioFormat: MediaFormat?) {
        pendingVideoFormat = videoFormat
        pendingAudioFormat = audioFormat
        pendingFormat = true
        // The writer closes the old muxer before using the new format on its own thread.
    }

    private fun failSafely(message: String) {
        if (stopping) return
        stopping = true
        queue.close()
        onError(message)
        persistIndex()
    }

    private fun drain() {
        try {
            while (true) {
                val next = queue.take() ?: break
                val packet = next.packet
                if (pendingFormat && (!next.video || packet.isKeyFrame)) {
                    closeSegment()
                    videoFormat = pendingVideoFormat
                    audioFormat = pendingAudioFormat
                    videoFormatKey = formatKey(requireNotNull(videoFormat), false)
                    audioFormatKey = audioFormat?.let { formatKey(it, true) }.orEmpty()
                    pendingFormat = false
                    writer = null
                }
                if (next.video && packet.isKeyFrame && writer?.shouldRotate(packet.ptsUs, segmentIntervalUs) == true) {
                    val splitPts = packet.ptsUs
                    while (true) {
                        val peek = queue.peek() ?: break
                        if (!peek.video && peek.packet.ptsUs < splitPts) {
                            val audio = queue.take() ?: break
                            writer?.writeAudio(audio.packet)
                        } else {
                            break
                        }
                    }
                    closeSegment()
                }
                if (writer == null) {
                    if (!next.video || !packet.isKeyFrame) continue
                    val vf = checkNotNull(videoFormat) { "full-game video format unavailable" }
                    writer = SessionSegmentWriter(File(root, "part-$segmentIndex.part"), vf, audioFormat)
                }
                // 关键帧诊断日志在写盘线程记录(原本在编码器回调线程持锁同步写盘,会背压前台游戏)。
                if (next.video && packet.isKeyFrame) {
                    FileLogger.log("FullGameSession", "keyframe writing id=$id ptsUs=${packet.ptsUs} segment=$segmentIndex dropped=${queue.droppedPackets}")
                }
                if (next.video) writer?.writeVideo(packet) else writer?.writeAudio(packet)
                if (++spaceCheckCounter % 300L == 0L && !onSpaceCheck()) failSafely("空间不足，正在安全结束整局；已完成分段保留")
                val now = System.nanoTime()
                if (now - lastProgressNs >= 10_000_000_000L) {
                    lastProgressNs = now
                    currentBytes.set(writer?.writtenBytes ?: 0L)
                    FileLogger.log("FullGameSession", "progress id=$id bytes=${totalBytes.get() + currentBytes.get()} segments=$segmentIndex dropped=${queue.droppedPackets}")
                }
            }
        } catch (t: Throwable) {
            FileLogger.log("FullGameSession", "writer failed id=$id", t)
            onError("整局写入失败，正在安全收尾；回录继续")
        } finally {
            runCatching { closeSegment() }.onFailure { FileLogger.log("FullGameSession", "final segment close failed", it) }
            stopping = true
            runCatching { persistIndex() }
            closed = true
        }
    }

    private fun closeSegment() {
        val active = writer ?: return
        var step = "metadata"
        FileLogger.log("FullGameSession", "closing segment id=$id index=$segmentIndex")
        val currentVideoFormat = videoFormat
        val currentAudioFormat = audioFormat
        val currentVideoKey = videoFormatKey
        val currentAudioKey = audioFormatKey
        try {
            step = "close_writer"
            active.close()
            step = "snapshot"
            val metadata = active.snapshot()
            if (sessionFirstBaseUs == null) sessionFirstBaseUs = metadata.baseUs
            val segmentStartUs = (metadata.baseUs - (sessionFirstBaseUs ?: 0L)).coerceAtLeast(0L)
            step = "rename"
            val part = File(root, metadata.filename)
            val completed = File(root, "segment-$segmentIndex.mp4")
            check(part.renameTo(completed)) { "cannot commit full-game segment" }
            FileLogger.log("FullGameSession", "segment committed id=$id index=$segmentIndex bytes=${completed.length()} startPtsUs=$segmentStartUs")
            val durationMs = (maxOf(metadata.videoEndUs, metadata.audioEndUs) + 999L) / 1000L
            completedSegments += FullGameSegment(completed.name, completed.length(), durationMs, currentVideoKey, segmentStartUs)
            totalBytes.addAndGet(completed.length())
            segmentIndex++
            videoFormat = currentVideoFormat
            audioFormat = currentAudioFormat
            videoFormatKey = currentVideoKey
            audioFormatKey = currentAudioKey
            step = "persist_index"
            persistIndex()
        } catch (t: Throwable) {
            FileLogger.log("FullGameSession", "segment close step=$step id=$id index=$segmentIndex", t)
            throw t
        } finally {
            writer = null
        }
    }

    fun requestStop(pendingConfirm: Boolean = false, discardQueued: Boolean = false) {
        pendingConfirmation = pendingConfirm
        if (closed) return
        stopping = true
        queue.close(discardQueued)
    }

    suspend fun awaitClosed() {
        writerJob?.join()
        onCompleted(this)
    }

    private fun persistIndex() {
        FullGameIndex(root).write(
            FullGameRecord(id, startedAtMs, stopping, completedSegments.toList(), pendingConfirmation = pendingConfirmation),
        )
    }

    companion object {
        private fun formatKey(format: MediaFormat, audio: Boolean): String = buildString {
            append(if (audio) "audio" else "video").append(':')
            append(runCatching { format.getString(MediaFormat.KEY_MIME) }.getOrNull().orEmpty())
            if (audio) {
                append(':').append(runCatching { format.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(0))
                append(':').append(runCatching { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(0))
            } else {
                append(':').append(runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0))
                append(':').append(runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0))
            }
        }
    }
}
