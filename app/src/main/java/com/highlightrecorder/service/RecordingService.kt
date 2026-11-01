package com.highlightrecorder.service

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
import android.os.IBinder
import android.util.Log
import com.highlightrecorder.buffer.ClipWriter
import com.highlightrecorder.capture.CapturePipeline
import com.highlightrecorder.data.FileLogger
import com.highlightrecorder.data.SettingsHolder
import com.highlightrecorder.data.needsMic
import com.highlightrecorder.overlay.OverlayManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 前台录制服务:持有 MediaProjection 与采集管线。
 *
 * 启动方式:Activity 先走 MediaProjection 同意流程,把 resultCode/data
 * 以 [ACTION_START] 传入;Android 14+ 要求先 startForeground 再取投影。
 */
class RecordingService : Service() {

    companion object {
        private const val TAG = "RecordingService"
        const val ACTION_START = "com.highlightrecorder.action.START"
        const val ACTION_STOP = "com.highlightrecorder.action.STOP"
        const val ACTION_SAVE = "com.highlightrecorder.action.SAVE"
        const val ACTION_REFRESH_OVERLAY = "com.highlightrecorder.action.REFRESH_OVERLAY"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val CHANNEL_ID = "recording"
        private const val NOTIF_ID = 1001

        val state = MutableStateFlow<State>(State.Idle)
        val bufferedSeconds = MutableStateFlow(0)
        val savedEvents = MutableSharedFlow<SavedEvent>(extraBufferCapacity = 4)

        fun startIntent(context: Context, resultCode: Int, data: Intent): Intent =
            Intent(context, RecordingService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    sealed class State {
        data object Idle : State()
        data object Recording : State()
        data object Saving : State()
        data class Error(val message: String) : State()
    }

    /** 最近一次保存结果(UI/悬浮窗用于弹提示)。 */
    data class SavedEvent(val uri: String, val durationMs: Long)

    private var pipeline: CapturePipeline? = null
    private var projection: MediaProjection? = null
    private var ticker: Job? = null
    private var overlay: OverlayManager? = null

    /** 降级状态:低电量/低内存时码率减半,恢复时还原。 */
    private var degraded = false

    private val batteryReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (pipeline == null) return
            when (intent.action) {
                Intent.ACTION_BATTERY_LOW -> degrade("电量低,已降低录制码率")
                Intent.ACTION_BATTERY_OKAY -> restore()
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (pipeline == null) return
        when {
            level >= TRIM_MEMORY_RUNNING_CRITICAL -> {
                updateNotification("内存不足,已暂停录制")
                stopRecording()
            }
            level >= TRIM_MEMORY_RUNNING_LOW -> degrade("内存不足,已降低录制码率")
        }
    }

    private fun degrade(reason: String) {
        if (degraded) return
        degraded = true
        val halved = SettingsHolder.current.videoBitrateBps / 2
        pipeline?.adjustBitrate(halved)
        pipeline?.requestKeyFrame()
        updateNotification(reason)
        Log.i(TAG, "degraded: $reason")
    }

    private fun restore() {
        if (!degraded) return
        degraded = false
        pipeline?.adjustBitrate(SettingsHolder.current.videoBitrateBps)
        pipeline?.requestKeyFrame()
        updateNotification("高光回录运行中")
        Log.i(TAG, "restored from degraded")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (data == null) {
                    fail("缺少 MediaProjection 授权数据")
                } else {
                    startRecording(resultCode, data)
                }
            }
            ACTION_STOP -> stopRecording()
            ACTION_SAVE -> saveClip()
            ACTION_REFRESH_OVERLAY -> refreshOverlay()
            else -> {
                Log.w(TAG, "unknown action: ${intent?.action}")
                // START_STICKY 重启后没有 MediaProjection 授权数据(Android 14+ 每次会话
                // 需用户手动同意,系统不给补发),此时投影授权已随进程死亡失效。
                // 与其空转让用户以为还在录,不如明确提示:录制已停止,需手动重开。
                if (pipeline == null && intent == null) {
                    updateNotification("录制已因系统清理而停止,请重新开始录制")
                }
            }
        }
        return START_STICKY
    }

