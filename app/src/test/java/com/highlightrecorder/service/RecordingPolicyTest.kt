package com.highlightrecorder.service

import com.highlightrecorder.buffer.WriteProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingPolicyTest {
    @Test
    fun `UI hidden and background trims never stop capture`() {
        for (level in listOf(0, 5, 20, 40, 60, 80, 100)) {
            assertEquals("level=$level", RecordingMemoryPolicy.Action.IGNORE, RecordingMemoryPolicy.action(level))
        }
        assertEquals(RecordingMemoryPolicy.Action.REDUCE_BITRATE, RecordingMemoryPolicy.action(10))
        assertEquals(RecordingMemoryPolicy.Action.STOP, RecordingMemoryPolicy.action(15))
        // Unknown values around critical must not accidentally form a greater-than range.
        assertEquals(RecordingMemoryPolicy.Action.IGNORE, RecordingMemoryPolicy.action(16))
    }

    @Test
    fun `old callbacks cannot mutate a restarted session or a replacement pipeline`() {
        val gate = RecordingSessionGate()
        val firstPipe = Any()
        val first = gate.begin()
        assertTrue(gate.accepts(first, firstPipe, firstPipe, recording = true))
        gate.invalidate(first)
        assertFalse(gate.accepts(first, firstPipe, firstPipe, recording = true))
        val second = gate.begin()
        val secondPipe = Any()
        assertFalse(gate.accepts(first, firstPipe, secondPipe, recording = true))
        assertFalse(gate.accepts(second, firstPipe, secondPipe, recording = true))
        assertTrue(gate.accepts(second, secondPipe, secondPipe, recording = true))
        gate.invalidate(first) // A late cleanup must not invalidate the new session.
        assertTrue(gate.isCurrent(second))
    }

    @Test
    fun `same session callback cannot restore Error or stopped state`() {
        val gate = RecordingSessionGate()
        val session = gate.begin()
        val pipe = Any()
        assertFalse(gate.accepts(session, pipe, pipe, recording = false))
        assertFalse(gate.accepts(session, pipe, null, recording = true))
        assertFalse(gate.accepts(session, null, null, recording = true))
    }

    @Test
    fun `writer ownership spans stop and restart until actual finish`() {
        val saves = SaveCoordinator()
        val first = accepted(saves, 1, 0)
        assertEquals(SaveCoordinator.Rejection.BUSY, rejected(saves, 2, 5_000))
        val cancelled = saves.cancelSession(1, "stopped")!!
        assertTrue(cancelled.blocked)
        assertTrue(saves.shouldCancel(first))
        assertEquals(SaveCoordinator.Rejection.BLOCKED, rejected(saves, 2, 50_000))
        assertEquals(SaveCoordinator.Rejection.BLOCKED, rejected(saves, 3, 500_000))
        assertNotNull(saves.snapshot(first))
        assertNotNull(saves.finish(first, 500_000))
        assertEquals(SaveCoordinator.Rejection.COOLDOWN, rejected(saves, 3, 500_699))
        assertEquals(3L, accepted(saves, 3, 500_700).session)
    }

    @Test
    fun `long writes still cool down for 700ms after completion`() {
        val saves = SaveCoordinator()
        val ticket = accepted(saves, 1, 100)
        saves.finish(ticket, 10_000)
        assertEquals(SaveCoordinator.Rejection.COOLDOWN, rejected(saves, 1, 10_699))
        val next = accepted(saves, 1, 10_700)
        assertTrue(next.sequence > ticket.sequence)
    }

    @Test
    fun `cancelled saves also cool down after cleanup actually returns`() {
        val saves = SaveCoordinator()
        val ticket = accepted(saves, 1, 0)
        saves.cancelSession(1, "stopped")
        saves.finish(ticket, 2_000)
        assertEquals(SaveCoordinator.Rejection.COOLDOWN, rejected(saves, 2, 2_699))
        accepted(saves, 2, 2_700)
    }

    @Test
    fun `late task completion and progress cannot release or update a newer writer`() {
        val saves = SaveCoordinator()
        val old = accepted(saves, 1, 0)
        saves.finish(old, 100)
        val current = accepted(saves, 2, 800)
        assertNull(saves.progress(old, "complete", 900))
        assertNull(saves.finish(old, 900))
        assertNull(saves.cancelSession(1, "late_stop"))
        assertTrue(saves.shouldCancel(old))
        assertFalse(saves.shouldCancel(current))
        assertEquals(current.sequence, saves.current()!!.ticket.sequence)
        assertEquals(SaveCoordinator.Rejection.BUSY, rejected(saves, 3, 2_000))
    }

    @Test
    fun `snapshot phase has a no progress timeout and keeps ownership`() {
        val saves = SaveCoordinator()
        val ticket = accepted(saves, 1, 0)
        assertEquals("snapshot", saves.snapshot(ticket)!!.phase)
        assertNull(saves.expire(ticket, 14_999))
        val expired = saves.expire(ticket, 15_000)!!
        assertEquals(SaveCoordinator.Timeout.NO_PROGRESS, expired.timeout)
        assertTrue(expired.blocked)
        assertTrue(saves.shouldCancel(ticket))
        assertEquals(SaveCoordinator.Rejection.BLOCKED, rejected(saves, 2, 99_000))
        assertNull(saves.expire(ticket, 100_000)) // Cancellation is published once.
    }

    @Test
    fun `stage heartbeats prevent idle timeout but never extend total deadline`() {
        val saves = SaveCoordinator()
        val ticket = accepted(saves, 1, 0)
        assertTrue(saves.progress(ticket, "write_video", 1_000)!!.phaseChanged)
        for (now in listOf(10_000L, 20_000L, 30_000L, 40_000L, 50_000L, 59_999L)) {
            assertFalse(saves.progress(ticket, "write_video", now)!!.phaseChanged)
            assertNull(saves.expire(ticket, now))
        }
        val expired = saves.expire(ticket, 60_000)!!
        assertEquals(SaveCoordinator.Timeout.TOTAL, expired.timeout)
        assertTrue(saves.shouldCancel(ticket))
    }

    @Test
    fun `native release phase can hang and must keep save blocked`() {
        val saves = SaveCoordinator()
        val ticket = accepted(saves, 1, 0)
        saves.progress(ticket, "release", 1_000)
        assertEquals(SaveCoordinator.Timeout.NO_PROGRESS, saves.expire(ticket, 16_000)!!.timeout)
        // More cleanup stage reports cannot uncancel the ticket or release its ownership.
        saves.progress(ticket, "cleanup", 17_000)
        assertTrue(saves.snapshot(ticket)!!.blocked)
        assertTrue(saves.shouldCancel(ticket))
        assertEquals(SaveCoordinator.Rejection.BLOCKED, rejected(saves, 2, 1_000_000))
        saves.finish(ticket, 1_000_000)
        assertNull(saves.current())
    }

    @Test
    fun `single app waits while system hides the selected app without restarting watchdog`() {
        val capture = SingleAppCapturePolicy(enabled = true)
        val watchdog = VideoWatchdogPolicy()
        assertTrue(capture.watchdogEnabled)
        assertTrue(capture.onContentVisibilityChanged(false))
        assertFalse(capture.watchdogEnabled)
        assertTrue(capture.awaitingTarget)
        // 应用锁/选择器/返回本应用可能重复报告同一可见性，不能重复触发关键帧或重建。
        assertFalse(capture.onContentVisibilityChanged(false))
        for (now in 0L..120_000L step 500L) {
            if (capture.watchdogEnabled) watchdog.action(now, needsRecovery = true, packetSeen = false)
        }
        assertEquals(0, watchdog.attempts)
        assertTrue(capture.onContentVisibilityChanged(true))
        assertFalse(capture.awaitingTarget)
        assertTrue(capture.watchdogEnabled)
        assertEquals(
            VideoWatchdogPolicy.Action.RECOVER,
            watchdog.action(120_500L, needsRecovery = true, packetSeen = false),
        )
    }

    @Test
    fun `visibility unknown and full display sessions retain real failure detection`() {
        val singleApp = SingleAppCapturePolicy(enabled = true)
        assertNull(singleApp.contentVisible)
        assertTrue(singleApp.watchdogEnabled)
        val fullDisplay = SingleAppCapturePolicy(enabled = false)
        fullDisplay.onContentVisibilityChanged(false)
        assertFalse(fullDisplay.awaitingTarget)
        assertTrue(fullDisplay.watchdogEnabled)
    }

    @Test
    fun `silence with a real packet present is normal for a static screen`() {
        val watchdog = VideoWatchdogPolicy()
        // A pause menu, desktop or cutscene can stay unchanged for a long time.
        // The real packet is the success evidence; time alone is never a stall.
        assertEquals(
            VideoWatchdogPolicy.Action.WAIT,
            watchdog.action(0, needsRecovery = false, packetSeen = true),
        )
        assertEquals(
            VideoWatchdogPolicy.Action.WAIT,
            watchdog.action(3_600_000, needsRecovery = false, packetSeen = true),
        )
        assertEquals(0, watchdog.attempts)
    }

    @Test
    fun `restart grace never resets the budget, so a packetless generation exhausts`() {
        val watchdog = VideoWatchdogPolicy()
        // Within each 10s grace CapturePipeline reports needsRecovery=false and
        // packetSeen=false; those ticks must not reset attempts.
        assertEquals(
            VideoWatchdogPolicy.Action.RECOVER,
            watchdog.action(0, needsRecovery = true, packetSeen = false),
        )
        watchdog.attempted(0)
        assertEquals(
            VideoWatchdogPolicy.Action.WAIT,
            watchdog.action(5_000, needsRecovery = false, packetSeen = false),
        )
        assertEquals(
            VideoWatchdogPolicy.Action.WAIT,
            watchdog.action(9_999, needsRecovery = true, packetSeen = false),
        )
        assertEquals(
            VideoWatchdogPolicy.Action.RECOVER,
            watchdog.action(10_000, needsRecovery = true, packetSeen = false),
        )
        watchdog.attempted(10_000)
        assertEquals(
            VideoWatchdogPolicy.Action.RECOVER,
            watchdog.action(20_000, needsRecovery = true, packetSeen = false),
        )
        watchdog.attempted(20_000)
        assertEquals(
            VideoWatchdogPolicy.Action.WAIT,
            watchdog.action(29_999, needsRecovery = true, packetSeen = false),
        )
        assertEquals(
            VideoWatchdogPolicy.Action.EXHAUSTED,
            watchdog.action(30_000, needsRecovery = true, packetSeen = false),
        )
    }

    @Test
    fun `first real packet resets the recovery budget and the rate limit`() {
        val watchdog = VideoWatchdogPolicy()
        watchdog.action(0, needsRecovery = true, packetSeen = false)
        watchdog.attempted(0)
        watchdog.action(200, needsRecovery = true, packetSeen = false)
        assertEquals(
            VideoWatchdogPolicy.Action.WAIT,
            watchdog.action(500, needsRecovery = false, packetSeen = true),
        )
        assertEquals(0, watchdog.attempts)
        // A later broken generation must not inherit the previous attempt's cooldown.
        assertEquals(
            VideoWatchdogPolicy.Action.RECOVER,
            watchdog.action(600, needsRecovery = true, packetSeen = false),
        )
    }

    @Test
    fun `failed recovery calls are counted and eventually exhaust`() {
        val watchdog = VideoWatchdogPolicy(maxAttempts = 2, retryIntervalMs = 100)
        assertEquals(
            VideoWatchdogPolicy.Action.RECOVER,
            watchdog.action(0, needsRecovery = true, packetSeen = false),
        )
        watchdog.attempted(0) // recoverEncoder false/exception still counts.
        assertEquals(
            VideoWatchdogPolicy.Action.WAIT,
            watchdog.action(99, needsRecovery = true, packetSeen = false),
        )
        assertEquals(
            VideoWatchdogPolicy.Action.RECOVER,
            watchdog.action(100, needsRecovery = true, packetSeen = false),
        )
        watchdog.attempted(100)
        assertEquals(
            VideoWatchdogPolicy.Action.EXHAUSTED,
            watchdog.action(200, needsRecovery = true, packetSeen = false),
        )
    }

    @Test
    fun `finalization ignores late timeout but retains ownership until worker finish`() {
        val saves = SaveCoordinator()
        val ticket = accepted(saves, 1, 0)
        val stages = mutableListOf<String>()
        val progress = WriteProgress({ saves.shouldCancel(ticket) }, { stages.add(it) })
        progress.stopMuxer {
            saves.expire(ticket, 15_000)
            assertTrue(saves.shouldCancel(ticket))
            assertEquals(SaveCoordinator.Rejection.BLOCKED, rejected(saves, 2, 15_001))
        }
        progress.stage("release_muxer")
        progress.stage("publish")
        progress.stage("complete")
        assertEquals(SaveCoordinator.Rejection.BLOCKED, rejected(saves, 2, 20_000))
        assertNotNull(saves.finish(ticket, 20_000))
        assertNull(saves.current())
        assertEquals(listOf("stop_muxer", "release_muxer", "publish", "complete"), stages)
    }

    @Test
    fun `old save finish releases ownership without passing the feedback session gate`() {
        val gate = RecordingSessionGate()
        val saves = SaveCoordinator()
        val oldPipe = Any()
        val oldSession = gate.begin()
        val ticket = accepted(saves, oldSession, 0)
        gate.invalidate(oldSession)
        val currentSession = gate.begin()
        val currentPipe = Any()
        assertNotNull(saves.finish(ticket, 100))
        assertNull(saves.current())
        assertFalse(gate.accepts(ticket.session, oldPipe, currentPipe, recording = true))
        assertTrue(gate.accepts(currentSession, currentPipe, currentPipe, recording = true))
    }

    @Test
    fun `contradictory recovery evidence cannot replenish budget`() {
        val watchdog = VideoWatchdogPolicy(maxAttempts = 1, retryIntervalMs = 100)
        watchdog.attempted(0)
        assertEquals(
            VideoWatchdogPolicy.Action.EXHAUSTED,
            watchdog.action(100, needsRecovery = true, packetSeen = true),
        )
        assertEquals(1, watchdog.attempts)
    }

    private fun accepted(saves: SaveCoordinator, session: Long, now: Long): SaveCoordinator.Ticket =
        (saves.accept(session, now) as SaveCoordinator.Admission.Accepted).ticket

    private fun rejected(saves: SaveCoordinator, session: Long, now: Long): SaveCoordinator.Rejection =
        (saves.accept(session, now) as SaveCoordinator.Admission.Rejected).reason
}
