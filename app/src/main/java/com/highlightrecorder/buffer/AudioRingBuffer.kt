package com.highlightrecorder.buffer

import java.util.ArrayDeque
import java.util.Collections

/**
 * 音频(AAC)环形缓冲:AAC 帧互相独立可解码,按帧逐出即可,
 * 保存时按视频起点 PTS 截断,允许毫秒级对齐误差。
 */
class AudioRingBuffer(
    private val capacityUs: Long,
) {
    private val lock = Any()
    private val packets = ArrayDeque<EncodedPacket>()
    private var totalBytes: Int = 0

    val bufferedBytes: Int get() = synchronized(lock) { totalBytes }

    val packetCount: Int get() = synchronized(lock) { packets.size }

    fun onPacket(packet: EncodedPacket) {
        synchronized(lock) {
            packets.addLast(packet)
            totalBytes += packet.size
            val newest = packet.ptsUs
            while (packets.size > 1) {
                val first = packets.peekFirst() ?: break
                if (newest - first.ptsUs <= capacityUs) break
                totalBytes -= packets.removeFirst().size
            }
        }
    }

    /**
     * 按视频边界保留完整 AAC 包,PTS 位于闭区间 [fromPtsUs, cutoffPtsUs]。
     * 不切割 AAC payload;头部空隙/尾部采样越界最多为一个 AAC 包时长。
     */
    @JvmOverloads
    fun snapshot(fromPtsUs: Long, cutoffPtsUs: Long = Long.MAX_VALUE): List<EncodedPacket> = synchronized(lock) {
        Collections.unmodifiableList(packets.filter { it.ptsUs >= fromPtsUs && it.ptsUs <= cutoffPtsUs })
    }

    fun clear() = synchronized(lock) {
        packets.clear()
        totalBytes = 0
    }
}
