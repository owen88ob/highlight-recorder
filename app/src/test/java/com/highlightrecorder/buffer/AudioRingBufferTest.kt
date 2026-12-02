package com.highlightrecorder.buffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioRingBufferTest {

    private fun feed(buffer: AudioRingBuffer, seconds: Int, startPtsUs: Long = 0L) {
        // AAC 帧约 21.3ms (1024 samples @ 48kHz)
        val frameUs = 21_333L
        val total = (seconds * 1_000_000L) / frameUs
        for (i in 0 until total) {
            buffer.onPacket(EncodedPacket(ByteArray(200), startPtsUs + i * frameUs))
        }
    }

    @Test
    fun `超容量音频帧被逐出`() {
        val buf = AudioRingBuffer(capacityUs = 3_000_000)
        feed(buf, seconds = 10)
        // 10s @ ~21.3ms/帧 ≈ 469 帧;保留 3s 应 ≈ 141 帧
        assertTrue("帧数 ${buf.packetCount}", buf.packetCount in 100..200)
    }

    @Test
    fun `视频闭区间裁音频快照并冻结引用列表`() {
        val buf = AudioRingBuffer(capacityUs = 10_000_000)
        val packets = listOf(999_999L, 1_000_000L, 1_021_333L, 1_042_666L).map {
            EncodedPacket(byteArrayOf(1), it, durationUs = 21_333L)
        }
        packets.forEach(buf::onPacket)
        val snap = buf.snapshot(1_000_000, 1_021_333)
        assertEquals(listOf(1_000_000L, 1_021_333L), snap.map { it.ptsUs })
        assertSame(packets[1].data, snap.first().data)
        buf.onPacket(EncodedPacket(byteArrayOf(2), 1_064_000))
        buf.clear()
        assertEquals(2, snap.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (snap as MutableList<EncodedPacket>).clear()
        }
    }

    @Test
    fun `按起点截断`() {
        val buf = AudioRingBuffer(capacityUs = 10_000_000)
        feed(buf, seconds = 5)
        val snap = buf.snapshot(fromPtsUs = 3_000_000)
        assertTrue(snap.isNotEmpty())
        assertTrue(snap.all { it.ptsUs >= 3_000_000 })
        assertTrue(snap.last().ptsUs - snap.first().ptsUs <= 2_000_000)
    }
}
