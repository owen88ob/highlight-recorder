package com.highlightrecorder.buffer

/**
 * 保存剪辑时的 PTS 重定基:以首个关键帧为 0,
 * 视频帧平移;音频仅按视频起止 PTS 裁完整包再平移,保留音频偏移。
 * AAC 不拆包,首包空隙和末包采样越界上限为一包时长。
 */
object PtsRebaser {

    fun rebaseVideo(segments: List<VideoSegment>): List<EncodedPacket> {
        if (segments.isEmpty()) return emptyList()
        val all = segments.flatMap { it.packets }.sortedBy { it.ptsUs }
        // 安全网:强制切段的分片可能不以关键帧开头,丢弃首个 IDR 之前的包,保证可解码
        val firstKey = all.indexOfFirst { it.isKeyFrame }
        if (firstKey < 0) return emptyList()
        val usable = all.subList(firstKey, all.size)
        val base = usable.first().ptsUs
        return usable.map { EncodedPacket(it.data, it.ptsUs - base, it.isKeyFrame, it.durationUs) }
    }

    fun rebaseAudio(audio: List<EncodedPacket>, videoSegments: List<VideoSegment>): List<EncodedPacket> {
        if (videoSegments.isEmpty()) return emptyList()
        // 与 rebaseVideo 同一基准:首个关键帧的 PTS
        val all = videoSegments.flatMap { it.packets }.sortedBy { it.ptsUs }
        val base = all.firstOrNull { it.isKeyFrame }?.ptsUs ?: return emptyList()
        val end = all.last().ptsUs
        // 音频仍以视频 IDR 为 0,不能把第一包音频单独归零而抹掉用户偏移。
        // 只保留视频起止 PTS 内的完整 AAC 包,尾采样最多跨出一包。
        return audio.filter { it.ptsUs >= base && it.ptsUs <= end }
            .sortedBy { it.ptsUs }
            .map { EncodedPacket(it.data, it.ptsUs - base, false, it.durationUs) }
    }

    /** 最后一包的采样结束边界,优先显式时长,其次相邻 PTS,最后编码器帧率。 */
    fun sampleEndUs(packets: List<EncodedPacket>, fallbackDurationUs: Long): Long {
        if (packets.isEmpty()) return 0L
        val last = packets.last()
        val duration = last.durationUs.takeIf { it > 0 }
            ?: packets.asReversed().zipWithNext().firstNotNullOfOrNull { (later, earlier) ->
                (later.ptsUs - earlier.ptsUs).takeIf { it > 0 }
            }
            ?: fallbackDurationUs.coerceAtLeast(1L)
        return last.ptsUs + duration
    }
}
