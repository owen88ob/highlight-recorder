package com.highlightrecorder.buffer

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import com.highlightrecorder.data.FileLogger
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One independently decodable full-game segment. The writer owns the muxer until
 * stop/release returns; no caller may delete or publish the file while it is active.
 */
class SessionSegmentWriter(
    private val file: File,
    private val videoFormat: MediaFormat,
    private val audioFormat: MediaFormat?,
) : Closeable {
    private var muxer: MediaMuxer? = null
    private var videoTrack = -1
    private var audioTrack = -1
    private var started = false
    private var baseUs: Long? = null
    private var lastVideoUs = 0L
    private var lastAudioUs = 0L
    private var videoPackets = 0L
    private var audioPackets = 0L
    private var lastVideoKeyframeUs = 0L
    var writtenBytes = 0L
        private set

    fun writeVideo(packet: EncodedPacket) {
        if (baseUs == null) {
            require(packet.isKeyFrame) { "segment must start with IDR" }
            baseUs = packet.ptsUs
            val m = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            videoTrack = m.addTrack(videoFormat)
            audioTrack = audioFormat?.let { m.addTrack(it) } ?: -1
            m.start()
            started = true
            lastVideoKeyframeUs = packet.ptsUs
        }
        val ptsUs = packet.ptsUs - checkNotNull(baseUs)
        check(ptsUs >= lastVideoUs || videoPackets == 0L) { "video PTS must be ordered" }
        writeSample(videoTrack, packet, ptsUs, true)
        lastVideoUs = ptsUs
        videoPackets++
        writtenBytes += packet.size
        if (packet.isKeyFrame) lastVideoKeyframeUs = packet.ptsUs
    }

    fun writeAudio(packet: EncodedPacket) {
        val base = baseUs ?: return
        if (audioTrack < 0) return
        val ptsUs = packet.ptsUs - base
        if (ptsUs < 0) return
        check(ptsUs >= lastAudioUs || audioPackets == 0L) { "audio PTS must be ordered" }
        writeSample(audioTrack, packet, ptsUs, false)
        lastAudioUs = ptsUs
        audioPackets++
        writtenBytes += packet.size
    }

    fun shouldRotate(nowUs: Long, intervalUs: Long): Boolean {
        val base = baseUs ?: return false
        return intervalUs > 0 && nowUs - base >= intervalUs && nowUs > lastVideoKeyframeUs
    }

    fun snapshot(): SegmentMetadata {
        val base = checkNotNull(baseUs) { "cannot publish an empty segment" }
        return SegmentMetadata(file.name, writtenBytes, lastVideoUs, lastAudioUs, videoPackets, audioPackets, base)
    }

    override fun close() {
        val m = muxer
        muxer = null
        if (m == null) return
        var failure: Throwable? = null
        if (started) {
            try {
                m.stop()
            } catch (t: Throwable) { failure = t }
        }
        try { m.release() } catch (t: Throwable) { if (failure == null) failure = t }
        if (failure != null) throw IllegalStateException("segment finalization failed", failure)
    }

    private fun writeSample(track: Int, packet: EncodedPacket, ptsUs: Long, video: Boolean) {
        val info = MediaCodec.BufferInfo()
        info.set(0, packet.size, ptsUs, if (video && packet.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        checkNotNull(muxer).writeSampleData(track, ByteBuffer.wrap(packet.data), info)
    }
}

data class SegmentMetadata(
    val filename: String,
    val sizeBytes: Long,
    val videoEndUs: Long,
    val audioEndUs: Long,
    val videoPackets: Long,
    val audioPackets: Long,
    val baseUs: Long = 0L,
)

/** Fixed-capacity packet queue; never blocks the MediaCodec callback. */
class SessionPacketQueue(
    private val maxBytes: Int = 32 * 1024 * 1024,
) {
    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private val queue = ArrayDeque<QueuedPacket>()
    private var bytes = 0L
    var droppedPackets = 0L
        private set
    var closed = false
        private set

    data class QueuedPacket(val packet: EncodedPacket, val video: Boolean)

    fun offer(packet: EncodedPacket, video: Boolean): Boolean {
        if (packet.size > maxBytes) return false
        lock.withLock {
            if (closed) return false
            if (bytes + packet.size > maxBytes) {
                droppedPackets++
                return false
            }
            queue.addLast(QueuedPacket(packet, video))
            bytes += packet.size
            available.signalAll()
            return true
        }
    }

    fun take(): QueuedPacket? {
        lock.withLock {
            while (queue.isEmpty() && !closed) available.await()
            val next = queue.pollFirst() ?: return null
            bytes -= next.packet.size
            return next
        }
    }

    fun peek(): QueuedPacket? = lock.withLock { queue.peekFirst() }

    fun close(discardQueued: Boolean = false) {
        lock.withLock {
            if (discardQueued) {
                queue.clear()
                bytes = 0L
            }
            closed = true
            available.signalAll()
        }
    }

    fun pendingBytes(): Long = lock.withLock { bytes }
}
