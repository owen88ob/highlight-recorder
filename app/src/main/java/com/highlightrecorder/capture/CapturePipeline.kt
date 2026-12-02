package com.highlightrecorder.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Surface
import com.highlightrecorder.buffer.AudioRingBuffer
import com.highlightrecorder.buffer.EncodedPacket
import com.highlightrecorder.buffer.RingSegmentBuffer
import com.highlightrecorder.buffer.VideoSegment
import com.highlightrecorder.data.AudioSource
import com.highlightrecorder.data.FileLogger
import com.highlightrecorder.data.RecordingSettings
import java.util.concurrent.Executors

/** 一次原子捕获的编码快照;所有 PTS 仍使用视频/音频共用的原始时基。 */
data class RecordingSnapshot(
    val video: List<VideoSegment>,
    val audio: List<EncodedPacket>,
    val videoFormat: MediaFormat,
    val audioFormat: MediaFormat?,
    val generation: Long,
    /** 本次捕获允许的最后视频 PTS(包含该包)。 */
    val cutoffPtsUs: Long,
)

/**
 * MediaProjection → VirtualDisplay → VideoEncoder → 环形缓冲。
 * 首次 start 保持同步;stop/restart 的 native 释放与重建在专用串行线程执行。
 * Listener 总是在主线程通知。stop 立即使回调/快照失效,资源释放随后完成。
 */