    private fun startRecording(resultCode: Int, data: Intent) {
        if (pipeline != null) {
            Log.w(TAG, "already recording")
            return
        }
        val settings = SettingsHolder.current
        // 分阶段打标:部分机型框架层异常 message 为 null,
        // 带阶段 + 异常类型才能从用户反馈定位问题
        var stage = "前台服务启动"
        try {
            startForegroundWithType(settings.audioSource.needsMic())

            stage = "获取屏幕录制授权"
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val proj = mpm.getMediaProjection(resultCode, data)
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.w(TAG, "projection stopped by system")
                    stopRecording()
                }
            }, null)
            projection = proj

            stage = "编码器初始化"
            val p = CapturePipeline(this, settings, proj)
            p.listener = object : CapturePipeline.Listener {
                override fun onError(t: Throwable) {
                    Log.e(TAG, "pipeline error", t)
                    fail("编码出错: ${describe(t)}")
                }

                override fun onVideoFormat(format: MediaFormat) = Unit

                override fun onRotationChanged() {
                    // 重建悬浮窗并钳制回屏幕内,防止旋转后坐标出屏"消失"
                    FileLogger.log(TAG, "onRotationChanged: rebuild overlay")
                    try {
                        overlay?.hide()
                        overlay = OverlayManager(this@RecordingService)
                        showOverlay()
                    } catch (t: Throwable) {
                        FileLogger.log(TAG, "overlay rebuild failed", t)
                    }
                    updateNotification("屏幕方向变化,缓冲已重新开始")
                }

                override fun onAudioUnavailable(reason: String) {
                    // 音频失败不再静默:通知栏常驻提示,避免用户录完才发现无声
                    FileLogger.log(TAG, "audio unavailable: $reason")
                    updateNotification("音频不可用,已静音录制($reason)")
                }
            }
            p.start()
            pipeline = p
            state.value = State.Recording
            startTicker()
            showOverlay()
            degraded = false
            runCatching {
                registerReceiver(batteryReceiver, android.content.IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_LOW)
                    addAction(Intent.ACTION_BATTERY_OKAY)
                })
            }
            scope.launch {
                savedEvents.collect { ev ->
                    android.widget.Toast.makeText(
                        this@RecordingService,
                        "已保存 %.1f 秒高光".format(ev.durationMs / 1000f),
                        android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            FileLogger.log(TAG, "recording started, rewind=${settings.rewindSeconds}s")
        } catch (t: Throwable) {
            FileLogger.log(TAG, "start failed at stage=$stage", t)
            cleanup()
            fail("启动失败[$stage]: ${describe(t)}")
        }
    }

    /** 异常描述:类型 + message + 原因链,避免框架层 message 为 null 时无从下手。 */
    private fun describe(t: Throwable): String {
        val chain = generateSequence(t) { it.cause }
            .joinToString(" ← ") { "${it.javaClass.simpleName}(${it.message ?: "无详情"})" }
        return chain
    }

    private fun stopRecording() {
        FileLogger.log(TAG, "recording stopped")
        cleanup()
        state.value = State.Idle
        bufferedSeconds.value = 0
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** 保存最近 N 秒。快照只拷引用,编码与录制全程不中断。 */
    private fun saveClip() {
        val p = pipeline ?: run {
            Log.w(TAG, "save ignored: not recording")
            return
        }
        val settings = SettingsHolder.current
        val videoFormat = p.videoFormat ?: run {
            Log.w(TAG, "save ignored: no video format yet")
            return
        }
        if (state.value == State.Saving) return
        state.value = State.Saving

        // 录制画面采集时移出悬浮球:不能用 FLAG_SECURE(会留黑色遮挡)。
        // 先把缓冲内已有内容取出,再隐藏悬浮球,让最近 N 秒里不出现悬浮球。
        overlay?.hide()
        val (video, audio) = p.snapshot(settings.rewindSeconds * 1_000_000L)
        val audioFormat = p.audioFormat

        scope.launch(Dispatchers.IO) {
            try {
                if (video.isEmpty()) {
                    // 缓冲为空也要给用户明确反馈(此前静默返回,用户以为按钮坏了)
                    Log.w(TAG, "buffer empty, nothing to save")
                    FileLogger.log(TAG, "save ignored: video buffer empty")
                    updateNotification("缓冲为空,无法保存(录制可能已中断)")
                    scope.launch(Dispatchers.Main) {
                        android.widget.Toast.makeText(
                            this@RecordingService,
                            "缓冲为空,无法保存,请留意通知栏录制状态",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    }
                    return@launch
                }
                val result = ClipWriter.write(
                    this@RecordingService, video, audio, videoFormat,
                    if (audio.isEmpty()) null else audioFormat,
                )
                savedEvents.tryEmit(SavedEvent(result.uri.toString(), result.durationMs))
                updateNotification("已保存 %.1f 秒高光".format(result.durationMs / 1000f))
            } catch (t: Throwable) {
                Log.e(TAG, "save failed", t)
                updateNotification("保存失败: ${t.message}")
            } finally {
                if (pipeline != null) {
                    state.value = State.Recording
                    showOverlay()
                }
            }
        }
    }

    private fun startTicker() {
        ticker?.cancel()
        stallRecoveries = 0
        ticker = scope.launch {
            while (isActive) {
                bufferedSeconds.value = ((pipeline?.videoBuffer?.bufferedDurationUs ?: 0L) / 1_000_000L).toInt()
                checkVideoStall()
                delay(500)
            }
        }
    }

    /** 连续自动恢复次数,防止无限重启循环。 */
    private var stallRecoveries = 0

    /** 看门狗:画面编码停滞时自动重启编码器(复用 VirtualDisplay,无需重新授权)。 */
    private fun checkVideoStall() {
        val p = pipeline ?: return
        if (state.value != State.Recording) return
        if (!p.videoStalled()) {
            // 画面恢复正常后重置计数,允许下次故障再次自动恢复
            stallRecoveries = 0
            return
        }
        FileLogger.log(TAG, "watchdog: video stalled, recoveries so far=$stallRecoveries")
        if (stallRecoveries < 3 && p.recoverEncoder()) {
            stallRecoveries++
            updateNotification("检测到画面中断,正在自动恢复…($stallRecoveries/3)")
        } else if (stallRecoveries >= 3) {
            // 三次都救不回来:投影已被系统回收等硬故障,只能提示用户手动重开
            updateNotification("录制异常且自动恢复失败,请停止后重新开始录制")
        }
    }

    private fun cleanup() {
        ticker?.cancel()
        ticker = null
        overlay?.hide()
        overlay = null
        runCatching { unregisterReceiver(batteryReceiver) }
        degraded = false
        try {
            pipeline?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "pipeline stop", t)
        }
        pipeline = null
        try {
            projection?.stop()
        } catch (_: Throwable) {
        }
        projection = null
    }

    private fun fail(message: String) {
        FileLogger.log(TAG, "FAIL: $message")
        state.value = State.Error(message)
        updateNotification(message)
    }

    // ---- 悬浮窗 ----

    private fun showOverlay() {
        if (overlay == null) overlay = OverlayManager(this)
        overlay?.show()
        overlay?.setRecordingState(true)
    }

    /** 设置变更后重建悬浮窗(隐藏开关/透明度/大小实时生效);未在录制则服务自停。 */
    private fun refreshOverlay() {
        if (pipeline == null) {
            stopSelf()
            return
        }
        overlay?.hide()
        overlay = OverlayManager(this)
        showOverlay()
    }

    // ---- 前台服务与通知 ----

    private fun startForegroundWithType(withMic: Boolean) {
        createChannel()
        val notification = buildNotification("高光回录运行中")
        if (Build.VERSION.SDK_INT >= 29) {
            val type = if (withMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIF_ID, notification, type)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "高光回录", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(text: String): Notification {
        val savePi = PendingIntent.getService(
            this, 1,
            Intent(this, RecordingService::class.java).setAction(ACTION_SAVE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this, 2,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openPi = PendingIntent.getActivity(
            this, 3,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("高光回录")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "保存回放", savePi).build())
            .addAction(Notification.Action.Builder(null, "停止", stopPi).build())
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        cleanup()
        scope.cancel()
        super.onDestroy()
    }

    /** 用户从最近任务划掉 App 时,前台服务也会被系统终止——录制随之结束。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        FileLogger.log(TAG, "task removed by user, recording will stop")
        updateNotification("App 已被划掉,录制已停止")
        super.onTaskRemoved(rootIntent)
    }
}
