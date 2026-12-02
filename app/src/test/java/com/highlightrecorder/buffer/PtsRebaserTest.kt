package com.highlightrecorder.buffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PtsRebaserTest {

    private fun makeSegments(): List<VideoSegment> {
        // 两个分片,起点 5s,每段 1s,30fps
        val out = ArrayList<VideoSegment>()
        for (s in 0 until 2) {
            val seg = VideoSegment(5_000_000L + s * 1_000_000L)
            for (f in 0 until 30) {
                seg.append(
                    EncodedPacket(
                        ByteArray(10),
                        5_000_000L + s * 1_000_000L + f * 33_333L,
                        isKeyFrame = f == 0,
                    )
                )
            }
            out.add(seg)
        }
        return out
    }

    @Test
    fun `视频重定基后首帧为 0 且单调递增`() {
        val rebased = PtsRebaser.rebaseVideo(makeSegments())
        assertEquals(0L, rebased.first().ptsUs)
        assertTrue(rebased.zipWithNext().all { (a, b) -> b.ptsUs >= a.ptsUs })
        assertEquals(60, rebased.size)
    }

    @Test
    fun `音频按视频起点截断并重定基`() {
        val audio = (0 until 300).map {
            EncodedPacket(ByteArray(10), 4_500_000L + it * 21_333L)
        }
        val rebased = PtsRebaser.rebaseAudio(audio, makeSegments())
        assertTrue(rebased.isNotEmpty())
        assertTrue(rebased.first().ptsUs >= 0)
        assertTrue(rebased.all { it.ptsUs >= 0 })
        assertTrue(rebased.zipWithNext().all { (a, b) -> b.ptsUs >= a.ptsUs })
    }

    @Test
    fun `正偏移保留延后声音而不单独归零`() {
        val segment = VideoSegment(1_000_000).apply {
            append(EncodedPacket(byteArrayOf(1), 1_000_000, true))
            append(EncodedPacket(byteArrayOf(2), 1_100_000))
        }
        val bytes = byteArrayOf(3)
        val audio = listOf(1_020_000L, 1_060_000L, 1_100_000L, 1_140_000L).map {
            EncodedPacket(bytes, it, durationUs = 40_000)
        }
        val rebased = PtsRebaser.rebaseAudio(audio, listOf(segment))
        assertEquals(listOf(20_000L, 60_000L, 100_000L), rebased.map { it.ptsUs })
        assertSame(bytes, rebased.first().data)
        assertEquals(40_000L, rebased.last().durationUs)
    }

    @Test
    fun `负偏移只裁视频前后完整AAC包并保留首包余量`() {
        val segment = VideoSegment(1_000_000).apply {
            append(EncodedPacket(byteArrayOf(1), 1_000_000, true))
            append(EncodedPacket(byteArrayOf(2), 1_100_000))
        }
        val original = listOf(1_000_000L, 1_040_000L, 1_080_000L, 1_120_000L, 1_160_000L)
        val audio = original.map { EncodedPacket(byteArrayOf(3), it - 20_000L, durationUs = 40_000) }
        val rebased = PtsRebaser.rebaseAudio(audio, listOf(segment))
        assertEquals(listOf(20_000L, 60_000L, 100_000L), rebased.map { it.ptsUs })
        // 最后一包 PTS 等于视频尾,完整 AAC 采样可以最多跨出一包。
        assertEquals(140_000L, PtsRebaser.sampleEndUs(rebased, 1L))
    }

    @Test
    fun `音视频共同使用跳过无IDR后的视频基准`() {
        val before = VideoSegment(1_000_000).apply {
            append(EncodedPacket(byteArrayOf(1), 1_000_000))
        }
        val key = VideoSegment(2_000_000).apply {
            append(EncodedPacket(byteArrayOf(2), 2_000_000, true))
            append(EncodedPacket(byteArrayOf(3), 2_033_333))
        }
        val audio = listOf(1_500_000L, 2_010_000L, 2_033_333L, 2_050_000L).map {
            EncodedPacket(byteArrayOf(4), it)
        }
        assertEquals(0L, PtsRebaser.rebaseVideo(listOf(before, key)).first().ptsUs)
        assertEquals(listOf(10_000L, 33_333L), PtsRebaser.rebaseAudio(audio, listOf(before, key)).map { it.ptsUs })
    }

    @Test
    fun `duration包含末帧显式时长或相邻PTS推断`() {
        val packets = listOf(0L, 33_333L, 66_666L).map { EncodedPacket(byteArrayOf(1), it) }
        assertEquals(99_999L, PtsRebaser.sampleEndUs(packets, 1L))
        assertEquals(33_333L, PtsRebaser.sampleEndUs(packets.take(1), 33_333L))
        val explicit = packets.dropLast(1) + EncodedPacket(byteArrayOf(1), 66_666L, durationUs = 40_000L)
        assertEquals(106_666L, PtsRebaser.sampleEndUs(explicit, 1L))
        assertEquals(0L, PtsRebaser.sampleEndUs(emptyList(), 33_333L))
    }

    @Test
    fun `空输入安全`() {
        assertTrue(PtsRebaser.rebaseVideo(emptyList()).isEmpty())
        assertTrue(PtsRebaser.rebaseAudio(listOf(EncodedPacket(ByteArray(1), 0)), emptyList()).isEmpty())
    }

    @Test
    fun `重定基丢弃首个关键帧之前的包(强制切段安全网)`() {
        // 第一个分片以非关键帧开头(强制切段产生),第二个分片正常
        val bad = VideoSegment(1_000_000L)
        bad.append(EncodedPacket(ByteArray(10), 1_000_000L, isKeyFrame = false))
        bad.append(EncodedPacket(ByteArray(10), 1_033_333L, isKeyFrame = false))
        val good = VideoSegment(2_000_000L)
        good.append(EncodedPacket(ByteArray(10), 2_000_000L, isKeyFrame = true))
        good.append(EncodedPacket(ByteArray(10), 2_033_333L, isKeyFrame = false))

        val rebased = PtsRebaser.rebaseVideo(listOf(bad, good))
        assertEquals(2, rebased.size)
        assertEquals(0L, rebased.first().ptsUs)
        assertTrue(rebased.first().isKeyFrame)

        // 完全没有关键帧时返回空(调用方判空处理)
        assertTrue(PtsRebaser.rebaseVideo(listOf(bad)).isEmpty())
    }
}
