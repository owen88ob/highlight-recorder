package com.highlightrecorder.service

/** Android trim levels are categories, not an ordered pressure scale (UI_HIDDEN is 20). */
internal object RecordingMemoryPolicy {
    enum class Action { IGNORE, REDUCE_BITRATE, STOP }

    fun action(level: Int): Action = when (level) {
        10 -> Action.REDUCE_BITRATE // TRIM_MEMORY_RUNNING_LOW
        15 -> Action.STOP // TRIM_MEMORY_RUNNING_CRITICAL
        else -> Action.IGNORE
    }
}

/** A callback must belong to both the live session and the same live capture source. */
internal class RecordingSessionGate {
    private var sequence = 0L
    private var current: Long? = null

    @Synchronized
    fun begin(): Long = (++sequence).also { current = it }

    @Synchronized
    fun invalidate(session: Long) {
        if (current == session) current = null
    }

    @Synchronized
    fun isCurrent(session: Long): Boolean = current == session

    fun accepts(session: Long, expectedSource: Any?, currentSource: Any?, recording: Boolean): Boolean =
        recording && expectedSource != null && expectedSource === currentSource && isCurrent(session)
}

/**
 * Android 14 单应用录制把目标应用被完全遮挡和授权撤销分为两种不同事件。
 * 不读取前台包名，也不把系统应用锁当作需要绕过的目标。
 */
internal class SingleAppCapturePolicy(private val enabled: Boolean) {
    var contentVisible: Boolean? = null
        private set

    val awaitingTarget: Boolean get() = enabled && contentVisible == false

    /** 未知状态不屏蔽真实故障；只有系统明确报告不可见才暂停看门狗。 */
    val watchdogEnabled: Boolean get() = !awaitingTarget

    /** 返回 true 表示可见性边沿，重复回调不重复请求关键帧或改写通知。 */
    fun onContentVisibilityChanged(visible: Boolean): Boolean {
        if (contentVisible == visible) return false
        contentVisible = visible
        return true
    }
}

/**
 * A screen capture legitimately emits no frames while nothing on screen changes, so
 * silence after a real packet must never be treated as an encoder failure: doing so
 * would clear the rewind buffer on every pause menu, desktop or static cutscene.
 *
 * Recovery is therefore limited to a generation that accepted a restart but never
 * produced its first real packet. [needsRecovery] is that confirmation, not a timeout
 * on the last packet.
 */
internal class VideoWatchdogPolicy(
    private val maxAttempts: Int = 3,
    private val retryIntervalMs: Long = 10_000,
) {
    enum class Action { WAIT, RECOVER, EXHAUSTED }

    var attempts: Int = 0
        private set
    private var lastAttemptMs: Long? = null

    fun action(nowMs: Long, needsRecovery: Boolean, packetSeen: Boolean): Action {
        if (packetSeen && !needsRecovery) {
            // Only consistent real-packet evidence proves the pipe is alive. Contradictory
            // recovery evidence cannot replenish the budget. Restart grace must never
            // reset the budget, otherwise a generation that never produces a first
            // packet restarts (and clears the buffer) forever.
            attempts = 0
            lastAttemptMs = null
        }
        if (!needsRecovery) return Action.WAIT
        if (lastAttemptMs?.let { nowMs - it < retryIntervalMs } == true) return Action.WAIT
        return if (attempts >= maxAttempts) Action.EXHAUSTED else Action.RECOVER
    }

    /** Count failed/rejected recovery calls too, so an unrecoverable pipe cannot retry forever. */
    fun attempted(nowMs: Long) {
        lastAttemptMs = nowMs
        attempts++
    }
}

/**
 * Process-wide ownership for synchronous writers. Cancellation never releases ownership:
 * only [finish], after the actual worker and its native cleanup return, can admit another save.
 * All times come from the caller's monotonic clock; there are no Android dependencies.
 */
internal class SaveCoordinator(
    private val cooldownMs: Long = 700,
    private val progressTimeoutMs: Long = 15_000,
    private val totalTimeoutMs: Long = 60_000,
) {
    class Ticket internal constructor(val sequence: Long, val session: Long, val startedAtMs: Long)

    enum class Rejection { BUSY, BLOCKED, COOLDOWN }
    enum class Timeout { NO_PROGRESS, TOTAL }

    sealed class Admission {
        data class Accepted(val ticket: Ticket) : Admission()
        data class Rejected(val reason: Rejection) : Admission()
    }

    data class Snapshot(
        val ticket: Ticket,
        val phase: String,
        val lastProgressMs: Long,
        val cancelReason: String?,
        val timeout: Timeout?,
    ) {
        val blocked: Boolean get() = cancelReason != null
    }

    data class Progress(val snapshot: Snapshot, val phaseChanged: Boolean)

    private class Active(val ticket: Ticket) {
        var phase = "snapshot"
        var lastProgressMs = ticket.startedAtMs
        var cancelReason: String? = null
        var timeout: Timeout? = null

        fun snapshot() = Snapshot(ticket, phase, lastProgressMs, cancelReason, timeout)
    }

    private var sequence = 0L
    private var active: Active? = null
    private var lastAdmissionOrFinishMs: Long? = null

    @Synchronized
    fun accept(session: Long, nowMs: Long): Admission {
        active?.let {
            return Admission.Rejected(if (it.cancelReason != null) Rejection.BLOCKED else Rejection.BUSY)
        }
        if (lastAdmissionOrFinishMs?.let { nowMs - it < cooldownMs } == true) {
            return Admission.Rejected(Rejection.COOLDOWN)
        }
        val ticket = Ticket(++sequence, session, nowMs)
        active = Active(ticket)
        lastAdmissionOrFinishMs = nowMs
        return Admission.Accepted(ticket)
    }

    @Synchronized
    fun current(): Snapshot? = active?.snapshot()

    @Synchronized
    fun snapshot(ticket: Ticket): Snapshot? = active?.takeIf { it.ticket === ticket }?.snapshot()

    @Synchronized
    fun progress(ticket: Ticket, phase: String, nowMs: Long): Progress? {
        val task = active?.takeIf { it.ticket === ticket } ?: return null
        val changed = task.phase != phase
        task.phase = phase
        task.lastProgressMs = maxOf(task.lastProgressMs, nowMs)
        return Progress(task.snapshot(), changed)
    }

    @Synchronized
    fun shouldCancel(ticket: Ticket): Boolean =
        active?.takeIf { it.ticket === ticket }?.let { it.cancelReason != null } ?: true

    @Synchronized
    fun cancelSession(session: Long, reason: String): Snapshot? {
        val task = active?.takeIf { it.ticket.session == session } ?: return null
        if (task.cancelReason == null) task.cancelReason = reason
        return task.snapshot()
    }

    @Synchronized
    fun expire(ticket: Ticket, nowMs: Long): Snapshot? {
        val task = active?.takeIf { it.ticket === ticket && it.cancelReason == null } ?: return null
        val timeout = when {
            nowMs - ticket.startedAtMs >= totalTimeoutMs -> Timeout.TOTAL
            nowMs - task.lastProgressMs >= progressTimeoutMs -> Timeout.NO_PROGRESS
            else -> return null
        }
        task.timeout = timeout
        task.cancelReason = "timeout_${timeout.name.lowercase()}"
        return task.snapshot()
    }

    @Synchronized
    fun finish(ticket: Ticket, nowMs: Long): Snapshot? {
        val task = active?.takeIf { it.ticket === ticket } ?: return null
        active = null
        lastAdmissionOrFinishMs = nowMs
        return task.snapshot()
    }
}
