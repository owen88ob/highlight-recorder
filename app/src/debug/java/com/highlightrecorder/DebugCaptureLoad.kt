package com.highlightrecorder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.Choreographer
import android.view.View
import kotlin.math.floor

/**
 * Debug-only capture-motion reference. Instantiating this view starts animation while visible;
 * it does not start audio, recording, threads, or change display/capture frame-rate settings.
 *
 * Draws 480 seeded moving primitives plus an opaque center box of width/3 by height/3.
 * The centered detector crop (8/32 of each image dimension) fits entirely inside that box.
 * [flashing] controls only the box; the background continues moving during each pulse.
 *
 * Motion is a pure function of seed, view dimensions, and elapsed display-frame time. Missed
 * frames do not slow the motion or shift the caller's audio events. Display callbacks normally
 * run at 60 Hz on a 60 Hz display; higher-refresh displays are not capped. There is no source
 * FPS lock. This simulates changing capture/encoder input, not actual GPU game load, and is
 * not a benchmark or evidence of sustained capture performance.
 *
 * All API calls must run on the main thread. Keep the existing AudioTrack timestamp scheduler
 * and audio pattern; replace its white/black background changes with flashing = true/false,
 * or call pulse() at the same timestamp-derived event. Do not add another event clock here.
 */
class DebugCaptureLoad(
    context: Context,
    seed: Int = 0x43505452,
) : View(context), Choreographer.FrameCallback {
    private val paint = Paint().apply { isAntiAlias = false }
    private val initialX = FloatArray(PRIMITIVE_COUNT)
    private val initialY = FloatArray(PRIMITIVE_COUNT)
    private val velocityX = FloatArray(PRIMITIVE_COUNT)
    private val velocityY = FloatArray(PRIMITIVE_COUNT)
    private val extent = FloatArray(PRIMITIVE_COUNT)
    private val colors = IntArray(PRIMITIVE_COUNT)
    private var animationEnabled = true
    private var callbackPending = false
    private var epochNs = 0L
    private var elapsedSeconds = 0.0
    private val endPulse = Runnable { flashing = false }

    /** Opaque white when true, opaque black when false. Setting this cancels a pending pulse. */
    var flashing: Boolean = false
        set(value) {
            removeCallbacks(endPulse)
            if (field != value) {
                field = value
                invalidate()
            }
        }

    init {
        // Fixed integer PRNG: deterministic initialization, no random work in onDraw.
        var state = seed
        fun nextUnit(): Float {
            state = state * 1_664_525 + 1_013_904_223
            return (state ushr 8).toFloat() / 16_777_216f
        }
        for (index in 0 until PRIMITIVE_COUNT) {
            initialX[index] = nextUnit()
            initialY[index] = nextUnit()
            velocityX[index] = (nextUnit() - 0.5f) * 0.7f
            velocityY[index] = (nextUnit() - 0.5f) * 0.5f
            extent[index] = 0.012f + nextUnit() * 0.045f
            colors[index] = Color.rgb(
                40 + (nextUnit() * 215).toInt(),
                40 + (nextUnit() * 215).toInt(),
                40 + (nextUnit() * 215).toInt(),
            )
        }
    }

    /** White now, black after [durationMillis] of main-loop uptime; repeated calls extend it. */
    fun pulse(durationMillis: Long = 50L) {
        require(durationMillis > 0L) { "Pulse duration must be positive" }
        flashing = true
        postDelayed(endPulse, durationMillis)
    }

    /** Resume display callbacks. The elapsed-time origin is retained across pauses. */
    fun startAnimation() {
        animationEnabled = true
        updateFrameCallback()
    }

    /** Stop background animation callbacks, retaining the last frame and flash state. */
    fun stopAnimation() {
        animationEnabled = false
        updateFrameCallback()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateFrameCallback()
    }

    override fun onDetachedFromWindow() {
        cancelFrameCallback()
        removeCallbacks(endPulse)
        flashing = false
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateFrameCallback()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateFrameCallback()
    }

    private fun updateFrameCallback() {
        if (animationEnabled && isAttachedToWindow && isShown && windowVisibility == VISIBLE) {
            if (!callbackPending) {
                callbackPending = true
                Choreographer.getInstance().postFrameCallback(this)
            }
        } else {
            cancelFrameCallback()
        }
    }

    private fun cancelFrameCallback() {
        if (callbackPending) {
            Choreographer.getInstance().removeFrameCallback(this)
            callbackPending = false
        }
    }

    override fun doFrame(frameTimeNanos: Long) {
        callbackPending = false
        if (!animationEnabled || !isAttachedToWindow || !isShown || windowVisibility != VISIBLE) return
        if (epochNs == 0L) epochNs = frameTimeNanos
        elapsedSeconds = (frameTimeNanos - epochNs).toDouble() / 1_000_000_000.0
        invalidate()
        updateFrameCallback()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.rgb(12, 18, 28))
        val imageWidth = width.toFloat()
        val imageHeight = height.toFloat()
        val seconds = elapsedSeconds
        // Fixed work: one clear, 480 primitives, one flash box. Reuse all arrays and Paint;
        // this loop creates no objects, paths, bitmaps, collections, or per-frame random data.
        for (index in 0 until PRIMITIVE_COUNT) {
            val phaseX = initialX[index] + velocityX[index] * seconds
            val phaseY = initialY[index] + velocityY[index] * seconds
            val x = ((phaseX - floor(phaseX)) * imageWidth).toFloat()
            val y = ((phaseY - floor(phaseY)) * imageHeight).toFloat()
            val halfWidth = extent[index] * imageWidth
            val halfHeight = extent[index] * imageHeight
            paint.color = colors[index]
            if (index and 1 == 0) {
                canvas.drawRect(x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight, paint)
            } else {
                canvas.drawOval(x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight, paint)
            }
        }
        // Draw last, fully opaque, with no border, label, blending, or animation in this ROI.
        paint.color = if (flashing) Color.WHITE else Color.BLACK
        canvas.drawRect(
            imageWidth / 3f, imageHeight / 3f,
            imageWidth * 2f / 3f, imageHeight * 2f / 3f,
            paint,
        )
    }

    private companion object {
        const val PRIMITIVE_COUNT = 480
    }
}
