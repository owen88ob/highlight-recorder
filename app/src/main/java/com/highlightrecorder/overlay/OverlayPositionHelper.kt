package com.highlightrecorder.overlay

import kotlin.math.max
import kotlin.math.roundToInt

/** 屏幕坐标中的安全区;right/bottom 为不包含的边界。 */
internal data class OverlaySafeArea(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

}

internal data class OverlayPosition(val x: Int, val y: Int)
internal data class OverlayPositionFraction(val x: Float, val y: Float)
internal data class OverlayButtonSize(val visible: Int, val touch: Int)

/** 不依赖 Android,用于旋转、系统栏/刘海与缩放后的窗口位置计算。 */
internal object OverlayPositionHelper {
    fun safeArea(
        left: Int, top: Int, width: Int, height: Int,
        insetLeft: Int, insetTop: Int, insetRight: Int, insetBottom: Int,
    ): OverlaySafeArea {
        val safeLeft = left + insetLeft.coerceIn(0, width.coerceAtLeast(0))
        val safeTop = top + insetTop.coerceIn(0, height.coerceAtLeast(0))
        return OverlaySafeArea(
            safeLeft, safeTop,
            (left + width - insetRight.coerceAtLeast(0)).coerceAtLeast(safeLeft),
            (top + height - insetBottom.coerceAtLeast(0)).coerceAtLeast(safeTop),
        )
    }

    fun buttonSize(density: Float, scale: Float): OverlayButtonSize {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val safeScale = scale.takeIf { it.isFinite() }?.coerceIn(0.75f, 1.5f) ?: 1f
        val visible = (56f * safeDensity * safeScale).roundToInt().coerceAtLeast(1)
        return OverlayButtonSize(visible, max(visible, (48f * safeDensity).roundToInt()))
    }

    fun clamp(position: OverlayPosition, safe: OverlaySafeArea, width: Int, height: Int) = OverlayPosition(
        position.x.coerceIn(safe.left, max(safe.left, safe.right - width.coerceAtLeast(0))),
        position.y.coerceIn(safe.top, max(safe.top, safe.bottom - height.coerceAtLeast(0))),
    )

    /** 自由拖动允许到达状态栏所在的屏幕顶端，保留横屏左侧的导航/刘海避让。 */
    fun movementArea(safe: OverlaySafeArea, autoSnap: Boolean): OverlaySafeArea =
        if (autoSnap) safe else safe.copy(top = 0)

    fun released(
        position: OverlayPosition, safe: OverlaySafeArea, width: Int, height: Int, autoSnap: Boolean,
    ): OverlayPosition {
        val clamped = clamp(position, movementArea(safe, autoSnap), width, height)
        if (!autoSnap) return clamped
        val right = max(safe.left, safe.right - width)
        return clamped.copy(x = if (clamped.x - safe.left <= right - clamped.x) safe.left else right)
    }

    fun fractions(position: OverlayPosition, safe: OverlaySafeArea, width: Int, height: Int): OverlayPositionFraction {
        val clamped = clamp(position, safe, width, height)
        val travelX = (safe.width - width).coerceAtLeast(0)
        val travelY = (safe.height - height).coerceAtLeast(0)
        return OverlayPositionFraction(
            if (travelX == 0) 0f else (clamped.x - safe.left).toFloat() / travelX,
            if (travelY == 0) 0f else (clamped.y - safe.top).toFloat() / travelY,
        )
    }

    /** Preserve free placement as a fraction of available travel on rotation or inset changes. */
    fun remap(
        position: OverlayPosition, previous: OverlaySafeArea, next: OverlaySafeArea, width: Int, height: Int,
        pinnedToTop: Boolean = false,
    ): OverlayPosition {
        if (pinnedToTop) return clamp(OverlayPosition(position.x, 0), OverlaySafeArea(next.left, 0, next.right, next.bottom), width, height)
        return if (previous == next) clamp(position, next, width, height)
            else restore(fractions(position, previous, width, height), next, width, height)
    }

    fun restore(fraction: OverlayPositionFraction, safe: OverlaySafeArea, width: Int, height: Int): OverlayPosition {
        fun valid(value: Float) = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
        return OverlayPosition(
            safe.left + ((safe.width - width).coerceAtLeast(0) * valid(fraction.x)).roundToInt(),
            safe.top + ((safe.height - height).coerceAtLeast(0) * valid(fraction.y)).roundToInt(),
        )
    }
}
