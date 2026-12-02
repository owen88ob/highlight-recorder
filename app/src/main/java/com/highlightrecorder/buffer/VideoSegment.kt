package com.highlightrecorder.buffer

import java.util.Collections

/**
 * 一段以关键帧(IDR)开头、到下一个关键帧之前的连续编码数据。
 * 缓冲内部可追加;[frozenCopy] 固定包列表,复用只读的包和编码字节。
 */
class VideoSegment private constructor(
    val startPtsUs: Long,
    packets: List<EncodedPacket>,
    private val frozen: Boolean,
) {
    constructor(startPtsUs: Long) : this(startPtsUs, emptyList(), false)

    private val packetsInternal = ArrayList<EncodedPacket>(packets)

    /** 不开放可变集合;快照中的段同时禁止通过 append 修改。 */
    val packets: List<EncodedPacket> = Collections.unmodifiableList(packetsInternal)

    var endPtsUs: Long = packets.maxOfOrNull { it.ptsUs } ?: startPtsUs
        private set

    val durationUs: Long get() = endPtsUs - startPtsUs

    val sizeBytes: Int get() = packetsInternal.sumOf { it.size }

    fun append(packet: EncodedPacket) {
        check(!frozen) { "snapshot segment is frozen" }
        packetsInternal.add(packet)
        if (packet.ptsUs > endPtsUs) endPtsUs = packet.ptsUs
    }

    internal fun frozenCopy(cutoffPtsUs: Long = Long.MAX_VALUE): VideoSegment = VideoSegment(
        startPtsUs,
        packetsInternal.filter { it.ptsUs <= cutoffPtsUs },
        frozen = true,
    )
}
