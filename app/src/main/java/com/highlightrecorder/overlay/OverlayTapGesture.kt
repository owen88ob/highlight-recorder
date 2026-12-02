package com.highlightrecorder.overlay

/** 支持单击、双击、三击手势检测，支持通过 tripleEnabled 参数保持未开启三击时双击的 0 延迟特性。 */
internal class OverlayTapGesture(private val doubleTapMs: Long = 300L) {
    enum class Result {
        WAIT_FOR_SECOND,
        WAIT_FOR_THIRD,
        DOUBLE,
        TRIPLE,
    }

    enum class Expired { NONE, SINGLE, DOUBLE }

    private var pendingCount = 0
    private var lastUpAt = 0L
    private var currentPressNumber = 0

    /** 返回是否有旧手势到期未分发。若有则先补发旧手势，本次按压再作为新周期的第 1 次按压。 */
    fun down(now: Long): Expired {
        val inWindow = lastUpAt > 0L && now - lastUpAt in 0..doubleTapMs
        val expired = when {
            pendingCount == 1 && !inWindow -> Expired.SINGLE
            pendingCount == 2 && !inWindow -> Expired.DOUBLE
            else -> Expired.NONE
        }
        if (expired != Expired.NONE) {
            pendingCount = 0
            currentPressNumber = 1
        } else {
            currentPressNumber = if (inWindow) pendingCount + 1 else 1
        }
        return expired
    }

    fun up(now: Long, tripleEnabled: Boolean = false): Result {
        return when (currentPressNumber) {
            1 -> {
                pendingCount = 1
                lastUpAt = now
                Result.WAIT_FOR_SECOND
            }
            2 -> {
                if (tripleEnabled) {
                    pendingCount = 2
                    lastUpAt = now
                    Result.WAIT_FOR_THIRD
                } else {
                    cancel()
                    Result.DOUBLE
                }
            }
            3 -> {
                cancel()
                Result.TRIPLE
            }
            else -> {
                cancel()
                Result.WAIT_FOR_SECOND
            }
        }
    }

    /** 兼容旧接口：单次单击超时检查 */
    fun timeout(): Boolean = timeoutSingle()

    fun timeoutSingle(): Boolean {
        if (pendingCount == 1) {
            cancel()
            return true
        }
        return false
    }

    fun timeoutDouble(): Boolean {
        if (pendingCount == 2) {
            cancel()
            return true
        }
        return false
    }

    /** Returns whether an unresolved tap was discarded, so busy rejection can be traced once. */
    fun cancel(): Boolean {
        val discarded = pendingCount > 0 || currentPressNumber > 0
        pendingCount = 0
        currentPressNumber = 0
        lastUpAt = 0L
        return discarded
    }
}
