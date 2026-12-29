package com.highlightrecorder.buffer

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.highlightrecorder.data.FileLogger
import com.highlightrecorder.data.MaterialStore
import com.highlightrecorder.data.SaveDestination
import com.highlightrecorder.data.RecordingFiles
import kotlin.concurrent.read
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException

/** 把冻结的环形快照写入 Movies/高光回录/,两轨始终使用同一个视频 IDR 基准。 */
object ClipWriter {
    private const val TAG = "ClipWriter"
    const val SUB_DIR = "高光回录"

    class Result(
        val uri: Uri,
        val durationMs: Long,
        val sizeBytes: Long,
    )

    /**
     * 同步 IO,包含 native stop/release 与发布。取消是合作式的,抛 CancellationException。
     * shouldCancel 在写包及阶段前后检查,进入 native stop 前最后检查一次,之后不再取消。
     * onStage 每阶段及写包期间约 250ms 回调一次;stop/release/发布失败仍抛出并清理。
     * 调用方必须等此方法退出后再释放保存锁;取消不抢占 native 调用。
     * [interleaveTracks] 供同一快照的封装顺序 A/B 验证,默认仍先写视频再写音频。
     */
    @JvmOverloads
    fun write(
        context: Context,
        video: List<VideoSegment>,
        audio: List<EncodedPacket>,
        videoFormat: MediaFormat,
        audioFormat: MediaFormat?,
        shouldCancel: () -> Boolean = { false },
        onStage: (String) -> Unit = {},
        interleaveTracks: Boolean = false,
        destination: SaveDestination = SaveDestination.ALBUM,
        materialStore: MaterialStore? = null,
    ): Result = RecordingFiles.transactions.read {
        writeInternal(
            context, video, audio, videoFormat, audioFormat,
            shouldCancel, onStage, interleaveTracks, destination, materialStore,
        )
    }

