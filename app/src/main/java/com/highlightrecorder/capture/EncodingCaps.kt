package com.highlightrecorder.capture

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log
import android.view.Display
import com.highlightrecorder.data.FileLogger
import com.highlightrecorder.data.RecordingSettings
import kotlin.math.roundToInt

/**
 * 设备编码能力探测:输出尺寸收敛 + 帧率上限 + 码率推荐。
 *
 * 帧率上限取「屏幕最高刷新率」「编码器声明最高帧率」两者较小值。
 * 厂商可持续估算(getAchievableFrameRatesFor)只用于码率预算与一句轻量提示,
 * 不再硬性禁用高帧率档位:高帧率交给用户自选,界面以中性文案说明可能更耗电发热。
 */
object EncodingCaps {
    private const val TAG = "EncodingCaps"

    /** 设置页帧率档位(按升序;高于设备上限的档位禁用)。 */
    val FRAME_RATE_OPTIONS = listOf(30, 60, 90, 120, 144, 165, 185)

    private const val FALLBACK_FPS = 60

    /**
     * 按设置与当前方向解析输出分辨率,保持屏幕宽高比,
     * 并收敛到编码器能力范围内(部分芯片长边上限 1920,超限 configure 直接失败)。
     *
     * 注意:Display.getRealSize() 返回的已是**当前方向**的尺寸(系统已随旋转交换),
     * 不能再按 rotation 手动交换——否则横屏会被二次旋转成竖屏尺寸
     * (双重旋转导致横竖屏算出同一尺寸,旋转检测被误判为"无变化"而跳过编码器重启)。
     */
    fun resolveSize(context: Context, settings: RecordingSettings): Pair<Int, Int> {
        val dm = context.getSystemService(DisplayManager::class.java)
        val display: Display? = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val real = android.graphics.Point()
        @Suppress("DEPRECATION")
        display?.getRealSize(real)
        var sw = if (real.x > 0) real.x else context.resources.displayMetrics.widthPixels
        var sh = if (real.y > 0) real.y else context.resources.displayMetrics.heightPixels
        if (sw <= 0 || sh <= 0) {
            sw = 1080; sh = 2400
        }

        val (w, h) = if (settings.resolutionShortEdge <= 0) {
            even(sw) to even(sh)
        } else {
            // 目标短边不超过屏幕实际短边,避免无谓放大(如 4K 档位用于 1080p 屏)
            val target = minOf(settings.resolutionShortEdge, minOf(sw, sh))
            if (sw <= sh) {
                target to (target.toLong() * sh / sw).toInt()
            } else {
                (target.toLong() * sw / sh).toInt() to target
            }.let { even(it.first) to even(it.second) }
        }
        return clampToEncoderCaps(settings.videoMime, w, h)
    }

