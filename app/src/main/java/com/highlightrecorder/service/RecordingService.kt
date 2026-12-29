package com.highlightrecorder.service

import com.highlightrecorder.data.RecordingFiles
import com.highlightrecorder.data.TransientCacheCleaner
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.widget.Toast
import com.highlightrecorder.MainActivity
import com.highlightrecorder.buffer.ClipWriter
import com.highlightrecorder.capture.CaptureNotices
import com.highlightrecorder.capture.CapturePipeline
import com.highlightrecorder.capture.NightDisplayHelper
import com.highlightrecorder.data.AudioSource
import com.highlightrecorder.data.FileLogger
import com.highlightrecorder.data.SettingsHolder
import com.highlightrecorder.data.needsMic
import com.highlightrecorder.overlay.OverlayManager
import com.highlightrecorder.ui.PermissionHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 前台采集服务。采集会话与保存任务各自拥有生命周期，保存不会暂停采集。 */
class RecordingService : Service() {

    companion object {
        private const val TAG = "RecordingService"
        const val ACTION_START = "com.highlightrecorder.action.START"
        const val ACTION_STOP = "com.highlightrecorder.action.STOP"
        const val ACTION_SAVE = "com.highlightrecorder.action.SAVE"
        const val ACTION_FULL_GAME_START = "com.highlightrecorder.action.FULL_GAME_START"
        const val ACTION_FULL_GAME_STOP = "com.highlightrecorder.action.FULL_GAME_STOP"
        const val ACTION_REFRESH_OVERLAY = "com.highlightrecorder.action.REFRESH_OVERLAY"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_FULL_GAME_ONLY = "extra_full_game_only"

        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1001
        private const val SAVE_COOLDOWN_MS = 700L
        private const val SAVE_PROGRESS_TIMEOUT_MS = 15_000L
        private const val SAVE_TOTAL_TIMEOUT_MS = 60_000L
        /** 内存降级后,内存信号静默超过此时长才恢复码率(防持续压力下 restore/degrade 振荡)。 */
        private const val MEMORY_RESTORE_COOLDOWN_MS = 30_000L

        // Single feedback source. Lives in the service so it also works in
        // "无悬浮窗模式", where no FloatingButtonView exists.
        private val HAPTIC_ACCEPT = longArrayOf(0, 20)
        private val HAPTIC_SUCCESS = longArrayOf(0, 16, 70, 16)
        private val HAPTIC_FAILURE = longArrayOf(0, 30, 60, 30, 60, 30)
        private val HAPTIC_CANCEL = longArrayOf(0, 18)
        private val HAPTIC_FULL_GAME_START = longArrayOf(0, 30, 70, 50)
        private val HAPTIC_FULL_GAME_STOP = longArrayOf(0, 40, 80, 20, 60, 20)

        val state = MutableStateFlow<State>(State.Idle)
        val bufferedSeconds = MutableStateFlow(0)
        val savedEvents = MutableSharedFlow<SavedEvent>(extraBufferCapacity = 4)
        val saveStatus = MutableStateFlow(SaveStatus())
        val fullGameStatus = MutableStateFlow(FullGameStatus())
        val fullGamePublishedEvents = MutableSharedFlow<Boolean>(extraBufferCapacity = 4)
        /** 单应用目标被系统界面或其他应用完全遮住时，会话仍在等待，而不是录制故障。 */
        val captureStatus = MutableStateFlow(CaptureStatus())
        private val authorizationNotice = MutableStateFlow<String?>(null)

        /** 回到 Activity 后消费一次，不把后台撤销误显示成新一轮的录制状态。 */
        fun consumeAuthorizationNotice(): String? = authorizationNotice.value.also {
            authorizationNotice.value = null
        }

        // These outlive a Service instance. A native muxer call may still be executing after
        // stop/destroy/restart; neither coroutine cancellation nor a timeout can unlock it.
        private val sessions = RecordingSessionGate()
        private val saves = SaveCoordinator(
            cooldownMs = SAVE_COOLDOWN_MS,
            progressTimeoutMs = SAVE_PROGRESS_TIMEOUT_MS,
            totalTimeoutMs = SAVE_TOTAL_TIMEOUT_MS,
        )
        private val saveWorkers = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun startIntent(context: Context, resultCode: Int, data: Intent, fullGameOnly: Boolean = false): Intent =
            Intent(context, RecordingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_FULL_GAME_ONLY, fullGameOnly)
            }
    }

    sealed class State {
        data object Idle : State()
        data object Recording : State()
        /** Kept for source compatibility; saving no longer changes capture state. */
        data object Saving : State()
        data class Error(val message: String) : State()
    }

    data class SaveStatus(
        val saving: Boolean = false,
        val phase: String? = null,
        val message: String? = null,
        val sequence: Long = 0,
        val success: Boolean? = null,
        val blocked: Boolean = false,
    )

    data class SavedEvent(val uri: String, val durationMs: Long)
    data class CaptureStatus(val awaitingTarget: Boolean = false)

    data class FullGameStatus(
        val active: Boolean = false,
        val stopping: Boolean = false,
        val fullGameOnly: Boolean = false,
        val seconds: Long = 0L,
        val bytes: Long = 0L,
        val message: String? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeSession: Long? = null
    private var pipeline: CapturePipeline? = null
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var ticker: Job? = null
    private var overlay: OverlayManager? = null
    private var fullGame: com.highlightrecorder.buffer.FullGameSession? = null
    // Main-thread ownership passes from capture to confirmation and then to the publisher.
    private var awaitingDecision: com.highlightrecorder.buffer.FullGameSession? = null
    private var taskRemoved = false
    private var fullGameJob: Job? = null
    private var fullGameCommitJob: Job? = null
    private var fullGameOnlySession = false
    private var pendingAutoStartFullGame = false
    private var audioSettled = false
    private var audioStartTimeNs = 0L
    private var overlaySaving: Boolean? = null
    private var foregroundStarted = false
    private var receiverRegistered = false
    private var screenReceiverRegistered = false
    /** API<34 熄屏标记:无可见性回调,用广播驱动采集门,避免熄屏黑帧入缓冲。 */
    private var screenOff = false
    /** 受保护内容全黑提示只发一次,恢复可见/亮度恢复后复位。 */
    private var blackNoticeShown = false
    private var destroyed = false
    private var degraded = false
    /** 最近一次内存压力降级时刻;内存信号静默超过冷却期才恢复码率,避免持续压力下 restore/degrade 振荡。 */
    private var lastMemoryDegradeMs = 0L
    /** 上次实测帧率诊断日志时刻(约 10s 一次,仅诊断不调节)。 */
    private var lastFpsLogMs = 0L
    private var actionSequence = 0L
    private var lastGuardReason: String? = null
    private var lastGuardMs = 0L
    private var suppressedGuards = 0
    private var singleAppCapture: SingleAppCapturePolicy? = null
    var isFullScreenCapture: Boolean = false
        private set

    private val batteryReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (state.value != State.Recording || pipeline == null) return
            when (intent.action) {
                Intent.ACTION_BATTERY_LOW -> degrade("电量低，已降低录制码率")
                Intent.ACTION_BATTERY_OKAY -> restore()
            }
        }
    }

    /** API<34 没有投屏可见性回调,熄屏不会自动停投影;用屏幕广播驱动采集门,熄屏期间不入黑帧。 */
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (state.value != State.Recording || pipeline == null) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOff = true
                    refreshCaptureGate()
                    updateNotification(captureStateMessage())
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    if (!screenOff) return
                    screenOff = false
                    refreshCaptureGate()
                    updateNotification(captureStateMessage())
                }
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (pipeline == null || state.value != State.Recording) return
        val action = RecordingMemoryPolicy.action(level)
        trace("memory", "level=$level action=$action")
        when (action) {
            RecordingMemoryPolicy.Action.STOP -> stopRecording(
                "memory_running_critical", message = "内存严重不足，录制已停止",
            )
            RecordingMemoryPolicy.Action.REDUCE_BITRATE -> {
                lastMemoryDegradeMs = SystemClock.elapsedRealtime()
                degrade("内存不足，已降低录制码率")
            }
            RecordingMemoryPolicy.Action.IGNORE -> Unit
        }
    }

    private fun degrade(reason: String) {
        val p = pipeline ?: return
        if (degraded || state.value != State.Recording) return
        degraded = true
        // 以编码器实际生效码率为基准减半(高码率档已按分辨率补足,不能用配置值,否则减半后远低于实际)。
        p.adjustBitrate(p.currentBitrateBps / 2)
        p.requestKeyFrame()
        updateNotification(reason)
        trace("degrade", "reason=$reason bitrate=${p.currentBitrateBps / 2}")
    }

    private fun restore() {
        val p = pipeline ?: return
        if (!degraded || state.value != State.Recording) return
        degraded = false
        lastMemoryDegradeMs = 0L
        p.adjustBitrate(p.currentBitrateBps)
        p.requestKeyFrame()
        updateNotification("高光回录运行中")
        trace("restore", "bitrate_restored=${p.currentBitrateBps}")
    }

    /**
     * 内存压力缓解后恢复码率:Android 没有"内存已恢复"回调(trim 级别是类别而非有序压力),
     * 以"内存降级信号静默超过冷却期"判定压力已缓解,定时尝试恢复。
     * 修复内存触发的半码率粘滞到会话结束(整局长会话尤其受影响,设置页仍显示原码率)。
     * 电池触发的降级仍由 ACTION_BATTERY_OKAY 恢复(lastMemoryDegradeMs=0 时此处不介入)。
     */
    private fun maybeRestoreBitrate(p: CapturePipeline) {
        if (!degraded || lastMemoryDegradeMs == 0L) return
        if (SystemClock.elapsedRealtime() - lastMemoryDegradeMs < MEMORY_RESTORE_COOLDOWN_MS) return
        restore()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (taskRemoved) return START_NOT_STICKY
        runCatching { com.highlightrecorder.data.MaterialStore.get(applicationContext) }
            .onFailure {
                trace("material_recovery", "index unavailable")
                com.highlightrecorder.data.FileLogger.log(TAG, "material index unavailable", it)
            }
        trace("action", "sequence=${++actionSequence} action=${intent?.action} startId=$startId")
        when (intent?.action) {
            ACTION_START -> {
                if (activeSession != null || pipeline != null) {
                    guard("already_recording")
                } else {
                    val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                    @Suppress("DEPRECATION")
                    val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                    val fullGameOnly = intent.getBooleanExtra(EXTRA_FULL_GAME_ONLY, false)
                    if (data == null) {
                        fail("缺少 MediaProjection 授权数据", "missing_projection_data")
                    } else {
                        startRecording(resultCode, data, fullGameOnly)
                    }
                }
            }
            ACTION_STOP -> {
                if (fullGameOnlySession && fullGame != null) {
                    stopFullGame("action_stop", allowConfirmDialog = true)
                } else {
                    stopRecording("action_stop")
                }
            }
            ACTION_SAVE -> saveClip()
            ACTION_FULL_GAME_START -> startFullGame()
            ACTION_FULL_GAME_STOP -> stopFullGame("手动结束整局", allowConfirmDialog = true)
            "com.highlightrecorder.action.DIAGNOSTIC_SAVE" -> {
                if (com.highlightrecorder.BuildConfig.DEBUG) saveClip(compareMuxOrder = true)
            }
            "com.highlightrecorder.action.DIAGNOSTIC_REVOKE" -> {
                if (com.highlightrecorder.BuildConfig.DEBUG) projection?.stop()
            }
            ACTION_REFRESH_OVERLAY -> refreshOverlay()
            else -> {
                guard(if (intent == null) "restart_without_projection_grant" else "unknown_action")
                if (pipeline == null) stopSelf()
            }
        }
        // A restarted service cannot reuse a dead MediaProjection grant.
        return START_NOT_STICKY
    }

    private fun startRecording(resultCode: Int, data: Intent, fullGameOnly: Boolean = false) {
        val session = sessions.begin()
        activeSession = session
        fullGameOnlySession = fullGameOnly
        pendingAutoStartFullGame = fullGameOnly
        val settings = SettingsHolder.current
        val isFullScreen = when {
            Build.VERSION.SDK_INT < 34 -> true
            data.hasExtra("screen_share_type") -> data.getIntExtra("screen_share_type", -1) != 1
            else -> !settings.captureSingleApp
        }
        isFullScreenCapture = isFullScreen
        singleAppCapture = if (!isFullScreen) SingleAppCapturePolicy(true) else null
        captureStatus.value = CaptureStatus()
        audioSettled = (settings.audioSource == AudioSource.MUTE)
        audioStartTimeNs = System.nanoTime()
        var stage = "前台服务启动"
        try {
            startForegroundWithType(settings.audioSource.needsMic())
            stage = "获取屏幕录制授权"
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val proj = mpm.getMediaProjection(resultCode, data)
            projection = proj
            val callback = object : MediaProjection.Callback() {
                override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                    mainHandler.post {
                        if (destroyed || activeSession != session ||
                            !sessions.isCurrent(session) || projection !== proj
                        ) {
                            guard("stale_projection_visibility", session)
                        } else {
                            isFullScreenCapture = false
                            pipeline?.isFullScreenCapture = false
                            onCaptureContentVisibility(session, proj, isVisible)
                        }
                    }
                }

                override fun onStop() {
                    mainHandler.post {
                        if (destroyed || activeSession != session || !sessions.isCurrent(session) || projection !== proj) {
                            guard("stale_projection_stop", session)
                        } else {
                            if (singleAppCapture != null) {
                                val notice = "目标应用已退出或系统已撤销单应用授权，请重新选择应用并确认授权"
                                authorizationNotice.value = notice
                                stopRecording("projection_stopped", message = notice)
                            } else {
                                stopRecording("projection_stopped", message = "屏幕录制已结束")
                            }
                        }
                    }
                }
            }
            projectionCallback = callback
            proj.registerCallback(callback, mainHandler)

            stage = "编码器初始化"
            val p = CapturePipeline(
                context = this,
                settings = settings,
                projection = proj,
                enableReplayBuffer = !fullGameOnly,
                isFullScreenCapture = isFullScreen,
            )
            pipeline = p
            p.listener = object : CapturePipeline.Listener {
                override fun onError(t: Throwable) = pipelineCallback(session, p, "encoder_error") {
                    FileLogger.log(TAG, "pipeline error session=$session", t)
                    fail("编码出错: ${describe(t)}", "pipeline_error")
                }

                override fun onVideoFormat(format: MediaFormat) = pipelineCallback(session, p, "video_format") {
                    if (fullGame != null) {
                        fullGame?.replaceFormat(format, p.audioFormat)
                    } else if (pendingAutoStartFullGame) {
                        maybeAutoStartFullGame(session, p)
                    }
                }

                override fun onAudioFormat(format: MediaFormat) = pipelineCallback(session, p, "audio_format") {
                    audioSettled = true
                    if (pendingAutoStartFullGame) maybeAutoStartFullGame(session, p)
                }

                override fun onRotationChanged() = pipelineCallback(session, p, "rotation") {
                    // 重建后的新编码器按全码率启动;若仍在降级态,重放减半,
                    // 否则 degraded=true 残留但实际已回满,后续 degrade 被守卫吞掉(标志与实际失同步)。
                    if (degraded) p.adjustBitrate(p.currentBitrateBps / 2)
                    if (overlay?.isConfirmDialogShowing != true) {
                        rebuildOverlay(session, p)
                    }
                    updateNotification(if (fullGameOnlySession) "画面编码已重启，继续整局录制" else "画面编码已重启，缓冲已重建")
                }

                override fun onAudioUnavailable(reason: String) = pipelineCallback(session, p, "audio_unavailable") {
                    audioSettled = true
                    trace("audio_unavailable", "reason=$reason", session)
                    updateNotification("音频不可用，已静音录制($reason)")
                    if (pendingAutoStartFullGame) maybeAutoStartFullGame(session, p)
                }
            }
            p.start()
            state.value = State.Recording
            screenOff = !isScreenInteractive()
            blackNoticeShown = false
            // 护眼兜底引导:仅当 GPU 补偿通路不可用(回退直连)时成片才会偏黄,此时提示用户手动关护眼;
            // 补偿通路生效时成片已中性,不打扰。
            if (!p.colorCorrectionActive && NightDisplayHelper.isNightLightActive(this)) {
                val notice = CaptureNotices.eyeCareTintNotice(true)
                if (notice != null) {
                    FileLogger.log(TAG, "eye-care guidance shown fullscreen=$isFullScreen")
                    updateNotification(notice)
                    mainHandler.post { Toast.makeText(this, notice, Toast.LENGTH_LONG).show() }
                }
            }
            refreshCaptureGate()
            singleAppCapture?.awaitingTarget?.let {
                captureStatus.value = CaptureStatus(awaitingTarget = it)
            }
            // Keep a still-running writer's busy/blocked flags, but drop the previous
            // session's success/failure text so it cannot appear under the new save button.
            saveStatus.value = saveStatus.value.copy(message = null, success = null)
            fullGameStatus.value = if (fullGameOnly) {
                FullGameStatus(fullGameOnly = true, message = "正在启动纯整局录制...")
            } else {
                FullGameStatus()
            }
            degraded = false
            lastMemoryDegradeMs = 0L
            startTicker(session, p)
            showOverlay(session, p)
            runCatching {
                registerReceiver(batteryReceiver, android.content.IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_LOW)
                    addAction(Intent.ACTION_BATTERY_OKAY)
                })
                receiverRegistered = true
            }.onFailure { FileLogger.log(TAG, "battery receiver unavailable", it) }
            // API<34 无可见性回调,熄屏用广播关门;34+ 由可见性回调/onStop 覆盖,不重复注册。
            if (Build.VERSION.SDK_INT < 34) {
                runCatching {
                    registerReceiver(screenReceiver, android.content.IntentFilter().apply {
                        addAction(Intent.ACTION_SCREEN_OFF)
                        addAction(Intent.ACTION_SCREEN_ON)
                        addAction(Intent.ACTION_USER_PRESENT)
                    })
                    screenReceiverRegistered = true
                }.onFailure { FileLogger.log(TAG, "screen receiver unavailable", it) }
            }
            trace("start", "rewind=${settings.rewindSeconds}s fullGameOnly=$fullGameOnly", session)
            if (pendingAutoStartFullGame) {
                maybeAutoStartFullGame(session, p)
            }
        } catch (t: Throwable) {
            FileLogger.log(TAG, "start failed session=$session stage=$stage", t)
            if (activeSession == session && sessions.isCurrent(session)) {
                fail("启动失败[$stage]: ${describe(t)}", "start_failed")
            } else {
                guard("stale_start_failure", session)
            }
        }
    }

    private fun onCaptureContentVisibility(session: Long, proj: MediaProjection, visible: Boolean) {
        val policy = singleAppCapture ?: return
        if (!policy.onContentVisibilityChanged(visible) || projection !== proj || activeSession != session) return
        captureStatus.value = CaptureStatus(awaitingTarget = policy.awaitingTarget)
        trace("capture_visibility", "visible=$visible awaiting=${policy.awaitingTarget}", session)
        blackNoticeShown = false
        refreshCaptureGate()
        if (visible) {
            pipeline?.requestKeyFrame()
            pipeline?.let { maybeAutoStartFullGame(session, it) }
        }
        updateNotification(captureStateMessage())
    }

    /** 屏幕是否可交互(亮屏)。minSdk=26,PowerManager.isInteractive 恒可用。 */
    private fun isScreenInteractive(): Boolean =
        getSystemService(PowerManager::class.java)?.isInteractive ?: true

    /**
     * 汇总可见性采集门:单应用目标不可见或熄屏时关闭,视频/音频包都不入缓冲与整局。
     * 未知可见性(contentVisible=null)不关门,保留真实画面;与看门狗的豁免哲学一致。
     */
    private fun refreshCaptureGate() {
        val p = pipeline ?: return
        val targetHidden = singleAppCapture?.awaitingTarget == true
        val open = !targetHidden && !screenOff && isScreenInteractive()
        p.setCaptureGate(open)
    }

    private fun captureStateMessage(): String = when {
        screenOff -> "熄屏中，已暂停画面写入"
        captureStatus.value.awaitingTarget && fullGameOnlySession -> "已离开目标应用，整局录制等待返回"
        captureStatus.value.awaitingTarget -> "已离开目标应用，回录等待返回"
        fullGameOnlySession -> "纯整局录制运行中"
        else -> "高光回录运行中"
    }

    private fun maybeAutoStartFullGame(session: Long, p: CapturePipeline) {
        if (!isRecordingSession(session, p) || !pendingAutoStartFullGame || captureStatus.value.awaitingTarget) return
        if (p.videoFormat != null && audioSettled) {
            pendingAutoStartFullGame = false
            startFullGame()
            p.requestKeyFrame()
        }
    }

    /** All callback mutations are serialized on Main and checked again after dispatch. */
    private fun pipelineCallback(session: Long, p: CapturePipeline, action: String, block: () -> Unit) {
        mainHandler.post {
            if (isRecordingSession(session, p)) block() else guard("stale_$action", session)
        }
    }

    private fun isRecordingSession(session: Long, p: CapturePipeline): Boolean =
        !destroyed && activeSession == session &&
            sessions.accepts(session, p, pipeline, state.value == State.Recording)

    private fun describe(t: Throwable): String = generateSequence(t) { it.cause }
        .take(5)
        .joinToString(" ← ") { "${it.javaClass.simpleName}(${it.message ?: "无详情"})" }

    private fun stopRecording(reason: String, terminal: State = State.Idle, message: String? = null) {
        trace("stop", "reason=$reason terminal=${terminal.javaClass.simpleName}")
        cleanup(reason)
        state.value = terminal
        captureStatus.value = CaptureStatus()
        bufferedSeconds.value = 0
        removeForeground()
        message?.let { postStoppedNotification(it) }
        stopSelf()
    }

    private fun fail(message: String, reason: String) {
        FileLogger.log(TAG, "FAIL session=$activeSession reason=$reason message=$message")
        stopRecording(reason, State.Error(message), message)
    }

    private fun startFullGame() {
        val session = activeSession
        val p = pipeline
        if (session == null || p == null || !isRecordingSession(session, p)) {
            guard("full_game_not_recording")
            return
        }
        if (fullGame != null) {
            guard("full_game_already_active", session)
            return
        }
        if (fullGameStatus.value.stopping || overlay?.isConfirmDialogShowing == true) {
            guard("full_game_busy", session)
            return
        }
        val format = p.videoFormat
        if (format == null) {
            guard("full_game_format_not_ready", session)
            return
        }
        val sessionWriter = com.highlightrecorder.buffer.FullGameSession(
            this, saveWorkers,
            onError = { message ->
                mainHandler.post {
                    fullGameStatus.value = fullGameStatus.value.copy(message = message)
                    updateNotification(message)
                }
            },
            onSpaceCheck = { filesDir.usableSpace > 512L * 1024 * 1024 },
        )
        try {
            RecordingFiles.claim(sessionWriter.id)
            sessionWriter.start(format, p.audioFormat)
            fullGame = sessionWriter
            p.fullGame = sessionWriter
            fullGameStatus.value = FullGameStatus(
                active = true,
                fullGameOnly = fullGameOnlySession,
                message = if (fullGameOnlySession) "独立整局录制中(未开回录 · 省电防卡)" else "整局录制中，结束整局不会停止回录",
            )
            updateNotification(if (fullGameOnlySession) "纯整局录制中(省电防卡)" else "整局录制中 · 可随时保存回放")
            trace("full_game_start", "id=${sessionWriter.id} fullGameOnly=$fullGameOnlySession", session)
            saveHaptic(HAPTIC_FULL_GAME_START)
            overlay?.setFullGameState(active = true, triggerStart = true)
        } catch (t: Throwable) {
            FileLogger.log(TAG, "full-game start failed", t)
            sessionWriter.requestStop()
            RecordingFiles.release(sessionWriter.id)
            fullGameStatus.value = FullGameStatus(message = "整局启动失败: ${describe(t)}")
        }
    }

    private fun stopFullGame(reason: String, allowConfirmDialog: Boolean = true) {
        val sessionWriter = fullGame ?: return
        fullGame = null
        pipeline?.fullGame = null
        awaitingDecision = sessionWriter
        val durationSec = sessionWriter.elapsedSeconds
        val isStandalone = fullGameOnlySession
        val shouldConfirm = allowConfirmDialog && SettingsHolder.current.confirmSaveFullGame && !destroyed

        sessionWriter.requestStop(pendingConfirm = shouldConfirm)
        saveHaptic(HAPTIC_FULL_GAME_STOP)
        overlay?.setFullGameState(active = false, triggerStop = true)

        if (isStandalone && allowConfirmDialog) {
            // 纯整局模式下结束整局：立即释放屏幕采集与隐藏悬浮球，降低发热并结束录屏状态
            stopCaptureOnly("full_game_only_stopped")
        }

        fullGameStatus.value = fullGameStatus.value.copy(
            active = false,
            stopping = true,
            fullGameOnly = isStandalone,
            message = if (shouldConfirm) "整局已结束，等待确认..." else "正在保存整局...",
        )
        if (!isStandalone && pipeline != null) {
            updateNotification(if (shouldConfirm) "整局已结束，等待确认" else "正在保存整局，回录继续")
        } else if (isStandalone && foregroundStarted && !destroyed) {
            updateNotification(
                text = if (shouldConfirm) "整局已结束，等待确认保存" else "正在合并保存整局...",
                ongoing = false,
                standaloneTitle = true,
            )
        }

        fullGameJob = saveWorkers.launch {
            try {
                withContext(Dispatchers.IO) { sessionWriter.awaitClosed() }
                val repo = com.highlightrecorder.data.FullGameRepository(applicationContext)
                val record = repo.recoverable(includePendingConfirmation = true).firstOrNull { it.id == sessionWriter.id }
                if (record == null || record.segments.isEmpty()) {
                    repo.discard(sessionWriter.id)
                    RecordingFiles.release(sessionWriter.id)
                    withContext(Dispatchers.Main) {
                        if (awaitingDecision === sessionWriter) awaitingDecision = null
                        if (taskRemoved) return@withContext
                        fullGameStatus.value = FullGameStatus(message = "录制时间过短，已自动舍弃")
                        if (!isStandalone && pipeline != null) {
                            updateNotification("整局已结束，回录继续")
                        } else if (isStandalone && !destroyed) {
                            removeForeground()
                            stopSelf()
                        }
                    }
                    return@launch
                }

                if (shouldConfirm && !destroyed) {
                    withContext(Dispatchers.Main) {
                        if (taskRemoved) return@withContext
                        val mgr = overlay ?: OverlayManager(this@RecordingService).also { overlay = it }
                        if (mgr.canDraw()) {
                            mgr.showFullGameConfirmDialog(
                                durationSec = durationSec,
                                onSave = { openApp ->
                                    finalizeFullGameSave(sessionWriter.id, isStandalone, openApp)
                                },
                                onDiscard = {
                                    finalizeFullGameDiscard(sessionWriter.id, isStandalone)
                                },
                            )
                            return@withContext
                        }
                        // 无悬浮窗权限时兜底自动保存
                        finalizeFullGameSave(sessionWriter.id, isStandalone, openApp = false)
                    }
                    return@launch
                }

                withContext(Dispatchers.Main) { finalizeFullGameSave(sessionWriter.id, isStandalone, openApp = false) }
            } catch (t: Throwable) {
                RecordingFiles.release(sessionWriter.id)
                FileLogger.log(TAG, "full-game stop processing failed", t)
                withContext(Dispatchers.Main) {
                    if (taskRemoved) return@withContext
                    fullGameStatus.value = FullGameStatus(message = "整局保存异常，已完成分段保留")
                    if (!isStandalone && pipeline != null) {
                        updateNotification("整局已结束，回录继续")
                    } else if (isStandalone && !destroyed) {
                        removeForeground()
                        stopSelf()
                    }
                }
            }
        }
    }

    private fun finalizeFullGameSave(
        sessionId: String,
        isStandalone: Boolean,
        openApp: Boolean,
    ) {
        if (taskRemoved || awaitingDecision?.id != sessionId) return
        awaitingDecision = null
        fullGameStatus.value = fullGameStatus.value.copy(
            active = false,
            stopping = true,
            fullGameOnly = isStandalone && pipeline != null,
            message = "正在合并保存整局...",
        )
        if (openApp) {
            (overlay ?: OverlayManager(this)).openApp(route = "library")
            mainHandler.postDelayed({
                if (!MainActivity.isResumed) {
                    Toast.makeText(
                        this,
                        "正在保存整局！若未自动跳回，请点击通知打开视频库或开启「后台弹出界面」",
                        Toast.LENGTH_LONG,
                    ).show()
                    postStoppedNotification(
                        text = "整局保存中，点击打开视频库",
                        standaloneTitle = isStandalone,
                        openLibraryOnTap = true,
                    )
                }
            }, 600L)
        }
        fullGameCommitJob = saveWorkers.launch {
            try {
                val repo = com.highlightrecorder.data.FullGameRepository(applicationContext)
                val record = repo.recoverable(includePendingConfirmation = true).firstOrNull { it.id == sessionId }
                val result = if (record == null) null else repo.publish(record)
                withContext(Dispatchers.Main) {
                    if (taskRemoved) return@withContext
                    fullGameStatus.value = FullGameStatus(
                        active = false,
                        stopping = false,
                        fullGameOnly = false,
                        message = if (result != null) "整局已保存到素材箱" else "整局已结束，已完成分段保留",
                    )
                    fullGamePublishedEvents.tryEmit(result != null)
                    trace("full_game_publish", "id=$sessionId published=${result != null}")
                    val needTapFallback = openApp && !MainActivity.isResumed
                    if (!isStandalone && pipeline != null) {
                        updateNotification("整局已结束，回录继续")
                        if (needTapFallback && result != null) {
                            postStoppedNotification(
                                text = "整局已保存到素材箱，点击打开视频库",
                                standaloneTitle = false,
                                openLibraryOnTap = true,
                            )
                        }
                    } else if (isStandalone && !destroyed && pipeline == null) {
                        removeForeground()
                        postStoppedNotification(
                            text = when {
                                result != null && needTapFallback -> "整局已保存到素材箱，点击打开视频库"
                                result != null -> "整局录像已保存到素材箱"
                                else -> "整局录制已结束"
                            },
                            standaloneTitle = true,
                            openLibraryOnTap = result != null && needTapFallback,
                        )
                        stopSelf()
                    }
                }
            } catch (t: Throwable) {
                FileLogger.log(TAG, "full-game save failed", t)
                withContext(Dispatchers.Main) {
                    if (taskRemoved) return@withContext
                    fullGameStatus.value = FullGameStatus(message = "整局保存异常，已完成分段保留")
                    fullGamePublishedEvents.tryEmit(false)
                    if (isStandalone && !destroyed && pipeline == null) {
                        removeForeground()
                        stopSelf()
                    }
                }
            } finally {
                RecordingFiles.release(sessionId)
            }
        }
    }

    private fun finalizeFullGameDiscard(
        sessionId: String,
        isStandalone: Boolean,
    ) {
        if (taskRemoved || awaitingDecision?.id != sessionId) return
        awaitingDecision = null
        mainHandler.post {
            fullGameStatus.value = FullGameStatus(
                active = false,
                stopping = false,
                fullGameOnly = false,
                message = "已舍弃本次整局录制",
            )
        }
        fullGameCommitJob = saveWorkers.launch {
            try {
                com.highlightrecorder.data.FullGameRepository(applicationContext).discard(sessionId)
                trace("full_game_discard", "id=$sessionId")
                withContext(Dispatchers.Main) {
                    if (taskRemoved) return@withContext
                    if (!isStandalone && pipeline != null) {
                        updateNotification("已舍弃整局，回录继续")
                    } else if (isStandalone && !destroyed && pipeline == null) {
                        removeForeground()
                        stopSelf()
                    }
                }
            } catch (t: Throwable) {
                FileLogger.log(TAG, "full-game discard failed", t)
                withContext(Dispatchers.Main) {
                    if (taskRemoved) return@withContext
                    if (isStandalone && !destroyed && pipeline == null) {
                        removeForeground()
                        stopSelf()
                    }
                }
            } finally {
                RecordingFiles.release(sessionId)
            }
        }
    }

    /** A fast admission on Main; snapshotting and native writing run off Main. */
    private fun saveClip(compareMuxOrder: Boolean = false) {
        val session = activeSession
        val p = pipeline
        if (session == null || p == null || !isRecordingSession(session, p)) {
            guard("save_not_recording")
            if (pipeline == null && !foregroundStarted) stopSelf()
            return
        }
        if (fullGameOnlySession) {
            guard("save_disabled_full_game_only", session)
            return
        }
        // 目标不可见/熄屏期间黑帧不入缓冲:若本代尚无任何可见画面,直接提示,不走一次注定失败的保存。
        if (p.videoBuffer.latestPtsUs == null) {
            guard("save_no_visible_frame", session)
            saveStatus.value = SaveStatus(message = "暂无可保存的画面，请返回目标应用后再试", success = false)
            saveHaptic(HAPTIC_FAILURE)
            return
        }
        val ticket = when (val admission = saves.accept(session, SystemClock.elapsedRealtime())) {
            is SaveCoordinator.Admission.Accepted -> admission.ticket
            is SaveCoordinator.Admission.Rejected -> {
                guard("save_${admission.reason.name.lowercase()}", session)
                // A tap that is dropped silently reads as "the button stopped working".
                saveHaptic(HAPTIC_FAILURE)
                return
            }
        }
        saveStatus.value = SaveStatus(
            saving = true, phase = "snapshot", message = "正在保存回放", sequence = ticket.sequence,
        )
        saveHaptic(HAPTIC_ACCEPT)
        val settings = SettingsHolder.current
        trace("save_accept", "windowUs=${settings.rewindSeconds * 1_000_000L}", session, ticket.sequence, "snapshot")
        applySaveOverlay(session, p, saveStatus.value)
        updateNotification("正在保存回放，录制继续")
        launchSave(ticket, p, settings.rewindSeconds * 1_000_000L, compareMuxOrder, settings.saveDestination)
    }

    private fun launchSave(
        ticket: SaveCoordinator.Ticket,
        p: CapturePipeline,
        windowUs: Long,
        compareMuxOrder: Boolean = false,
        destination: com.highlightrecorder.data.SaveDestination = com.highlightrecorder.data.SaveDestination.ALBUM,
    ) {
        val writerContext = applicationContext
        val materialStore = if (destination == com.highlightrecorder.data.SaveDestination.MATERIAL_BOX) com.highlightrecorder.data.MaterialStore.get(writerContext) else null
        saveWorkers.launch {
            // This monitor is independent of the blocking worker. It only requests cancellation;
            // ownership remains held even if snapshot/muxer/release never returns.
            val monitor = saveWorkers.launch { monitorSave(ticket, p) }
            var result: ClipWriter.Result? = null
            var failure: Throwable? = null
            try {
                checkSaveCancellation(ticket)
                val snapshotStartMs = SystemClock.elapsedRealtime()
                val snapshot = p.captureSnapshot(windowUs)
                trace(
                    "save_snapshot",
                    "elapsedMs=${SystemClock.elapsedRealtime() - snapshotStartMs} generation=${snapshot.generation} " +
                        "cutoffPtsUs=${snapshot.cutoffPtsUs} video=${snapshot.video.size} audio=${snapshot.audio.size}",
                    ticket.session, ticket.sequence, "snapshot",
                )
                checkSaveCancellation(ticket)
                saveStage(ticket, p, "snapshot_ready")
                result = ClipWriter.write(
                    writerContext, snapshot.video, snapshot.audio, snapshot.videoFormat,
                    if (snapshot.audio.isEmpty()) null else snapshot.audioFormat,
                    shouldCancel = { saves.shouldCancel(ticket) },
                    onStage = { stage -> saveStage(ticket, p, stage) },
                    destination = destination,
                    materialStore = materialStore,
                )
                if (com.highlightrecorder.BuildConfig.DEBUG && compareMuxOrder) {
                    FileLogger.log(TAG, "sync_mux_A uri=${result.uri} generation=${snapshot.generation}")
                    val comparison = ClipWriter.write(
                        writerContext, snapshot.video, snapshot.audio, snapshot.videoFormat,
                        if (snapshot.audio.isEmpty()) null else snapshot.audioFormat,
                        shouldCancel = { saves.shouldCancel(ticket) },
                        onStage = { stage -> saveStage(ticket, p, stage) },
                        interleaveTracks = true,
                    )
                    FileLogger.log(TAG, "sync_mux_B uri=${comparison.uri} generation=${snapshot.generation}")
                }
            } catch (t: Throwable) {
                failure = t
                if (saves.shouldCancel(ticket) || t is CancellationException) {
                    trace("save_cancelled", "type=${t.javaClass.simpleName}", ticket.session, ticket.sequence)
                } else {
                    FileLogger.log(TAG, "save failed session=${ticket.session} save=${ticket.sequence}", t)
                }
            } finally {
                monitor.cancel()
            }
            // No lifecycle scope cancellation or withTimeout is allowed to release the writer.
            // ClipWriter returns/throws only AFTER its actual native release and cleanup finish.
            withContext(NonCancellable + Dispatchers.Main) {
                finishSave(ticket, p, result, failure)
            }
        }
    }

    private fun checkSaveCancellation(ticket: SaveCoordinator.Ticket) {
        if (saves.shouldCancel(ticket)) throw CancellationException("save cancellation requested")
    }

    private fun saveStage(ticket: SaveCoordinator.Ticket, p: CapturePipeline, stage: String) {
        val progress = saves.progress(ticket, stage, SystemClock.elapsedRealtime()) ?: return
        // Repeated stage calls are progress heartbeats, not per-packet logs or UI work.
        if (!progress.phaseChanged) return
        trace("save_phase", "progress", ticket.session, ticket.sequence, stage)
        saveWorkers.launch(Dispatchers.Main) { publishSaving(ticket, p) }
    }

    private suspend fun monitorSave(ticket: SaveCoordinator.Ticket, p: CapturePipeline) {
        while (true) {
            delay(250)
            val current = saves.snapshot(ticket) ?: return
            if (current.blocked) return
            val expired = saves.expire(ticket, SystemClock.elapsedRealtime()) ?: continue
            trace("save_timeout", "reason=${expired.cancelReason} writer_still_owned=true", ticket.session, ticket.sequence, expired.phase)
            withContext(Dispatchers.Main) { publishSaving(ticket, p) }
            return
        }
    }

    private fun savingMessage(task: SaveCoordinator.Snapshot): String = when {
        task.timeout != null -> "保存超时，正在取消；写入退出前不能再次保存"
        task.blocked -> "保存正在取消，等待写入安全退出"
        else -> "正在保存回放"
    }

    /** Publish only the still-owned ticket; queued old stages cannot overwrite a newer task. */
    private fun publishSaving(ticket: SaveCoordinator.Ticket, p: CapturePipeline?) {
        val task = saves.snapshot(ticket) ?: return
        if (saveStatus.value.sequence != ticket.sequence) {
            guard("stale_save_progress", ticket.session)
            return
        }
        saveStatus.value = SaveStatus(
            saving = true, phase = task.phase, message = savingMessage(task), sequence = ticket.sequence,
            blocked = task.blocked,
        )
        if (p != null && isRecordingSession(ticket.session, p)) {
            applySaveOverlay(ticket.session, p, saveStatus.value)
            if (task.blocked) updateNotification(savingMessage(task))
        }
    }

    private fun finishSave(
        ticket: SaveCoordinator.Ticket,
        p: CapturePipeline,
        result: ClipWriter.Result?,
        failure: Throwable?,
    ) {
        val finished = saves.finish(ticket, SystemClock.elapsedRealtime()) ?: run {
            guard("stale_save_finish", ticket.session)
            return
        }
        trace("save_finish", "success=${result != null} cancel=${finished.cancelReason}", ticket.session, ticket.sequence, finished.phase)
        if (!isRecordingSession(ticket.session, p)) {
            // Release ownership, but never replay old results or haptics in a new session.
            saveStatus.value = SaveStatus(sequence = ticket.sequence)
            guard("save_finish_session_inactive", ticket.session)
            return
        }
        val message = when {
            result != null -> "已保存 %.1f 秒高光".format(result.durationMs / 1000f)
            finished.timeout != null -> "保存超时，已取消并清理未完成文件"
            finished.blocked || failure is CancellationException -> "保存已取消"
            else -> "保存失败: ${failure?.let(::describe) ?: "未知错误"}"
        }
        saveStatus.value = SaveStatus(
            phase = when {
                result != null -> "complete"
                finished.blocked || failure is CancellationException -> "cancelled"
                else -> "failed"
            },
            message = message, sequence = ticket.sequence, success = result != null,
        )
        when {
            result != null -> saveHaptic(HAPTIC_SUCCESS)
            finished.blocked || failure is CancellationException -> saveHaptic(HAPTIC_CANCEL)
            else -> saveHaptic(HAPTIC_FAILURE)
        }
        // One result path, gated with the haptics above; old sessions only release ownership.
        result?.let {
            savedEvents.tryEmit(SavedEvent(it.uri.toString(), it.durationMs))
        }
        applySaveOverlay(ticket.session, p, saveStatus.value)
        updateNotification(message)
    }

    private fun saveHaptic(pattern: LongArray) {
        if (!SettingsHolder.current.saveHaptics) return
        runCatching {
            val vibrator = getSystemService(Vibrator::class.java) ?: return
            if (!vibrator.hasVibrator()) return
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        }.onFailure { Log.w(TAG, "save haptic unavailable", it) }
    }

    private fun startTicker(session: Long, p: CapturePipeline) {
        ticker?.cancel()
        val watchdog = VideoWatchdogPolicy()
        ticker = scope.launch {
            while (isActive && isRecordingSession(session, p)) {
                bufferedSeconds.value = if (fullGameOnlySession) {
                    0
                } else {
                    (p.videoBuffer.bufferedDurationUs / 1_000_000L)
                        .toInt()
                        .coerceAtMost(SettingsHolder.current.rewindSeconds)
                }
                if (pendingAutoStartFullGame && p.videoFormat != null && System.nanoTime() - audioStartTimeNs > 2_500_000_000L) {
                    audioSettled = true
                    maybeAutoStartFullGame(session, p)
                }
                // This is the new session's own reconciliation, never an old save callback.
                // Clear busy after a previous session's writer exits, without replaying success.
                val saving = saveStatus.value.saving || saveStatus.value.blocked
                if (overlaySaving != saving) syncOverlayBusy(session, p, saving)
                checkVideoStall(session, p, watchdog)
                checkPersistentBlack(session, p)
                maybeRestoreBitrate(p)
                // 实测输出帧率诊断:记录"配置 vs 实际"失配供用户反馈定位;静态画面/门控关闭天然偏低,不据此调节或重启。
                p.sampleVideoFps()
                val fpsNow = SystemClock.elapsedRealtime()
                if (fpsNow - lastFpsLogMs >= 10_000L) {
                    lastFpsLogMs = fpsNow
                    trace("fps", "measured=${p.measuredVideoFps} configured=${SettingsHolder.current.frameRate} gate=${p.captureGateOpen} gen=${p.generation}", session)
                }
                fullGame?.let { sessionWriter ->
                    fullGameStatus.value = fullGameStatus.value.copy(seconds = sessionWriter.elapsedSeconds, bytes = sessionWriter.bytesWritten)
                }
                delay(500)
            }
        }
    }

    private fun checkVideoStall(session: Long, p: CapturePipeline, watchdog: VideoWatchdogPolicy) {
        // 门控关闭(目标不可见/熄屏)期间黑帧/停帧是预期,不做故障恢复,避免误重启清空缓冲。
        if (!isRecordingSession(session, p) || singleAppCapture?.watchdogEnabled == false || !p.captureGateOpen) return
        val now = SystemClock.elapsedRealtime()
        // A static screen produces no frames by design. Only a generation that never
        // delivered its first packet after a restart is evidence of a broken pipe.
        val evidence = p.watchdogEvidence()
        when (watchdog.action(now, evidence.needsRecovery, evidence.packetSeen)) {
            VideoWatchdogPolicy.Action.WAIT -> Unit
            VideoWatchdogPolicy.Action.RECOVER -> {
                watchdog.attempted(now)
                val accepted = runCatching { p.recoverEncoder() }.getOrElse {
                    FileLogger.log(TAG, "watchdog recovery failed session=$session", it)
                    false
                }
                trace("watchdog", "attempt=${watchdog.attempts}/3 accepted=$accepted", session)
                updateNotification("检测到画面中断，正在自动恢复…(${watchdog.attempts}/3)")
            }
            VideoWatchdogPolicy.Action.EXHAUSTED -> fail(
                "画面编码持续中断，自动恢复失败，请重新开始录制", "watchdog_exhausted",
            )
        }
    }

    /**
     * 内容级判据(与停帧看门狗并行):目标可见、有包却持续近黑且有音频,多为 FLAG_SECURE/受保护内容,
     * 系统置黑无法绕过,只提示一次、不丢帧、不自停,避免误伤正常暗色场景。
     */
    private fun checkPersistentBlack(session: Long, p: CapturePipeline) {
        if (!isRecordingSession(session, p)) return
        if (!p.persistentBlack) {
            blackNoticeShown = false
            return
        }
        if (blackNoticeShown || p.audioFormat == null) return
        blackNoticeShown = true
        trace("persistent_black", "near-black with audio, likely secure/protected content", session)
        updateNotification("画面持续全黑：目标内容可能受保护(如银行/加密页)或不可见，声音仍在录制")
    }

    private fun stopCaptureOnly(reason: String) {
        val session = activeSession
        val p = pipeline
        val proj = projection
        val callback = projectionCallback
        activeSession = null
        session?.let(sessions::invalidate)
        pipeline = null
        projection = null
        projectionCallback = null
        pendingAutoStartFullGame = false
        fullGameOnlySession = false
        overlaySaving = null
        singleAppCapture = null
        captureStatus.value = CaptureStatus()
        ticker?.cancel()
        ticker = null
        state.value = State.Idle
        bufferedSeconds.value = 0
        if (session != null) {
            saves.cancelSession(session, reason)?.let { task ->
                trace("save_cancel_request", "reason=$reason writer_still_owned=true", session, task.ticket.sequence, task.phase)
                publishSaving(task.ticket, null)
            }
        }
        runCatching { overlay?.hide() }.onFailure { Log.w(TAG, "hide overlay", it) }
        if (receiverRegistered) runCatching { unregisterReceiver(batteryReceiver) }
        receiverRegistered = false
        if (screenReceiverRegistered) runCatching { unregisterReceiver(screenReceiver) }
        screenReceiverRegistered = false
        screenOff = false
        blackNoticeShown = false
        degraded = false
        lastMemoryDegradeMs = 0L
        p?.listener = null
        if (proj != null && callback != null) runCatching { proj.unregisterCallback(callback) }
        runCatching { p?.stop() }.onFailure { Log.w(TAG, "pipeline stop", it) }
        runCatching { proj?.stop() }.onFailure { Log.w(TAG, "projection stop", it) }
        trace("stop_capture_only", "reason=$reason", session)
    }

    /** Invalidate all identities BEFORE stop() can synchronously invoke any callback. */
    private fun cleanup(reason: String) {
        val currentFullGame = fullGame
        if (currentFullGame != null) stopFullGame(reason, allowConfirmDialog = false)
        stopCaptureOnly(reason)
        if (reason == "service_destroyed") {
            runCatching { overlay?.destroyAll() }.onFailure { Log.w(TAG, "destroy overlay", it) }
            overlay = null
        }
        fullGameStatus.value = FullGameStatus()
    }

    // ---- Overlay: only Main and only the current recording session may touch it. ----

    private fun showOverlay(session: Long, p: CapturePipeline) {
        if (!isRecordingSession(session, p)) return
        runCatching {
            if (overlay == null) overlay = OverlayManager(this)
            overlay?.show()
            overlay?.setRecordingState(true)
            overlay?.setFullGameState(fullGameStatus.value.active)
            // A global writer from a stopped session can still block saving in this session.
            // Its old result must not flash a success animation in the new session.
            val saving = saveStatus.value.saving || saveStatus.value.blocked
            overlay?.setSavingState(saving)
            overlaySaving = saving
        }.onFailure { FileLogger.log(TAG, "overlay show failed session=$session", it) }
    }

    private fun applySaveOverlay(session: Long, p: CapturePipeline, status: SaveStatus) {
        if (!isRecordingSession(session, p)) return
        runCatching {
            val saving = status.saving || status.blocked
            overlay?.setSavingState(saving, status.success)
            overlaySaving = saving
        }.onFailure { FileLogger.log(TAG, "overlay save state failed session=$session", it) }
    }

    private fun syncOverlayBusy(session: Long, p: CapturePipeline, saving: Boolean) {
        if (!isRecordingSession(session, p)) return
        runCatching {
            overlay?.setSavingState(saving)
            overlaySaving = saving
        }.onFailure { FileLogger.log(TAG, "overlay busy state failed session=$session", it) }
    }

    private fun rebuildOverlay(session: Long, p: CapturePipeline) {
        if (!isRecordingSession(session, p)) return
        runCatching { overlay?.hide() }.onFailure { Log.w(TAG, "hide overlay", it) }
        overlay = null
        overlaySaving = null
        showOverlay(session, p)
    }

    private fun refreshOverlay() {
        val session = activeSession
        val p = pipeline
        if (session == null || p == null || !isRecordingSession(session, p)) {
            if (pipeline == null) stopSelf()
            return
        }
        val settings = SettingsHolder.current
        if (settings.overlayDisabled) {
            runCatching { overlay?.hide() }.onFailure { Log.w(TAG, "hide overlay", it) }
            overlay = null
            overlaySaving = null
        } else if (overlay == null) {
            showOverlay(session, p)
        } else {
            // 原地热更新外观属性，绝对不移动现有 (x, y) 坐标，杜绝坐标跳动！
            overlay?.updateAppearance()
        }
    }

    // ---- Foreground service and silent notifications. ----

    private fun startForegroundWithType(withMic: Boolean) {
        createChannel()
        val initialText = captureStateMessage()
        val notification = buildNotification(initialText, recording = true)
        if (Build.VERSION.SDK_INT >= 29) {
            val type = if (withMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIF_ID, notification, type)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        foregroundStarted = true
    }

    private fun removeForeground() {
        if (!foregroundStarted) return
        foregroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            .onFailure { Log.w(TAG, "stop foreground", it) }
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, "高光回录", NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(
        text: String,
        recording: Boolean,
        standaloneTitle: Boolean = fullGameOnlySession,
        openLibraryOnTap: Boolean = false,
    ): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            if (openLibraryOnTap) putExtra(MainActivity.EXTRA_ROUTE, "library")
        }
        val openPi = PendingIntent.getActivity(
            this,
            if (openLibraryOnTap) 5 else 3,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(if (standaloneTitle) "独立整局录制" else "高光回录")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(openPi)
            .setOnlyAlertOnce(true)
            .setSound(null)
            .setVibrate(null)
            .setDefaults(0)
            .setOngoing(recording)
            .setAutoCancel(!recording && openLibraryOnTap)
        if (recording) {
            if (standaloneTitle) {
                val stopFullGamePi = PendingIntent.getService(
                    this, 4, Intent(this, RecordingService::class.java).setAction(ACTION_FULL_GAME_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                builder.addAction(Notification.Action.Builder(null, "结束整局", stopFullGamePi).build())
            } else {
                val savePi = PendingIntent.getService(
                    this, 1, Intent(this, RecordingService::class.java).setAction(ACTION_SAVE),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val stopPi = PendingIntent.getService(
                    this, 2, Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val fullGamePi = PendingIntent.getService(
                    this, 4, Intent(this, RecordingService::class.java).setAction(
                        if (fullGameStatus.value.active) ACTION_FULL_GAME_STOP else ACTION_FULL_GAME_START,
                    ),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                builder.addAction(Notification.Action.Builder(null, "保存回放", savePi).build())
                    .addAction(Notification.Action.Builder(null, if (fullGameStatus.value.active) "结束整局" else "开始整局", fullGamePi).build())
                    .addAction(Notification.Action.Builder(null, "停止", stopPi).build())
            }
        }
        return builder.build()
    }

    private fun updateNotification(
        text: String,
        ongoing: Boolean = pipeline != null,
        standaloneTitle: Boolean = fullGameOnlySession,
    ) {
        if (!foregroundStarted || destroyed) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(
                NOTIF_ID,
                buildNotification(text, recording = ongoing, standaloneTitle = standaloneTitle),
            )
        }.onFailure { Log.w(TAG, "update notification", it) }
    }

    private fun postStoppedNotification(
        text: String,
        standaloneTitle: Boolean = false,
        openLibraryOnTap: Boolean = false,
    ) {
        runCatching {
            createChannel()
            getSystemService(NotificationManager::class.java).notify(
                if (openLibraryOnTap) NOTIF_ID + 1 else NOTIF_ID,
                buildNotification(
                    text = text,
                    recording = false,
                    standaloneTitle = standaloneTitle,
                    openLibraryOnTap = openLibraryOnTap,
                ),
            )
        }.onFailure { Log.w(TAG, "post stopped notification", it) }
    }

    private fun trace(
        action: String,
        detail: String,
        session: Long? = activeSession,
        save: Long? = null,
        phase: String? = null,
    ) {
        FileLogger.log(TAG, "session=$session action=$action save=$save phase=$phase $detail")
    }

    /** Aggregate repeated ignored taps/callbacks; never log individual media packets. */
    private fun guard(reason: String, session: Long? = activeSession) {
        val now = SystemClock.elapsedRealtime()
        if (reason == lastGuardReason && now - lastGuardMs < 2_000) {
            suppressedGuards++
            return
        }
        trace("guard", "reason=$reason suppressed=$suppressedGuards", session)
        suppressedGuards = 0
        lastGuardReason = reason
        lastGuardMs = now
    }

    override fun onDestroy() {
        val ownedSession = activeSession?.let(sessions::isCurrent) == true
        destroyed = true
        if (overlay?.isConfirmDialogShowing == true) {
            awaitingDecision?.let { RecordingFiles.release(it.id) }
            awaitingDecision = null
        }
        cleanup("service_destroyed")
        if (ownedSession) {
            state.value = State.Idle
            bufferedSeconds.value = 0
        }
        removeForeground()
        scope.cancel()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        taskRemoved = true
        val abandoned = listOfNotNull(fullGame, awaitingDecision).distinct()
        fullGame = null
        awaitingDecision = null
        pipeline?.fullGame = null
        abandoned.forEach { it.requestStop(discardQueued = true) }
        stopCaptureOnly("task_removed")
        runCatching { overlay?.destroyAll() }.onFailure { Log.w(TAG, "destroy overlay", it) }
        overlay = null
        fullGameStatus.value = FullGameStatus()
        removeForeground()
        saveWorkers.launch {
            abandoned.forEach { it.awaitClosed() }
            fullGameJob?.join()
            abandoned.forEach { RecordingFiles.release(it.id) }
            fullGameCommitJob?.join()
            TransientCacheCleaner.run(applicationContext, "task_removed")
        }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }
}
