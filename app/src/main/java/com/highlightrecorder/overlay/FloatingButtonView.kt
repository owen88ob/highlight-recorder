package com.highlightrecorder.overlay

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import com.highlightrecorder.data.SettingsHolder

/** 保留自定义中心文字和静态录制指示点;保存反馈由设置单独控制。 */
class FloatingButtonView(context: Context) : FrameLayout(context) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val dot: View
    private val label: TextView
    private val iconView: IconGraphicView
    private val feedback = SaveFeedbackView(context)
    private val circle: FrameLayout
    private val circleDrawable = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        intArrayOf(0xE4475664.toInt(), 0xDF222D38.toInt(), 0xE5141B25.toInt()),
    ).apply {
        shape = GradientDrawable.OVAL
        setStroke(dp(1), 0xA5CEE0EC.toInt())
    }
    private var spinner: ValueAnimator? = null
    private var popAnimator: ValueAnimator? = null
    private var recording = false
    private var saving = false
    private var fullGameActive = false
    private var successHandled = false
    private var detached = false
    private val clearSuccess = Runnable {
        feedback.success = false
        updateCenter()
        feedback.invalidate()
    }

    init {
        val settings = SettingsHolder.current
        val size = OverlayPositionHelper.buttonSize(resources.displayMetrics.density, settings.overlayScale)
        circle = FrameLayout(context).apply {
            background = circleDrawable
        }
        addView(circle, LayoutParams(size.visible, size.visible, Gravity.CENTER))
        iconView = IconGraphicView(context).apply {
            visibility = if (settings.overlayIconMode) VISIBLE else GONE
        }
        circle.addView(iconView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        label = TextView(context).apply {
            text = settings.overlayLabel.trim().take(4).ifBlank { "存" }
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            maxLines = 1
            setAutoSizeTextTypeUniformWithConfiguration(8, 18, 1, TypedValue.COMPLEX_UNIT_SP)
            gravity = Gravity.CENTER
            visibility = if (settings.overlayIconMode) GONE else VISIBLE
        }
        circle.addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        circle.addView(feedback, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFFFF837C.toInt())
                setStroke(dp(1), 0xFF26313D.toInt())
            }
            visibility = GONE
        }
        circle.addView(dot, LayoutParams(dp(8), dp(8), Gravity.TOP or Gravity.END).apply {
            topMargin = dp(4)
            marginEnd = dp(4)
        })
        // 缩放实际圆形尺寸,最小触摸窗口仍为 48dp,不再用 View.scale 缩小触摸目标。
        minimumWidth = size.touch
        minimumHeight = size.touch
        layoutParams = ViewGroup.LayoutParams(size.touch, size.touch)
        contentDescription = "悬浮录制按钮"
    }

    /** 原地热更新悬浮球外观属性(透明度/大小/文字/图标模式), 不破坏现有窗口坐标。 */
    fun updateAppearance() = onMain {
        val currentSettings = SettingsHolder.current
        alpha = currentSettings.overlayAlpha.coerceIn(0f, 1f)
        updateCenter()
        updateSpinner()
        val size = OverlayPositionHelper.buttonSize(resources.displayMetrics.density, currentSettings.overlayScale)
        val circleLp = circle.layoutParams
        if (circleLp != null && (circleLp.width != size.visible || circleLp.height != size.visible)) {
            circleLp.width = size.visible
            circleLp.height = size.visible
            circle.layoutParams = circleLp
        }
        minimumWidth = size.touch
        minimumHeight = size.touch
        val rootLp = layoutParams
        if (rootLp != null && (rootLp.width != size.touch || rootLp.height != size.touch)) {
            rootLp.width = size.touch
            rootLp.height = size.touch
            layoutParams = rootLp
        }
        feedback.invalidate()
    }

    fun setRecording(recording: Boolean) = onMain {
        this.recording = recording
        updateRecordingDot()
    }

    fun setSavingState(saving: Boolean, success: Boolean? = null) = onMain {
        this.saving = saving
        if (!saving && success == true && successHandled) return@onMain
        mainHandler.removeCallbacks(clearSuccess)
        feedback.success = false
        if (saving || success != true) successHandled = false
        if (!saving && success == true && !successHandled) {
            successHandled = true
            if (SettingsHolder.current.saveVisualFeedback && isAttachedToWindow) {
                feedback.success = true
                mainHandler.postDelayed(clearSuccess, 800L)
            }
        }
        updateCenter()
        updateSpinner()
        feedback.invalidate()
    }

    private fun updateCenter() {
        val settings = SettingsHolder.current
        val showCenter = !feedback.success || !settings.saveVisualFeedback
        iconView.visibility = if (showCenter && settings.overlayIconMode) VISIBLE else GONE
        label.visibility = if (showCenter && !settings.overlayIconMode) VISIBLE else GONE
        if (!settings.overlayIconMode) label.text = settings.overlayLabel.trim().take(4).ifBlank { "存" }
    }

    /** 设置整局录制状态，并触发专属的开始/结束动效与视觉标识。 */
    fun setFullGameState(active: Boolean, triggerStart: Boolean = false, triggerStop: Boolean = false) = onMain {
        fullGameActive = active
        updateCircleAppearance()
        if (triggerStart && isAttachedToWindow) {
            playStartPopAnimation()
        } else if (triggerStop && isAttachedToWindow) {
            playStopDoneAnimation()
        }
    }

    private fun updateCircleAppearance() {
        val rim = if (fullGameActive) 0xFFFFC780.toInt() else 0xA5CEE0EC.toInt()
        circleDrawable.setStroke(dp(if (fullGameActive) 2 else 1), rim)
        iconView.invalidate()
    }

    private fun playStartPopAnimation() {
        popAnimator?.cancel()
        popAnimator = ValueAnimator.ofFloat(1f, 0.85f, 1.15f, 1f).apply {
            duration = 260
            interpolator = android.view.animation.OvershootInterpolator()
            addUpdateListener {
                val scale = it.animatedValue as Float
                circle.scaleX = scale
                circle.scaleY = scale
            }
            start()
        }
    }

    private fun playStopDoneAnimation() {
        popAnimator?.cancel()
        // 瞬间闪烁翠绿确认光环（500ms），随后平滑恢复为默认细框
        circleDrawable.setStroke(dp(2.5f), 0xFF9AECCB.toInt())
        circle.background = circleDrawable
        mainHandler.postDelayed({
            if (!fullGameActive) {
                updateCircleAppearance()
            }
        }, 500L)
    }

    /** hide/detach 都可调用;全部动画和延迟任务在主线程停止。 */
    fun cancelAnimations() = onMain {
        mainHandler.removeCallbacksAndMessages(null)
        spinner?.cancel()
        spinner = null
        popAnimator?.cancel()
        popAnimator = null
        circle.scaleX = 1f
        circle.scaleY = 1f
        dot.alpha = 1f
        feedback.saving = false
        feedback.success = false
        updateCenter()
        feedback.invalidate()
        successHandled = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        detached = false
        updateRecordingDot()
        updateSpinner()
    }

    override fun onDetachedFromWindow() {
        cancelAnimations()
        detached = true
        super.onDetachedFromWindow()
    }

    private fun updateRecordingDot() {
        // 静态常亮指示录制中,坚决避免在悬浮球运行无限高频动画(防止每 8ms 触发一次 View invalidate / Surface 提交抢占前台游戏 GPU/CPU)
        dot.alpha = 1f
        dot.visibility = if (recording) VISIBLE else GONE
    }

    private fun updateSpinner() {
        feedback.saving = saving && SettingsHolder.current.saveVisualFeedback
        if (feedback.saving && isAttachedToWindow) {
            if (spinner == null) {
                spinner = ValueAnimator.ofFloat(0f, 360f).apply {
                    duration = 900
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener {
                        if (SettingsHolder.current.saveVisualFeedback) {
                            feedback.angle = it.animatedValue as Float
                            feedback.invalidate()
                        } else {
                            updateSpinner()
                            feedback.invalidate()
                        }
                    }
                    start()
                }
            }
        } else {
            spinner?.cancel()
            spinner = null
        }
    }

    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!detached) action()
        } else {
            mainHandler.post { if (!detached) action() }
        }
    }

    private inner class SaveFeedbackView(context: Context) : View(context) {
        var saving = false
        var success = false
        var angle = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val arc = RectF()
        private val check = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // 即便设置刚变化、动画尚未收到新状态,也绝不绘制关闭的反馈。
            if (!SettingsHolder.current.saveVisualFeedback) return
            if (saving) {
                val inset = dp(3).toFloat()
                arc.set(inset, inset, width - inset, height - inset)
                paint.color = 0xFFB9EBF7.toInt()
                canvas.drawArc(arc, angle, 100f, false, paint)
            } else if (success) {
                paint.color = 0xFF9AECCB.toInt()
                check.reset()
                check.moveTo(width * 0.29f, height * 0.51f)
                check.lineTo(width * 0.44f, height * 0.66f)
                check.lineTo(width * 0.73f, height * 0.35f)
                canvas.drawPath(check, paint)
            }
        }
    }

    /** 以 24 单位画布绘制白色摄像机，圆角机身与右侧镜头相接。 */
    private inner class IconGraphicView(context: Context) : View(context) {
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
        private val body = RectF(5.5f, 8f, 14.8f, 16f)
        private val lens = Path().apply {
            moveTo(14.5f, 11f)
            lineTo(18.9f, 8.5f)
            lineTo(18.9f, 15.5f)
            lineTo(14.5f, 13f)
            close()
        }

        override fun onDraw(canvas: Canvas) {
            canvas.save()
            canvas.scale(width / 24f, height / 24f)
            ink.style = Paint.Style.STROKE
            ink.strokeCap = Paint.Cap.ROUND
            ink.strokeWidth = 0.65f
            ink.color = if (fullGameActive) 0xDFFFD392.toInt() else 0xBBC2E3EE.toInt()
            canvas.drawArc(3.3f, 3.3f, 20.7f, 20.7f, 100f, 120f, false, ink)
            canvas.drawArc(3.3f, 3.3f, 20.7f, 20.7f, 280f, 70f, false, ink)
            ink.style = Paint.Style.FILL
            ink.color = Color.WHITE
            canvas.drawRoundRect(body, 1.4f, 1.4f, ink)
            canvas.drawPath(lens, ink)
            canvas.restore()
        }
    }

    private fun dp(v: Float): Int =
        (TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics) + 0.5f).toInt()
    private fun dp(v: Int): Int = dp(v.toFloat())
}