    /** 屏幕支持过的最高刷新率(自适应刷新率平时会降到 60,不能只看当前值)。 */
    fun maxDisplayRefreshRate(context: Context): Int {
        val dm = context.getSystemService(DisplayManager::class.java)
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY) ?: return 60
        val max = display.supportedModes.maxOfOrNull { it.refreshRate } ?: return 60
        return max.roundToInt().coerceAtLeast(30)
    }

    /** 编码器声明支持的最高帧率(硬上限);拿不到时返回 [FALLBACK_FPS]。 */
    fun advertisedMaxFrameRate(mime: String, width: Int, height: Int): Int {
        val caps = videoCaps(mime) ?: return FALLBACK_FPS
        val range = runCatching { caps.getSupportedFrameRatesFor(width, height) }.getOrNull()
            ?: return FALLBACK_FPS
        return range.upper.toInt().coerceAtLeast(30)
    }

    /** 厂商给出的该分辨率可持续帧率估算;系统不支持时返回 null。 */
    fun sustainedFrameRate(mime: String, width: Int, height: Int): Int? {
        if (Build.VERSION.SDK_INT < 29) return null
        val caps = videoCaps(mime) ?: return null
        val range = runCatching { caps.getAchievableFrameRatesFor(width, height) }.getOrNull()
            ?: return null
        return range.upper.toInt().coerceAtLeast(1)
    }

    /**
     * 本机该分辨率下的帧率上限:屏幕刷新率与编码器声明上限取较小值。
     * 不再用厂商可持续估算硬性禁用高档位:高帧率交给用户自选,界面仅以轻量文案提示可能更耗电发热。
     * 界面禁用档位、自动收敛与管线 clamp 都派生于此,保证"所见即所录"。
     */
    fun frameRateCap(
        context: Context,
        settings: RecordingSettings,
        width: Int = resolveSize(context, settings).first,
        height: Int = resolveSize(context, settings).second,
    ): Int {
        return minOf(
            maxDisplayRefreshRate(context),
            advertisedMaxFrameRate(settings.videoMime, width, height),
        )
    }

    /** 真正可选的最高档位(用于界面显示"本机最高 N fps")。 */
    fun highestSelectableFrameRate(context: Context, settings: RecordingSettings): Int {
        val cap = frameRateCap(context, settings)
        return FRAME_RATE_OPTIONS.lastOrNull { it <= cap } ?: 30
    }

    /** 把设置里的帧率向下收敛到用户选择和设备能力共同允许的档位。 */
    fun clampFrameRate(context: Context, settings: RecordingSettings, width: Int, height: Int): Int =
        clampFrameRate(settings.frameRate, frameRateCap(context, settings, width, height))

    /** 纯选择逻辑;低于最低预设档时直接保留上界,不能用 30fps 兜底而向上升档。 */
    fun clampFrameRate(requestedFrameRate: Int, frameRateCap: Int): Int {
        require(requestedFrameRate > 0 && frameRateCap > 0) { "frame rates must be positive" }
        val limit = minOf(requestedFrameRate, frameRateCap)
        return FRAME_RATE_OPTIONS.lastOrNull { it <= limit } ?: limit
    }

    /** 高码率档阈值:达到此档(「高」/「极致」/自定义≥16M)才按分辨率补足清晰所需码率,低/中档保持用户选择。 */
    private const val HIGH_QUALITY_BITRATE_BPS = 16_000_000

    /**
     * 该分辨率×有效帧率下清晰所需的推荐码率 = 像素数 × 有效帧率 × 0.1bpp,按编码器码率范围钳制。
     * 0.1bpp 与本应用 1080p60@16Mbps 预设设计点一致;游戏高运动画面低于此值量化被迫拉高、画面发糊。
     * 有效帧率取 min(用户帧率, 可持续帧率):码率预算按真实能跑到的帧率分摊,而非按虚高配置。
     */
    fun recommendedVideoBitrate(mime: String, width: Int, height: Int, effectiveFps: Int): Int {
        val fps = effectiveFps.coerceAtLeast(1)
        val target = width.toLong() * height * fps / 10
        return clampBitrate(mime, target.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    /**
     * 实际下发编码器的码率:低/中档(<16Mbps)尊重用户选择;高码率档(≥16Mbps)按分辨率自动补足到
     * 清晰所需(只升不降),修复"原画+高码率预设仍模糊"。最终按编码器码率范围钳制,避免 configure 失败。
     */
    fun effectiveVideoBitrate(settings: RecordingSettings, width: Int, height: Int, fps: Int): Int {
        val sustained = sustainedFrameRate(settings.videoMime, width, height)
        val effectiveFps = if (sustained != null) minOf(fps, sustained) else fps
        val configured = settings.videoBitrateBps
        val target = if (configured >= HIGH_QUALITY_BITRATE_BPS) {
            maxOf(configured, recommendedVideoBitrate(settings.videoMime, width, height, effectiveFps))
        } else {
            configured
        }
        return clampBitrate(settings.videoMime, target)
    }

    /** 便捷重载:按当前设置解析分辨率与收敛帧率后计算实际码率(设置页显示与缓冲预算用)。 */
    fun effectiveVideoBitrate(context: Context, settings: RecordingSettings): Int {
        val (w, h) = resolveSize(context, settings)
        val fps = clampFrameRate(context, settings, w, h)
        return effectiveVideoBitrate(settings, w, h, fps)
    }

    /** 按编码器声明码率范围钳制;拿不到范围时原样返回(至少保证为正)。 */
    private fun clampBitrate(mime: String, bps: Int): Int {
        val positive = bps.coerceAtLeast(1)
        val range = runCatching { videoCaps(mime)?.bitrateRange }.getOrNull() ?: return positive
        return positive.coerceIn(range.lower, range.upper)
    }

    /**
     * 给用户看的简短说明:中性、轻量。选择高于本机可持续帧率的档位时,仅附一句影响提示,
     * 不做警告/弹窗/醒目样式。
     */
    fun capExplanation(context: Context, settings: RecordingSettings): String {
        val (w, h) = resolveSize(context, settings)
        val cap = frameRateCap(context, settings, w, h)
        val base = "本机最高 $cap fps。"
        val sustained = sustainedFrameRate(settings.videoMime, w, h)
        return if (sustained != null && settings.frameRate > sustained) {
            base + "高帧率更流畅，也会更耗电发热。"
        } else {
            base
        }
    }

    private fun videoCaps(mime: String): MediaCodecInfo.VideoCapabilities? {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        // 录制实际走硬件编码器,优先按硬件的能力判断
        val info = infos.firstOrNull {
            it.isEncoder && (Build.VERSION.SDK_INT < 29 || !it.isSoftwareOnly) && it.supports(mime)
        }
            ?: infos.firstOrNull { it.isEncoder && it.supports(mime) }
            ?: return null
        return runCatching { info.getCapabilitiesForType(mime).videoCapabilities }.getOrNull()
    }

    private fun MediaCodecInfo.supports(mime: String): Boolean =
        supportedTypes.any { it.equals(mime, ignoreCase = true) }

    /** 仅按编码器宽高硬上限与对齐约束收敛,保持屏幕原始分辨率与宽高比。
     *  不使用 isSizeSupported 循环缩小:该方法在不少芯片上对全屏分辨率保守返回 false,
     *  但 configure 实际可接受,旧版不缩也清晰;循环缩 10% 会把画面"固定弄小"导致导出模糊。
     *  真正超出硬上限时才等比缩小;configure 若仍失败由上层重建兜底。 */
    internal fun clampToEncoderCaps(mime: String, w: Int, h: Int): Pair<Int, Int> {
        val caps = videoCaps(mime) ?: return w to h
        val wa = caps.widthAlignment.coerceAtLeast(1)
        val ha = caps.heightAlignment.coerceAtLeast(1)
        val maxW = caps.supportedWidths.upper
        val maxH = caps.supportedHeights.upper
        var cw = w
        var ch = h
        if (cw > maxW || ch > maxH) {
            val scale = minOf(maxW.toDouble() / cw, maxH.toDouble() / ch)
            cw = (cw * scale).toInt()
            ch = (ch * scale).toInt()
        }
        cw = (cw / wa * wa).coerceAtLeast(wa)
        ch = (ch / ha * ha).coerceAtLeast(ha)
        if (cw != w || ch != h) {
            Log.w(TAG, "size clamped to encoder caps: ${w}x$h -> ${cw}x$ch")
        }
        return cw to ch
    }

    private fun even(v: Int): Int = v - (v % 2)

    /** 探测结果写入日志,便于用户反馈时核对(设置页与录制启动各记一次)。 */
    fun logCaps(context: Context, settings: RecordingSettings, stage: String) {
        val (w, h) = resolveSize(context, settings)
        FileLogger.log(
            TAG,
            "$stage ${w}x$h display=${maxDisplayRefreshRate(context)}Hz " +
                "advertised=${advertisedMaxFrameRate(settings.videoMime, w, h)} " +
                "sustained=${sustainedFrameRate(settings.videoMime, w, h)} " +
                "cap=${frameRateCap(context, settings, w, h)} requested=${settings.frameRate}",
        )
    }
}
