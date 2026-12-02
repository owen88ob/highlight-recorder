package com.highlightrecorder.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.highlightrecorder.data.FileLogger
import com.highlightrecorder.data.OverlayAction
import com.highlightrecorder.data.SettingsHolder
import com.highlightrecorder.service.RecordingService
import kotlin.math.abs
import kotlin.math.max

/** 服务绑定的悬浮按钮:可选吸边、自由位置、可配置手势及独立保存反馈。 */
class OverlayManager(private val context: Context) {
    companion object {
        private const val TAG = "OverlayManager"
        private const val PREFS = "overlay"
        private const val KEY_X = "pos_x"
        private const val KEY_Y = "pos_y"
        private const val KEY_XF = "pos_x_frac"
        private const val KEY_YF = "pos_y_frac"
        private const val KEY_PIN_TOP = "pos_pinned_top"
        private const val DOUBLE_TAP_MS = 300L
    }

    private val wm = context.getSystemService(WindowManager::class.java)
    private val prefs: SharedPreferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val handler = Handler(Looper.getMainLooper())
    private val taps = OverlayTapGesture(DOUBLE_TAP_MS)
    private var button: FloatingButtonView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var safeArea: OverlaySafeArea? = null
    private var confirmView: View? = null
    private var snapAnimator: ValueAnimator? = null
    private var pressed = false
    private var dragging = false
    private var longPressed = false
    private var busyAtDown = false
    private var busy = false

    val isConfirmDialogShowing: Boolean get() = confirmView != null

    private val singleTap = Runnable {
        if (button != null && taps.timeoutSingle()) performAction(SettingsHolder.current.overlayClickAction)
    }
    private val doubleTap = Runnable {
        if (button != null && taps.timeoutDouble()) performAction(SettingsHolder.current.overlayDoubleClickAction)
    }
    private val longPress = Runnable {
        if (button != null && pressed && !dragging) {
            longPressed = true
            cancelTaps()
            val action = SettingsHolder.current.overlayLongPressAction
            if (action == OverlayAction.SAVE && (busyAtDown || isBusy())) traceBusyRejection("long_press")
            else performAction(action)
        }
    }
    private val refreshBounds = Runnable { refreshGeometry() }

    val isShowing: Boolean get() = button != null
    fun canDraw(): Boolean = Settings.canDrawOverlays(context)