    private fun writeInternal(
        context: Context,
        video: List<VideoSegment>,
        audio: List<EncodedPacket>,
        videoFormat: MediaFormat,
        audioFormat: MediaFormat?,
        shouldCancel: () -> Boolean,
        onStage: (String) -> Unit,
        interleaveTracks: Boolean,
        destination: SaveDestination,
        materialStore: MaterialStore?,
    ): Result {
        var legacyFile: File? = null
        var legacyFinal: File? = null
        var pendingUri: Uri? = null
        var privateTarget: MaterialStore.Target? = null
        var muxer: MediaMuxer? = null
        var started = false
        var committed = false
        val progress = WriteProgress(shouldCancel, onStage)

        try {
            progress.stage("prepare")
            require(video.isNotEmpty()) { "no video segments" }
            val videoPackets = PtsRebaser.rebaseVideo(video)
            require(videoPackets.isNotEmpty()) { "no decodable video packets (no keyframe in buffer)" }
            val audioPackets = if (audioFormat == null) emptyList() else PtsRebaser.rebaseAudio(audio, video)
            progress.checkCancelled()
            val name = "高光_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) +
                "_${UUID.randomUUID()}.mp4"

            // 目标创建也属于同一失败清理范围。后续保存位置扩展从这里接入。
            progress.stage("create_target")
            if (destination == SaveDestination.MATERIAL_BOX) {
                privateTarget = checkNotNull(materialStore).newTarget()
                progress.checkCancelled()
                muxer = MediaMuxer(privateTarget.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            } else if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$SUB_DIR")
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("MediaStore insert failed")
                pendingUri = uri
                progress.checkCancelled()
                val pfd = context.contentResolver.openFileDescriptor(uri, "w") ?: error("open fd failed")
                pfd.use {
                    muxer = MediaMuxer(it.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), SUB_DIR)
                check(dir.isDirectory || dir.mkdirs()) { "cannot create clip directory" }
                legacyFinal = File(dir, name)
                val file = File(dir, ".${UUID.randomUUID()}.part")
                check(file.createNewFile()) { "clip name already exists" }
                legacyFile = file
                progress.checkCancelled()
                muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            }
            progress.stage("start_muxer")
            val activeMuxer = checkNotNull(muxer)
            val videoTrack = activeMuxer.addTrack(videoFormat)
            val audioTrack = if (audioPackets.isNotEmpty() && audioFormat != null) {
                activeMuxer.addTrack(audioFormat)
            } else -1
            progress.checkCancelled()
            activeMuxer.start()
            started = true

            val info = MediaCodec.BufferInfo()
            progress.stage(if (interleaveTracks) "write_interleaved" else "write_video")
            writeOrderedPackets(videoPackets, audioPackets, interleaveTracks) { packet, isVideo ->
                if (!interleaveTracks) progress.stageIfChanged(if (isVideo) "write_video" else "write_audio")
                progress.sample()
                info.set(0, packet.size, packet.ptsUs,
                    if (isVideo && packet.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                activeMuxer.writeSampleData(if (isVideo) videoTrack else audioTrack, ByteBuffer.wrap(packet.data), info)
            }

            // 用采样尾边界而非最后一个 PTS 报时长;EOS 明确告诉 MP4 最后一帧的时长。
            val fps = runCatching { videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(30).coerceAtLeast(1)
            val videoEndUs = PtsRebaser.sampleEndUs(videoPackets, 1_000_000L / fps)
            val sampleRate = if (audioFormat != null) {
                runCatching { audioFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(44100).coerceAtLeast(1)
            } else 44100
            val audioEndUs = PtsRebaser.sampleEndUs(audioPackets, 1024L * 1_000_000 / sampleRate)
            progress.stage("finish_samples")
            info.set(0, 0, videoEndUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            activeMuxer.writeSampleData(videoTrack, ByteBuffer.allocate(0), info)
            if (audioTrack >= 0) {
                progress.checkCancelled()
                info.set(0, 0, audioEndUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                activeMuxer.writeSampleData(audioTrack, ByteBuffer.allocate(0), info)
            }
            val baseUs = video.minOf { segment ->
                segment.packets.firstOrNull { it.isKeyFrame }?.ptsUs ?: Long.MAX_VALUE
            }
            FileLogger.log(TAG, "tracks: video=${videoPackets.size} start=0 endUs=$videoEndUs " +
                "audio=${audioPackets.size} startUs=${audioPackets.firstOrNull()?.ptsUs} endUs=$audioEndUs " +
                "baseUs=$baseUs aacBoundary=whole-packet")

            // Last cancellation check is immediately before native stop. Late requests
            // cannot interrupt finalization, but stop/release/publish must all succeed.
            progress.stopMuxer { activeMuxer.stop() }
            started = false
            progress.stage("release_muxer")
            activeMuxer.release()
            muxer = null

            val durationMs = (maxOf(videoEndUs, audioEndUs) + 999L) / 1000L
            progress.stage("publish")
            val result = if (privateTarget != null) {
                val target = checkNotNull(privateTarget)
                val sizeBytes = target.sizeBytes
                target.close()
                val uri = checkNotNull(materialStore).commit(target, durationMs)
                Result(uri, durationMs, sizeBytes)
            } else if (pendingUri != null && Build.VERSION.SDK_INT >= 29) {
                val uri = checkNotNull(pendingUri)
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                check(context.contentResolver.update(uri, done, null, null) > 0) { "MediaStore publish failed" }
                Result(uri, durationMs, querySize(context, uri))
            } else {
                val file = checkNotNull(legacyFile)
                val final = checkNotNull(legacyFinal)
                check(!final.exists() && file.renameTo(final)) { "legacy clip publish failed" }
                Result(Uri.fromFile(final), durationMs, final.length())
            }
            progress.stage("complete")
            Log.i(TAG, "clip saved: ${result.uri} ${result.durationMs}ms ${result.sizeBytes}B")
            committed = true // 发布/释放完成才算成功;提交后的迟到取消按成功交付。
            return result
        } finally {
            if (muxer != null || !committed) {
                // 清理不再响应取消,onStage 失败也不能阻止删除半成品。
                runCatching { onStage("cleanup") }
                if (started) runCatching { muxer?.stop() }.onFailure { Log.w(TAG, "cleanup muxer stop", it) }
                runCatching { muxer?.release() }.onFailure { Log.w(TAG, "cleanup muxer release", it) }
                if (!committed) {
                    privateTarget?.let { target ->
                        runCatching { target.close() }
                        runCatching { checkNotNull(materialStore).discard(target) }
                    }
                    pendingUri?.let { uri ->
                        runCatching { context.contentResolver.delete(uri, null, null) }
                            .onFailure { Log.w(TAG, "cleanup pending clip", it) }
                    }
                    legacyFile?.let { file ->
                        runCatching {
                            if (file.exists() && !file.delete()) Log.w(TAG, "cleanup clip file failed: $file")
                        }.onFailure { Log.w(TAG, "cleanup clip file", it) }
                    }
                }
            }
        }
    }

    private fun querySize(context: Context, uri: Uri): Long = try {
        context.contentResolver.query(uri, arrayOf(MediaStore.Video.Media.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
    } catch (_: Throwable) {
        0L
    }
}

/** Visits existing packets without copying bytes; video wins equal-PTS ties. Inputs are PTS ordered. */
internal fun writeOrderedPackets(
    video: List<EncodedPacket>,
    audio: List<EncodedPacket>,
    interleave: Boolean,
    write: (EncodedPacket, Boolean) -> Unit,
) {
    var v = 0
    var a = 0
    while (v < video.size || a < audio.size) {
        val isVideo = v < video.size &&
            (a >= audio.size || !interleave || video[v].ptsUs <= audio[a].ptsUs)
        if (isVideo) write(video[v++], true) else write(audio[a++], false)
    }
}

/** 不依赖 Android 的取消/进度边界,方便覆盖 stop 前后取消和长写 heartbeat。 */
internal class WriteProgress(
    private val shouldCancel: () -> Boolean,
    private val onStage: (String) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var name = "prepare"
    private var lastReportNs = 0L
    private var cancellable = true

    fun checkCancelled() {
        if (cancellable && (shouldCancel() || Thread.currentThread().isInterrupted)) {
            throw CancellationException("clip write cancelled")
        }
    }

    /** Crossing this boundary suppresses cancellation, not native or publication failures. */
    fun stopMuxer(stop: () -> Unit) {
        stage("stop_muxer")
        cancellable = false
        stop()
    }

    fun stageIfChanged(value: String) {
        if (name != value) stage(value)
    }

    fun stage(value: String) {
        checkCancelled()
        name = value
        onStage(value)
        lastReportNs = nanoTime()
        checkCancelled()
    }

    fun sample() {
        checkCancelled()
        val now = nanoTime()
        if (now - lastReportNs >= 250_000_000L) {
            onStage(name)
            lastReportNs = now
            checkCancelled()
        }
    }
}