class CapturePipeline(
    private val context: Context,
    private val settings: RecordingSettings,
    private val projection: MediaProjection,
    val enableReplayBuffer: Boolean = true,
    var isFullScreenCapture: Boolean = !settings.captureSingleApp || Build.VERSION.SDK_INT < 34,
) {
    companion object {
        private const val TAG = "CapturePipeline"
        private const val SLACK_SECONDS = 2

        /** 近黑亮度阈值(0..1)与连续抽样次数(亮度抽样约 1Hz),用于受保护内容提示。 */
        private const val BLACK_LUMA_THRESHOLD = 0.02f
        private const val BLACK_STREAK_LIMIT = 3
    }

    interface Listener {
        fun onError(t: Throwable)
        fun onVideoFormat(format: MediaFormat)
        fun onAudioFormat(format: MediaFormat) = Unit
        /** 旋转或 watchdog 重建完成,缓存已重新开始。 */
        fun onRotationChanged()
        fun onAudioUnavailable(reason: String)
    }

    var listener: Listener? = null

    /** 实际下发码率(高码率档按分辨率补足);环形缓冲字节预算须按它估算,否则抬码率后预算偏低、回退被误缩短。 */
    private val effectiveBitrateBps = EncodingCaps.effectiveVideoBitrate(context, settings)

    /** 当前编码器实际码率(随重建更新);服务降级/恢复以此为基准,避免按配置值减半却低于实际生效码率。 */
    @Volatile
    var currentBitrateBps: Int = effectiveBitrateBps
        private set

    val videoBuffer = RingSegmentBuffer(
        capacityUs = (settings.rewindSeconds + SLACK_SECONDS) * 1_000_000L,
        maxBytes = minOf(
            768L * 1024 * 1024,
            maxOf(
                300L * 1024 * 1024,
                effectiveBitrateBps / 8L * (settings.rewindSeconds + SLACK_SECONDS) * 3 / 2,
            ),
        ).toInt(),
    ).apply {
        onByteBudgetEvict = { total ->
            FileLogger.log(TAG, "byte budget evict: buffer=${total / 1024 / 1024}MB, VBR 峰值超预估,回退时长被临时缩短")
        }
    }
    val audioBuffer = AudioRingBuffer((settings.rewindSeconds + SLACK_SECONDS) * 1_000_000L)
    /** Full-game output is separate from the rewind ring and never expands that ring. */
    @Volatile var fullGame: com.highlightrecorder.buffer.FullGameSession? = null

    /**
     * 可见性采集门。单应用目标不可见(Android 14+ 可见性回调)或熄屏(API<34 广播)期间置 false:
     * 编码器仍在产包,但视频/音频包都不写入回录环与整局,避免"黑帧+正常音频"落盘。
     * 判定与两路缓冲写入同在 snapshotLock 内,保证快照截止点与门状态一致。
     */
    @Volatile
    var captureGateOpen: Boolean = true
        private set

    /** 门控关闭期间丢弃的包数,重新打开时记录供诊断。 */
    private var gatedVideoDropped = 0L
    private var gatedAudioDropped = 0L

    /** 亮度抽样连续近黑计数(有包但全黑),用于受保护内容提示;只提示、不丢帧、不改色。 */
    @Volatile private var blackLumaStreak = 0
    @Volatile private var lastLumaSampleNs = 0L

    private val videoState = EncoderGeneration<MediaFormat>()
    private val snapshotLock = videoState.lock
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lifecycle = Executors.newSingleThreadExecutor { task ->
        Thread(task, "CapturePipelineLifecycle")
    }

    val videoFormat: MediaFormat? get() = videoState.format

    @Volatile
    var audioFormat: MediaFormat? = null
        private set

    /** 当前视频编码器代次与该代真实输出包数;重启计数归零。 */
    val generation: Long get() = videoState.number
    val videoPacketCount: Long get() = videoState.packetCount

    /**
     * 实测输出帧率(代次内 packetCount 时间窗差分,诊断用)。
     * 门控关闭/静态画面(暂停菜单、桌面)天然偏低,属合法静默,不代表故障;
     * 仅供日志与用户反馈定位"配置帧率 vs 实际帧率"失配,绝不据此自动重启(重启会清空回录环)。
     */
    @Volatile
    var measuredVideoFps: Int = 0
        private set
    private var fpsSampleNs = 0L
    private var fpsSampleCount = 0L
    private var fpsSampleGen = 0L

    /** 由服务 ticker 周期调用;窗口≥2s 才更新,代次切换时重新起算,避免混用两代包数。 */
    fun sampleVideoFps() {
        synchronized(snapshotLock) {
            val now = System.nanoTime()
            val gen = videoState.number
            if (gen != fpsSampleGen || fpsSampleNs == 0L) {
                fpsSampleGen = gen
                fpsSampleNs = now
                fpsSampleCount = videoState.packetCount
                return
            }
            val elapsedNs = now - fpsSampleNs
            if (elapsedNs < 2_000_000_000L) return
            val delta = videoState.packetCount - fpsSampleCount
            measuredVideoFps = (delta * 1_000_000_000L / elapsedNs).toInt()
            fpsSampleNs = now
            fpsSampleCount = videoState.packetCount
        }
    }

    @Volatile
    private var encoder: VideoEncoder? = null
    @Volatile
    private var videoBridge: EglVideoBridge? = null

    /** 当前编码代次是否走 GPU 通路做了护眼色彩补偿;为 false 时护眼开启的成片会偏黄。 */
    @Volatile
    var colorCorrectionActive: Boolean = false
        private set
    private var audioEncoder: AudioCaptureEncoder? = null
    @Volatile
    private var virtualDisplay: VirtualDisplay? = null
    private var audioToken = 0L
    @Volatile
    private var lastRotation: Int = Surface.ROTATION_0
    @Volatile
    private var currentWidth = 0
    @Volatile
    private var currentHeight = 0
    private var restartQueued = false
    private var stopped = false
    private var lastRestartNs = 0L

    @Volatile
    var running = false
        private set

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY || !running) return
            val rot = currentRotation()
            if (rot == lastRotation) return
            lastRotation = rot
            val (w, h) = resolveSize()
            // getRealSize 已包含旋转,不再次交换宽高;保留 0°↔180° 跳过重建。
            if (w == currentWidth && h == currentHeight) {
                FileLogger.log(TAG, "rotation changed but size unchanged, skip restart")
                return
            }
            enqueueRestart(watchdog = false)
        }
    }

    @Synchronized
    fun start() {
        val token = synchronized(snapshotLock) {
            check(!running && !stopped) { "pipeline already started or stopped" }
            running = true
            beginGenerationLocked()
        }
        try {
            lastRotation = currentRotation()
            startVideo(token)
            lifecycle.execute { if (running) startAudio() }
            context.getSystemService(DisplayManager::class.java)
                ?.registerDisplayListener(displayListener, mainHandler)
            FileLogger.log(TAG, "pipeline started generation=$token audio=${settings.audioSource} " +
                "offsetMs=${settings.audioOffsetMs} size=${currentWidth}x$currentHeight rotation=$lastRotation")
        } catch (t: Throwable) {
            stop()
            throw t
        }
    }

    /**
     * 格式/代次、两路缓存与视频闭区间截止点由同一把锁捕获。
     * 格式尚未就绪或本代没有视频包时抛 IllegalStateException。
     * 音频只按视频 IDR 起点和 cutoff 裁包,不按音频自身窗口再裁一次。
     */
    fun captureSnapshot(windowUs: Long): RecordingSnapshot = synchronized(snapshotLock) {
        check(running) { "pipeline is not running" }
        check(enableReplayBuffer) { "replay buffer is disabled in full-game-only mode" }
        val format = checkNotNull(videoState.format) { "video format is not ready" }
        val cutoff = checkNotNull(videoBuffer.latestPtsUs) { "no video packets in this generation" }
        val video = videoBuffer.snapshot(windowUs, cutoff)
        val audio = if (video.isEmpty() || audioFormat == null) emptyList() else {
            audioBuffer.snapshot(video.first().startPtsUs, cutoff)
        }
        RecordingSnapshot(video, audio, format, audioFormat, generation, cutoff)
    }

    /** 兼容旧调用方;新保存调用方必须使用 captureSnapshot 一起取得同代格式。 */
    fun snapshot(windowUs: Long): Pair<List<VideoSegment>, List<EncodedPacket>> = synchronized(snapshotLock) {
        val cutoff = videoBuffer.latestPtsUs ?: return@synchronized emptyList<VideoSegment>() to emptyList()
        val video = videoBuffer.snapshot(windowUs, cutoff)
        video to if (video.isEmpty()) emptyList() else audioBuffer.snapshot(video.first().startPtsUs, cutoff)
    }

    fun requestKeyFrame() = encoder?.requestKeyFrame()
    fun adjustBitrate(bps: Int) = encoder?.adjustBitrate(bps)

    /**
     * 由服务在可见性/熄屏边沿调用。关→开时请求关键帧,让恢复可见后的首帧即为 IDR;
     * 门控期间被丢弃的包数在此记录。重复设置同一状态不重复请求关键帧。
     */
    fun setCaptureGate(open: Boolean) {
        if (captureGateOpen == open) return
        captureGateOpen = open
        if (open) {
            synchronized(snapshotLock) {
                FileLogger.log(TAG, "capture gate reopened, droppedWhileClosed video=$gatedVideoDropped audio=$gatedAudioDropped")
                gatedVideoDropped = 0L
                gatedAudioDropped = 0L
                blackLumaStreak = 0
            }
            requestKeyFrame()
        } else {
            FileLogger.log(TAG, "capture gate closed (target invisible or screen off), dropping packets")
        }
    }

    /** 内容级判据:门控开启(目标可见)却持续近黑约 3 秒,提示内容可能受保护;无近期抽样不算。 */
    val persistentBlack: Boolean
        get() = captureGateOpen && blackLumaStreak >= BLACK_STREAK_LIMIT &&
            System.nanoTime() - lastLumaSampleNs < 5_000_000_000L

    data class WatchdogEvidence(val generation: Long, val packetSeen: Boolean, val needsRecovery: Boolean)

    /** 同一锁内读取代次、真实包和启动期限，避免旋转恰好发生时混用两代状态。 */
    fun watchdogEvidence(stallMs: Long = 10_000): WatchdogEvidence = synchronized(snapshotLock) {
        WatchdogEvidence(
            videoState.number,
            running && videoState.packetCount > 0L,
            running && videoState.awaitingFirstPacket(System.nanoTime(), stallMs * 1_000_000L),
        )
    }

    /**
     * true = 本次重建请求已受理,不代表编码器已恢复。10 秒限频按单调时钟计算。
     * 调用方应比较 generation 和该代 videoPacketCount 确认恢复,不能用宽限期当作成功。
     */
    fun recoverEncoder(): Boolean = enqueueRestart(watchdog = true)

    @Synchronized
    private fun enqueueRestart(watchdog: Boolean): Boolean {
        val token = synchronized(snapshotLock) {
            if (!running || virtualDisplay == null || restartQueued || stopped) return false
            val now = System.nanoTime()
            if (watchdog && lastRestartNs != 0L && now - lastRestartNs < 10_000_000_000L) return false
            lastRestartNs = now
            restartQueued = true
            beginGenerationLocked()
        }
        lifecycle.execute {
            var restartCompleted = false
            try {
                if (!isCurrent(token)) return@execute
                val vd = virtualDisplay ?: return@execute
                FileLogger.log(TAG, "restartEncoder begin generation=$token watchdog=$watchdog")
                vd.setSurface(null)
                val oldBridge = videoBridge
                videoBridge = null
                oldBridge?.stop()
                val old = encoder
                encoder = null
                old?.stop()
                if (!isCurrent(token)) return@execute
                val (enc, fps) = createEncoder(token)
                encoder = enc
                val mirrorSurface = attachBridge(currentWidth, currentHeight, fps, enc)
                if (!isCurrent(token)) return@execute // stop 的串行清理任务会释放 enc 与 bridge。
                vd.resize(currentWidth, currentHeight, virtualDisplayDpi())
                vd.setSurface(mirrorSurface)
                synchronized(snapshotLock) { videoState.markStarted(token, System.nanoTime()) }
                FileLogger.log(TAG, "encoder restarted generation=$token ${currentWidth}x$currentHeight rotation=$lastRotation")
                restartCompleted = true
                notifyVideo(token) { it.onRotationChanged() }
            } catch (t: Throwable) {
                if (isCurrent(token)) {
                    FileLogger.log(TAG, "restart encoder failed generation=$token", t)
                    notifyVideo(token) { it.onError(t) }
                }
            } finally {
                synchronized(snapshotLock) { restartQueued = false }
                // 重建期间可能再次旋转;事件已合并,完成后核对一次最终尺寸。
                mainHandler.post {
                    if (restartCompleted && running) {
                        val (w, h) = resolveSize()
                        if (w != currentWidth || h != currentHeight) enqueueRestart(watchdog = false)
                    }
                }
            }
        }
        return true
    }

    /** 必须持有 snapshotLock;AAC encoder 沿用,同一音轨格式继续有效,两路包同时清空。 */
    private fun beginGenerationLocked(): Long {
        videoBuffer.clear()
        audioBuffer.clear()
        return videoState.begin(System.nanoTime())
    }

    private fun createEncoder(token: Long): Pair<VideoEncoder, Int> {
        val (w, h) = resolveSize()
        currentWidth = w
        currentHeight = h
        val fps = EncodingCaps.clampFrameRate(context, settings, w, h)
        if (fps != settings.frameRate) {
            FileLogger.log(TAG, "frame rate clamped: ${settings.frameRate} -> $fps (${w}x$h)")
        }
        // 高码率档按分辨率×有效帧率补足清晰所需码率(只升不降),低/中档保持用户选择;按编码器范围钳制。
        val bitrate = EncodingCaps.effectiveVideoBitrate(settings, w, h, fps)
        currentBitrateBps = bitrate
        if (bitrate != settings.videoBitrateBps) {
            FileLogger.log(TAG, "bitrate adapted: ${settings.videoBitrateBps} -> $bitrate (${w}x$h@$fps)")
        }
        EncodingCaps.logCaps(context, settings, "encoder start generation=$token")
        val enc = VideoEncoder(w, h, fps, bitrate, settings.videoMime)
        enc.listener = object : VideoEncoder.Listener {
            override fun onPacket(packet: EncodedPacket) {
                synchronized(snapshotLock) {
                    if (!videoState.acceptPacket(token, System.nanoTime())) return
                    if (!captureGateOpen) {
                        // 目标不可见/熄屏:黑帧不入回录环与整局,仅计数供诊断。
                        // 仍计入本代包数,让看门狗知道编码通路活着,避免误重启清空缓冲。
                        gatedVideoDropped++
                        return
                    }
                    if (enableReplayBuffer) videoBuffer.onPacket(packet)
                    fullGame?.onVideo(packet)
                    if (videoState.packetCount == 1L) {
                        FileLogger.log(TAG, "first video packet generation=$token ptsUs=${packet.ptsUs} " +
                            "key=${packet.isKeyFrame} audioPtsOffsetMs=${settings.audioOffsetMs} replay=$enableReplayBuffer")
                    }
                }
            }

            override fun onOutputFormat(format: MediaFormat) {
                synchronized(snapshotLock) {
                    if (!videoState.acceptFormat(token, format)) return
                }
                notifyVideo(token) { it.onVideoFormat(format) }
            }

            override fun onError(t: Throwable) {
                if (!isCurrent(token)) return
                Log.e(TAG, "video encoder error generation=$token", t)
                notifyVideo(token) { it.onError(t) }
            }
        }
        try {
            enc.start()
        } catch (t: Throwable) {
            enc.stop()
            throw t
        }
        if (enableReplayBuffer) {
            videoBuffer.onSegmentOverrun = { if (isCurrent(token)) enc.requestKeyFrame() }
        }
        return enc to fps
    }

    private fun startVideo(token: Long) {
        val (enc, fps) = createEncoder(token)
        encoder = enc
        val mirrorSurface = attachBridge(currentWidth, currentHeight, fps, enc)
        val vd = projection.createVirtualDisplay(
            virtualDisplayName(), currentWidth, currentHeight,
            virtualDisplayDpi(),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            mirrorSurface, null, null,
        )
        virtualDisplay = vd
        synchronized(snapshotLock) { videoState.markStarted(token, System.nanoTime()) }
        Log.i(TAG, "video started generation=$token ${currentWidth}x$currentHeight fps=$fps rotation=$lastRotation")
    }

    private fun attachBridge(width: Int, height: Int, fps: Int, enc: VideoEncoder): Surface {
        val encSurface = checkNotNull(enc.inputSurface) { "encoder input surface missing" }
        if (!shouldUseTextureBridge()) {
            FileLogger.log(TAG, "direct encoder inputSurface (no texture bridge)")
            return encSurface
        }
        return runCatching {
            val bridge = EglVideoBridge(
                width = width,
                height = height,
                targetFps = fps,
                encoderInputSurface = encSurface,
                context = context,
                isFullScreenCapture = isFullScreenCapture,
            )
            // 低频亮度抽样:只用于"有包但持续全黑"的受保护内容提示,不参与渲染/丢帧。
            bridge.onLumaSample = { luma ->
                synchronized(snapshotLock) {
                    lastLumaSampleNs = System.nanoTime()
                    blackLumaStreak = if (luma <= BLACK_LUMA_THRESHOLD) blackLumaStreak + 1 else 0
                }
            }
            try {
                val mirror = bridge.start()
                videoBridge = bridge
                colorCorrectionActive = true
                FileLogger.log(
                    TAG,
                    "EglVideoBridge started (isFullScreen=$isFullScreenCapture, nightLight=${NightDisplayHelper.isNightLightActive(context)})",
                )
                mirror
            } catch (t: Throwable) {
                bridge.stop()
                throw t
            }
        }.getOrElse { err ->
            colorCorrectionActive = false
            FileLogger.log(TAG, "EglVideoBridge fallback to direct encoder inputSurface", err)
            encSurface
        }
    }

    private fun shouldUseTextureBridge(): Boolean {
        // 诊断:设置项强制直连(禁用 GPU 桥)。
        if (settings.forceDirectCapture) return false
        // 仅 debug 的诊断开关:adb shell settings put global hrec_force_bridge 1 可强制走桥取诊断,
        // 默认 0,正式版不受影响。
        if (com.highlightrecorder.BuildConfig.DEBUG &&
            android.provider.Settings.Global.getInt(context.contentResolver, "hrec_force_bridge", 0) == 1
        ) {
            return true
        }
        // 系统护眼会把暖色烤进采集画面,直连无法抵消;GPU 通路做着色器逆增益补偿。
        // 该通路曾全黑的根因是 sampler2D(uOverlay) 默认落在 unit0(外部纹理)致
        // glDrawArrays GL_INVALID_OPERATION;已修复(unit1 始终绑 2D 纹理),真机 glErr=0 验证。
        return NightDisplayHelper.isNightLightActive(context)
    }

    private fun isXiaomiOrHyperOs(): Boolean =
        CaptureCompatibility.shouldUseHyperOsTextureBridge(
            manufacturer = Build.MANUFACTURER,
            brand = Build.BRAND,
            enableHwcVds = SystemPropertiesCompat.get("debug.sf.enable_hwc_vds"),
            forceHwcVirtualDisplay = SystemPropertiesCompat.get("ro.surface_flinger.force_hwc_copy_for_virtual_displays"),
        )

    private fun virtualDisplayName(): String =
        if (isXiaomiOrHyperOs()) "StableScreenRecorderCore-display" else "highlight-recorder"

    private fun virtualDisplayDpi(): Int =
        if (isXiaomiOrHyperOs()) 1 else context.resources.displayMetrics.densityDpi

    private fun startAudio() {
        if (settings.audioSource == AudioSource.MUTE) return
        val token = synchronized(snapshotLock) {
            if (!running || stopped) return
            ++audioToken
        }
        val audio = AudioCaptureEncoder(settings.audioSource, projection, settings.audioOffsetMs)
        audioEncoder = audio
        try {
            runCatching {
                val am = context.getSystemService(android.media.AudioManager::class.java)
                FileLogger.log(
                    TAG,
                    "audio output props framesPerBuffer=" +
                        am?.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER) +
                        " sampleRate=" +
                        am?.getProperty(android.media.AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE),
                )
            }
            audio.listener = object : AudioCaptureEncoder.Listener {
                override fun onPacket(packet: EncodedPacket) {
                    synchronized(snapshotLock) {
                        if (!running || audioToken != token) return
                        if (!captureGateOpen) {
                            // 与视频同步丢弃:不可见/熄屏期间音频也不入缓冲,
                            // 否则保存时音频继续前移会把可见段音频挤出窗口,造成有声无画/音画错位。
                            gatedAudioDropped++
                            return
                        }
                        if (enableReplayBuffer) audioBuffer.onPacket(packet)
                        fullGame?.onAudio(packet)
                    }
                }

                override fun onOutputFormat(format: MediaFormat) {
                    val accepted = synchronized(snapshotLock) {
                        if (running && audioToken == token) {
                            audioFormat = format
                            true
                        } else false
                    }
                    if (accepted) mainHandler.post { if (running) listener?.onAudioFormat(format) }
                }

                override fun onError(t: Throwable) {
                    val current = synchronized(snapshotLock) {
                        if (!running || audioToken != token) false else {
                            audioToken++
                            audioFormat = null
                            audioBuffer.clear()
                            true
                        }
                    }
                    if (current) audioUnavailable("运行中音频出错", t)
                }
            }
            audio.start {
                synchronized(snapshotLock) { !running || audioToken != token }
            }
        } catch (t: Throwable) {
            audio.stop()
            if (audioEncoder === audio) audioEncoder = null
            val current = synchronized(snapshotLock) {
                if (!running || audioToken != token) false else {
                    audioToken++
                    audioFormat = null
                    audioBuffer.clear()
                    true
                }
            }
            if (current) audioUnavailable("音频初始化失败", t)
        }
    }

    private fun audioUnavailable(stage: String, t: Throwable) {
        FileLogger.log(TAG, "$stage source=${settings.audioSource} offsetMs=${settings.audioOffsetMs}", t)
        mainHandler.post {
            if (running) listener?.onAudioUnavailable("$stage: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** 立即失活;native stop/release 在串行线程完成。本实例 stop 后不可再次 start。 */
    @Synchronized
    fun stop() {
        synchronized(snapshotLock) {
            if (stopped) return
            stopped = true
            running = false
            videoState.invalidate()
            audioToken++
            audioFormat = null
            videoBuffer.clear()
            audioBuffer.clear()
        }
        runCatching {
            context.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(displayListener)
        }
        lifecycle.execute {
            try {
                runCatching { virtualDisplay?.setSurface(null) }
                runCatching { virtualDisplay?.release() }.onFailure { Log.w(TAG, "release virtual display", it) }
                virtualDisplay = null
                runCatching { videoBridge?.stop() }.onFailure { Log.w(TAG, "stop video bridge", it) }
                videoBridge = null
                runCatching { encoder?.stop() }.onFailure { Log.w(TAG, "stop video encoder", it) }
                encoder = null
                runCatching { audioEncoder?.stop() }.onFailure { Log.w(TAG, "stop audio encoder", it) }
                audioEncoder = null
                FileLogger.log(TAG, "pipeline stopped generation=$generation")
            } finally {
                lifecycle.shutdown()
            }
        }
    }

    private fun isCurrent(token: Long): Boolean = synchronized(snapshotLock) { videoState.isCurrent(token) }

    private fun notifyVideo(token: Long, notify: (Listener) -> Unit) {
        mainHandler.post { if (isCurrent(token)) listener?.let(notify) }
    }

    private fun currentRotation(): Int {
        val dm = context.getSystemService(DisplayManager::class.java)
        @Suppress("DEPRECATION")
        return dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
    }

    private fun resolveSize(): Pair<Int, Int> = EncodingCaps.resolveSize(context, settings)
}

/** 纯代次状态,调用方必须持有 lock,并在同一临界区写入对应缓存。 */
internal class EncoderGeneration<F> {
    val lock = Any()
    @Volatile var number = 0L
        private set
    @Volatile var format: F? = null
        private set
    @Volatile var packetCount = 0L
        private set
    private var graceStartNs = 0L
    private var active = false

    fun begin(nowNs: Long): Long {
        number++
        active = true
        format = null
        packetCount = 0L
        graceStartNs = nowNs
        return number
    }

    fun isCurrent(token: Long): Boolean = active && token == number

    fun acceptFormat(token: Long, value: F): Boolean {
        if (!isCurrent(token)) return false
        format = value
        return true
    }

    fun acceptPacket(token: Long, nowNs: Long): Boolean {
        if (!isCurrent(token)) return false
        packetCount++
        return true
    }

    fun markStarted(token: Long, nowNs: Long) {
        if (isCurrent(token)) graceStartNs = nowNs
    }

    /** 本代从未产出首包且宽限期已过;有包后的静默画面不算故障。 */
    fun awaitingFirstPacket(nowNs: Long, thresholdNs: Long): Boolean = active &&
        packetCount == 0L &&
        nowNs - graceStartNs > thresholdNs

    fun invalidate() {
        active = false
        format = null
        packetCount = 0L
    }
}