    @SuppressLint("ClickableViewAccessibility")
    fun show() = onMain {
        if (button != null) return@onMain
        if (!canDraw() || SettingsHolder.current.overlayDisabled) {
            Log.i(TAG, "overlay unavailable or disabled")
            return@onMain
        }
        val settings = SettingsHolder.current
        val view = FloatingButtonView(context)
        val size = OverlayPositionHelper.buttonSize(context.resources.displayMetrics.density, settings.overlayScale)
        val safe = screenSafeArea()
        val placementArea = OverlayPositionHelper.movementArea(safe, settings.overlayAutoSnap)
        val restored = if (!settings.overlayAutoSnap && prefs.getBoolean(KEY_PIN_TOP, false)) {
            OverlayPositionHelper.clamp(
                OverlayPosition(prefs.getInt(KEY_X, placementArea.left + dp(16)), 0),
                placementArea, size.touch, size.touch,
            )
        } else if (prefs.contains(KEY_XF)) {
            OverlayPositionHelper.restore(
                OverlayPositionFraction(prefs.getFloat(KEY_XF, 0f), prefs.getFloat(KEY_YF, 0.3f)),
                placementArea, size.touch, size.touch,
            )
        } else {
            OverlayPositionHelper.clamp(
                OverlayPosition(prefs.getInt(KEY_X, placementArea.left + dp(16)), prefs.getInt(KEY_Y, placementArea.top + dp(200))),
                placementArea, size.touch, size.touch,
            )
        }
        val params = WindowManager.LayoutParams(
            size.touch, size.touch,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            // 窗口和安全区统一使用屏幕坐标,系统栏显隐不再改变窗口原点。
            gravity = Gravity.TOP or Gravity.LEFT
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            x = restored.x
            y = restored.y
        }
        view.alpha = settings.overlayAlpha.coerceIn(0f, 1f)
        val saveStatus = RecordingService.saveStatus.value
        busy = saveStatus.saving || saveStatus.blocked
        view.setRecording(RecordingService.state.value == RecordingService.State.Recording)
        view.setFullGameState(RecordingService.fullGameStatus.value.active)
        // 重建只恢复忙碌状态,不重播上次成功的勾号。
        view.setSavingState(busy)
        attachTouch(view, params)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(attached: View) = Unit
            override fun onViewDetachedFromWindow(detached: View) {
                if (button === view) {
                    handler.removeCallbacksAndMessages(null)
                    taps.cancel()
                    pressed = false
                    dragging = false
                    snapAnimator?.cancel()
                    snapAnimator = null
                }
            }
        })
        view.setOnApplyWindowInsetsListener { _, insets ->
            handler.removeCallbacks(refreshBounds)
            handler.post(refreshBounds)
            insets
        }
        view.viewTreeObserver.addOnGlobalLayoutListener {
            handler.removeCallbacks(refreshBounds)
            handler.post(refreshBounds)
        }
        button = view
        lp = params
        safeArea = safe
        try {
            wm.addView(view, params)
            FileLogger.log(TAG, "overlay shown at (${restored.x},${restored.y})")
        } catch (t: RuntimeException) {
            handler.removeCallbacksAndMessages(null)
            view.cancelAnimations()
            button = null
            lp = null
            safeArea = null
            Log.w(TAG, "add overlay", t)
        }
    }

    fun setRecordingState(recording: Boolean) = onMain { button?.setRecording(recording) }

    fun setFullGameState(active: Boolean, triggerStart: Boolean = false, triggerStop: Boolean = false) = onMain {
        button?.setFullGameState(active, triggerStart, triggerStop)
    }

    fun setSavingState(saving: Boolean, success: Boolean? = null) = onMain {
        busy = saving || RecordingService.saveStatus.value.blocked
        if (busy) {
            handler.removeCallbacks(singleTap)
            handler.removeCallbacks(doubleTap)
            if (taps.cancel()) traceBusyRejection("pending_tap")
            // 保存开始前已按下的手势也不能在保存结束后补发。
            if (pressed) busyAtDown = true
        }
        button?.setSavingState(busy, success)
    }

    /** 原地热更新悬浮窗外观属性(透明度/尺寸/文字/图标模式), 绝对不碰现有坐标, 杜绝坐标跳动。 */
    fun updateAppearance() = onMain {
        val view = button ?: return@onMain
        val params = lp ?: return@onMain
        val settings = SettingsHolder.current
        view.updateAppearance()
        val size = OverlayPositionHelper.buttonSize(context.resources.displayMetrics.density, settings.overlayScale)
        if (params.width != size.touch || params.height != size.touch) {
            params.width = size.touch
            params.height = size.touch
            runCatching { wm.updateViewLayout(view, params) }
        }
    }

    fun hide() = onMain {
        handler.removeCallbacksAndMessages(null)
        taps.cancel()
        pressed = false
        dragging = false
        longPressed = false
        snapAnimator?.end()
        snapAnimator = null
        val view = button
        val params = lp
        if (view != null && params != null) persist(position(params), view, params)
        view?.cancelAnimations()
        button = null
        lp = null
        safeArea = null
        if (view != null) {
            try {
                wm.removeView(view)
            } catch (t: RuntimeException) {
                Log.w(TAG, "remove overlay", t)
            }
        }
        FileLogger.log(TAG, "overlay hidden")
    }

    /** 弹出悬浮询问小窗：整局结束后询问用户是「舍弃」、「仅保存」还是「保存并回软件」。 */
    fun showFullGameConfirmDialog(
        durationSec: Long,
        onSave: (openApp: Boolean) -> Unit,
        onDiscard: () -> Unit,
    ) = onMain {
        dismissFullGameConfirmDialog()
        if (!canDraw()) {
            // 无悬浮窗权限时自动兜底保存
            onSave(false)
            return@onMain
        }
        val settings = SettingsHolder.current
        val isDark = when (settings.themeMode) {
            "dark" -> true
            "light" -> false
            else -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        }
        val accentColor = when (settings.themeColor) {
            "ocean_blue" -> if (isDark) 0xFF64B5F6.toInt() else 0xFF1E88E5.toInt()
            "forest_green" -> if (isDark) 0xFF81C784.toInt() else 0xFF2E7D32.toInt()
            "violet" -> if (isDark) 0xFFBA68C8.toInt() else 0xFF7B1FA2.toInt()
            "amber" -> if (isDark) 0xFFFFB74D.toInt() else 0xFFE65100.toInt()
            else -> if (isDark) 0xFFFF6267.toInt() else 0xFFED4247.toInt()
        }
        val bgColor = if (isDark) 0xF5202629.toInt() else 0xF5FFFFFF.toInt()
        val strokeColor = if (isDark) 0xFF363E42.toInt() else 0xFFE0E2DF.toInt()
        val titleColor = if (isDark) 0xFFE6E9E7.toInt() else 0xFF20272C.toInt()
        val bodyColor = if (isDark) 0xFFA4AFB2.toInt() else 0xFF697177.toInt()
        val errorColor = if (isDark) 0xFFFF8A80.toInt() else 0xFFD32F2F.toInt()
        val onAccentColor = if (isDark) 0xFF1A1C1E.toInt() else Color.WHITE

        val safe = screenSafeArea()
        val cardWidth = minOf(dp(340), (safe.width - dp(32)).coerceAtLeast(dp(240)))

        var acted = false
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(16))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(bgColor)
                setStroke(dp(1), strokeColor)
            }
            elevation = dp(12).toFloat()
        }

        val mins = durationSec / 60
        val secs = durationSec % 60
        val timeStr = if (mins > 0) "${mins}分${secs}秒" else "${secs}秒"

        root.addView(TextView(context).apply {
            text = "整局录制已结束"
            setTextColor(titleColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        })

        root.addView(TextView(context).apply {
            text = "本次录制时长 $timeStr，是否保存至素材箱？"
            setTextColor(bodyColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(6), 0, dp(16))
        })

        fun makeBtn(
            label: String,
            textColor: Int,
            fillColor: Int?,
            borderColor: Int?,
            weight: Float,
            delayDismissMs: Long = 0L,
            action: () -> Unit,
        ): TextView = TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(50).toFloat()
                setColor(fillColor ?: Color.TRANSPARENT)
                if (borderColor != null) setStroke(dp(1), borderColor)
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                if (acted) return@setOnClickListener
                acted = true
                if (delayDismissMs > 0L) {
                    // 先保持悬浮窗可见再拉起 Activity, 避免系统提前收回 BAL_ALLOW_SAW_PERMISSION 资格
                    action()
                    handler.postDelayed({ dismissFullGameConfirmDialog() }, delayDismissMs)
                } else {
                    dismissFullGameConfirmDialog()
                    action()
                }
            }
        }

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        btnRow.addView(makeBtn("舍弃", errorColor, null, strokeColor, 0.9f) { onDiscard() })
        btnRow.addView(makeBtn("仅保存", accentColor, null, accentColor, 1.0f) { onSave(false) })
        btnRow.addView(makeBtn("保存并回软件", onAccentColor, accentColor, null, 1.35f, delayDismissMs = 200L) { onSave(true) }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        })

        root.addView(btnRow)

        val params = WindowManager.LayoutParams(
            cardWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
            dimAmount = 0.45f
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        confirmView = root
        try {
            wm.addView(root, params)
            FileLogger.log(TAG, "full-game confirm dialog shown durationSec=$durationSec")
        } catch (t: RuntimeException) {
            confirmView = null
            Log.w(TAG, "add confirm overlay", t)
            onSave(false)
        }
    }

    fun dismissFullGameConfirmDialog() = onMain {
        val view = confirmView ?: return@onMain
        confirmView = null
        try {
            wm.removeView(view)
        } catch (t: RuntimeException) {
            Log.w(TAG, "remove confirm overlay", t)
        }
    }

    fun destroyAll() = onMain {
        hide()
        dismissFullGameConfirmDialog()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTouch(view: FloatingButtonView, params: WindowManager.LayoutParams) {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var start = position(params)
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    snapAnimator = null
                    handler.removeCallbacks(singleTap)
                    handler.removeCallbacks(doubleTap)
                    when (taps.down(event.eventTime)) {
                        OverlayTapGesture.Expired.SINGLE -> performAction(SettingsHolder.current.overlayClickAction)
                        OverlayTapGesture.Expired.DOUBLE -> performAction(SettingsHolder.current.overlayDoubleClickAction)
                        OverlayTapGesture.Expired.NONE -> Unit
                    }
                    downX = event.rawX
                    downY = event.rawY
                    start = position(params)
                    pressed = true
                    dragging = false
                    longPressed = false
                    busyAtDown = isBusy()
                    if (busyAtDown) cancelTaps()
                    handler.removeCallbacks(longPress)
                    handler.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!pressed) return@setOnTouchListener true
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                        dragging = true
                        handler.removeCallbacks(longPress)
                        cancelTaps()
                    }
                    if (dragging) {
                        val safe = OverlayPositionHelper.movementArea(
                            currentSafeArea(), SettingsHolder.current.overlayAutoSnap,
                        )
                        val target = OverlayPositionHelper.clamp(
                            OverlayPosition(start.x + dx.toInt(), start.y + dy.toInt()), safe,
                            params.width, params.height,
                        )
                        move(view, params, target)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPress)
                    if (pressed) {
                        when {
                            dragging -> release(view, params)
                            longPressed -> cancelTaps()
                            busyAtDown || isBusy() -> {
                                cancelTaps()
                                traceBusyRejection("tap")
                            }
                            else -> handleTap(event.eventTime)
                        }
                    }
                    pressed = false
                    dragging = false
                    true
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    handler.removeCallbacks(longPress)
                    cancelTaps()
                    if (dragging) persist(position(params), view, params)
                    pressed = false
                    dragging = false
                    longPressed = false
                    true
                }
                else -> false
            }
        }
    }

    private fun handleTap(now: Long) {
        handler.removeCallbacks(singleTap)
        handler.removeCallbacks(doubleTap)
        val tripleEnabled = SettingsHolder.current.overlayTripleClickAction != OverlayAction.NONE
        when (taps.up(now, tripleEnabled)) {
            OverlayTapGesture.Result.WAIT_FOR_SECOND -> handler.postDelayed(singleTap, DOUBLE_TAP_MS)
            OverlayTapGesture.Result.WAIT_FOR_THIRD -> handler.postDelayed(doubleTap, DOUBLE_TAP_MS)
            OverlayTapGesture.Result.DOUBLE -> performAction(SettingsHolder.current.overlayDoubleClickAction)
            OverlayTapGesture.Result.TRIPLE -> performAction(SettingsHolder.current.overlayTripleClickAction)
        }
    }

    private fun cancelTaps() {
        handler.removeCallbacks(singleTap)
        handler.removeCallbacks(doubleTap)
        taps.cancel()
    }

    private fun release(view: FloatingButtonView, params: WindowManager.LayoutParams) {
        cancelTaps()
        val target = OverlayPositionHelper.released(
            position(params), currentSafeArea(), params.width, params.height, SettingsHolder.current.overlayAutoSnap,
        )
        persist(target, view, params)
        if (!SettingsHolder.current.overlayAutoSnap || target.x == params.x) {
            move(view, params, target)
            return
        }
        snapAnimator?.cancel()
        val startX = params.x
        snapAnimator = ValueAnimator.ofInt(startX, target.x).apply {
            duration = 180
            addUpdateListener { move(view, params, OverlayPosition(it.animatedValue as Int, target.y)) }
            start()
        }
    }

    private fun persist(target: OverlayPosition, view: FloatingButtonView, params: WindowManager.LayoutParams) {
        if (button !== view) return
        val safe = OverlayPositionHelper.movementArea(
            safeArea ?: return, SettingsHolder.current.overlayAutoSnap,
        )
        val clamped = OverlayPositionHelper.clamp(target, safe, params.width, params.height)
        val fraction = OverlayPositionHelper.fractions(clamped, safe, params.width, params.height)
        prefs.edit().putInt(KEY_X, clamped.x).putInt(KEY_Y, clamped.y)
            .putFloat(KEY_XF, fraction.x).putFloat(KEY_YF, fraction.y)
            .putBoolean(KEY_PIN_TOP, clamped.y == 0).apply()
    }

    private fun move(view: FloatingButtonView, params: WindowManager.LayoutParams, target: OverlayPosition) {
        if (button !== view) return
        params.x = target.x
        params.y = target.y
        try {
            wm.updateViewLayout(view, params)
        } catch (t: RuntimeException) {
            snapAnimator?.cancel()
            snapAnimator = null
            Log.w(TAG, "update overlay", t)
        }
    }

    private fun refreshGeometry() {
        val view = button ?: return
        val params = lp ?: return
        if (!view.isAttachedToWindow || view.width == 0) return
        // stable insets are independent of bar visibility; remap only when the usable display changes.
        val next = screenSafeArea()
        val previous = safeArea ?: next
        if (next != previous) {
            snapAnimator?.cancel()
            snapAnimator = null
            handler.removeCallbacks(longPress)
            cancelTaps()
            pressed = false
            dragging = false
            val previousPlacement = OverlayPositionHelper.movementArea(previous, SettingsHolder.current.overlayAutoSnap)
            val nextPlacement = OverlayPositionHelper.movementArea(next, SettingsHolder.current.overlayAutoSnap)
            val target = OverlayPositionHelper.remap(
                position(params), previousPlacement, nextPlacement, params.width, params.height,
                pinnedToTop = !SettingsHolder.current.overlayAutoSnap && prefs.getBoolean(KEY_PIN_TOP, false),
            )
            safeArea = next
            move(view, params, target)
            persist(target, view, params)
        }
    }

    private fun currentSafeArea(): OverlaySafeArea {
        refreshGeometry()
        return safeArea ?: screenSafeArea()
    }

    @Suppress("DEPRECATION")
    private fun screenSafeArea(): OverlaySafeArea {
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = wm.currentWindowMetrics
            val bounds = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            return OverlayPositionHelper.safeArea(
                bounds.left, bounds.top, bounds.width(), bounds.height(),
                insets.left, insets.top, insets.right, insets.bottom,
            )
        }
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        val insets = button?.rootWindowInsets
        val cutoutInsets = if (Build.VERSION.SDK_INT >= 28) {
            insets?.displayCutout?.let {
                intArrayOf(it.safeInsetLeft, it.safeInsetTop, it.safeInsetRight, it.safeInsetBottom)
            }
        } else null
        fun systemDimension(name: String): Int {
            val id = context.resources.getIdentifier(name, "dimen", "android")
            return if (id == 0) 0 else context.resources.getDimensionPixelSize(id)
        }
        val landscape = metrics.widthPixels > metrics.heightPixels
        return OverlayPositionHelper.safeArea(
            0, 0, metrics.widthPixels, metrics.heightPixels,
            max(insets?.stableInsetLeft ?: 0, cutoutInsets?.get(0) ?: 0),
            max(insets?.stableInsetTop ?: systemDimension("status_bar_height"), cutoutInsets?.get(1) ?: 0),
            max(insets?.stableInsetRight ?: if (landscape) systemDimension("navigation_bar_width") else 0, cutoutInsets?.get(2) ?: 0),
            max(insets?.stableInsetBottom ?: if (!landscape) systemDimension("navigation_bar_height") else 0, cutoutInsets?.get(3) ?: 0),
        )
    }

    private fun isBusy(): Boolean {
        val status = RecordingService.saveStatus.value
        return busy || status.saving || status.blocked
    }

    private fun traceBusyRejection(gesture: String) {
        FileLogger.log(TAG, "action=overlay_tap phase=rejected reason=save_busy gesture=$gesture queued=false")
    }

    private fun performAction(action: OverlayAction) {
        when (action) {
            OverlayAction.NONE -> Unit
            OverlayAction.SAVE -> onClick()
            OverlayAction.OPEN_APP -> openApp()
            OverlayAction.TOGGLE_FULL_GAME -> {
                val fullGame = RecordingService.fullGameStatus.value
                val actionName = if (fullGame.active) RecordingService.ACTION_FULL_GAME_STOP else RecordingService.ACTION_FULL_GAME_START
                sendServiceAction(actionName)
            }
            OverlayAction.STOP_RECORDING -> sendServiceAction(RecordingService.ACTION_STOP)
        }
    }

    fun openApp(route: String? = null) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        if (route != null) launch.putExtra("extra_route", route)
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching {
            if (Build.VERSION.SDK_INT >= 34) {
                val opts = android.app.ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(
                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                    )
                android.app.PendingIntent.getActivity(
                    context,
                    if (route == null) 101 else 102,
                    launch,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
                ).send(context, 0, null, null, null, null, opts.toBundle())
            } else {
                context.startActivity(launch)
            }
        }.onFailure {
            runCatching { context.startActivity(launch) }
                .onFailure { err -> Log.w(TAG, "open app", err) }
        }
    }

    /** 最终可保存性由服务统一闸门处理,不把 Saving 误报为未录制。 */
    private fun onClick() = sendServiceAction(RecordingService.ACTION_SAVE)

    private fun sendServiceAction(action: String) {
        runCatching { context.startService(Intent(context, RecordingService::class.java).setAction(action)) }
            .onFailure { Log.w(TAG, "service action $action", it) }
    }

    private fun position(params: WindowManager.LayoutParams) = OverlayPosition(params.x, params.y)
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()
    private fun onMain(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else handler.post { action() }
    }
}
