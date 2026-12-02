package com.highlightrecorder.buffer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class ClipWriterProgressTest {
    @Test
    fun `阶段变化和长写循环提供同名心跳`() {
        var nowNs = 0L
        val stages = mutableListOf<String>()
        val progress = WriteProgress({ false }, { stages.add(it) }, { nowNs })
        progress.stage("write_video")
        nowNs = 249_000_000L
        progress.sample()
        assertEquals(listOf("write_video"), stages)
        nowNs = 250_000_000L
        progress.sample()
        nowNs = 500_000_000L
        progress.sample()
        progress.stage("write_audio")
        assertEquals(listOf("write_video", "write_video", "write_video", "write_audio"), stages)
    }

    @Test
    fun `每包检查取消不必等心跳`() {
        var cancelled = false
        val progress = WriteProgress({ cancelled }, {}, { 0L })
        progress.stage("write_video")
        progress.sample()
        cancelled = true
        assertThrows(CancellationException::class.java) { progress.sample() }
    }

    @Test
    fun `cancellation before native stop prevents entering stop`() {
        var called = false
        val progress = WriteProgress({ true }, {})
        assertThrows(CancellationException::class.java) { progress.stopMuxer { called = true } }
        assertFalse(called)
    }

    @Test
    fun `stop stage callback cancellation is checked before entering native stop`() {
        var cancelled = false
        var called = false
        val progress = WriteProgress({ cancelled }, { cancelled = true })
        assertThrows(CancellationException::class.java) { progress.stopMuxer { called = true } }
        assertFalse(called)
    }

    @Test
    fun `cancellation during native stop cannot cancel release publish or completion`() {
        var cancelled = false
        var checks = 0
        val stages = mutableListOf<String>()
        val progress = WriteProgress({ checks++; cancelled }, { stages.add(it) })
        progress.stopMuxer { cancelled = true }
        val checksBeforeFinalize = checks
        progress.checkCancelled()
        progress.stage("release_muxer")
        progress.stage("publish")
        progress.stage("complete")
        assertEquals(checksBeforeFinalize, checks)
        assertEquals(listOf("stop_muxer", "release_muxer", "publish", "complete"), stages)
    }

    @Test
    fun `late thread interrupt does not cancel finalization`() {
        val progress = WriteProgress({ false }, {})
        try {
            progress.stopMuxer { Thread.currentThread().interrupt() }
            progress.stage("release_muxer")
            progress.stage("publish")
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `native stop failure propagates without reporting completion`() {
        val stages = mutableListOf<String>()
        val progress = WriteProgress({ false }, { stages.add(it) })
        val failure = IllegalStateException("native stop failed")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            progress.stopMuxer { throw failure }
            progress.stage("complete")
        })
        assertEquals(listOf("stop_muxer"), stages)
    }

    @Test
    fun `finalization failure still propagates after cancellation boundary`() {
        var cancelled = false
        val failure = IllegalStateException("publish failed")
        val progress = WriteProgress({ cancelled }, { if (it == "publish") throw failure })
        progress.stopMuxer { cancelled = true }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { progress.stage("publish") })
    }

    @Test
    fun `default order keeps video then audio and preserves packet identity`() {
        val video = packets(0, 30, 60)
        val audio = packets(10, 40)
        val written = mutableListOf<EncodedPacket>()
        val tracks = mutableListOf<Boolean>()
        writeOrderedPackets(video, audio, interleave = false) { packet, isVideo ->
            written.add(packet)
            tracks.add(isVideo)
        }
        assertEquals(video + audio, written)
        assertEquals(listOf(true, true, true, false, false), tracks)
        assertSame(video[0], written[0])
    }

    @Test
    fun `interleaved order merges by PTS with stable video first ties and drains tails`() {
        val video = packets(0, 40, 60)
        val audio = packets(0, 20, 40, 80)
        val written = mutableListOf<EncodedPacket>()
        val tracks = mutableListOf<Boolean>()
        writeOrderedPackets(video, audio, interleave = true) { packet, isVideo ->
            written.add(packet)
            tracks.add(isVideo)
        }
        assertEquals(listOf(0L, 0L, 20L, 40L, 40L, 60L, 80L), written.map { it.ptsUs })
        assertEquals(listOf(true, false, false, true, false, true, false), tracks)
        assertEquals(listOf(video[0], audio[0], audio[1], video[1], audio[2], video[2], audio[3]), written)
    }

    @Test
    fun `merge handles absent tracks and empty inputs`() {
        val video = packets(0, 30)
        val audio = packets(10, 40)
        for (interleave in listOf(false, true)) {
            for ((v, a) in listOf(video to emptyList(), emptyList<EncodedPacket>() to audio,
                emptyList<EncodedPacket>() to emptyList<EncodedPacket>())) {
                val written = mutableListOf<EncodedPacket>()
                writeOrderedPackets(v, a, interleave) { packet, _ -> written.add(packet) }
                assertEquals(v + a, written)
            }
        }
    }

    private fun packets(vararg pts: Long) = pts.map { EncodedPacket(byteArrayOf(1), it) }
}
