package com.highlightrecorder.capture

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.highlightrecorder.buffer.EncodedPacket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 硬件视频编码器:MediaCodec async + inputSurface。
 * VirtualDisplay 直接渲染到 [inputSurface],全程无原始帧拷贝。
 * 输出回调把编码后的包转交 [onPacket](进环形缓冲)。
 */
class VideoEncoder(
    private val width: Int,
    private val height: Int,
    private val frameRate: Int,
    private val bitrateBps: Int,
    private val mime: String,
    private val iFrameIntervalSec: Int = 1,
) {
    companion object {
        private const val TAG = "VideoEncoder"
        const val TIMEOUT_US = 10_000L

        /** 优先选硬件加速编码器(避开10bit专属或安全编码器);找不到(或系统版本过低)回退默认选择。 */
        private fun createHardwareEncoder(mime: String): MediaCodec {
            if (Build.VERSION.SDK_INT >= 29) {
                val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                    info.isEncoder && !info.isSoftwareOnly &&
                        !info.name.contains("secure", ignoreCase = true) &&
                        info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
                }
                val hw = candidates.firstOrNull { !it.name.contains("10bit", ignoreCase = true) }
                    ?: candidates.firstOrNull()
                if (hw != null) {
                    Log.i(TAG, "using encoder: ${hw.name}")
                    return MediaCodec.createByCodecName(hw.name)
                }
                Log.w(TAG, "no hardware encoder for $mime, fallback to default")
            }
            return MediaCodec.createEncoderByType(mime)
        }
    }

    interface Listener {
        fun onPacket(packet: EncodedPacket)
        /** 编码器输出格式确定时回调(含 csd-0/csd-1,封装 MP4 时必需)。 */
        fun onOutputFormat(format: MediaFormat)
        fun onError(t: Throwable)
    }

    var listener: Listener? = null

    private var codec: MediaCodec? = null
    private var handlerThread: HandlerThread? = null
    private val running = AtomicBoolean(false)

    @Volatile
    var inputSurface: Surface? = null
        private set

    @Volatile
    var outputFormat: MediaFormat? = null
        private set

    /** 转码场景:输入 Surface 送 EOS 后,输出端收到 EOS 置位,供调用方等待收尾。 */
    @Volatile
    var outputEos: Boolean = false
        private set

    fun signalEndOfInputStream() {
        runCatching { codec?.signalEndOfInputStream() }
    }

    private fun buildFormat(includeColor: Boolean, forceSdrProfile: Boolean): MediaFormat {
        return MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec)
            // 限速:源 120Hz 高刷时,超过编码帧率的帧在入队前直接丢弃,不进编码器
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, frameRate.toFloat())
            // 实时(real-time)优先级,确保硬件编码器全速处理、输入缓冲零积压,避免阻塞 SurfaceFlinger 导致前台游戏掉帧
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            // 部分机型需要显式码率模式
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
            )
            if (forceSdrProfile) {
                if (mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)) {
                    // 锁定 HEVC 8-bit Main Profile，防止天玑/骁龙部分驱动误走 10-bit 编码引起色彩泛黄/偏色
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                } else if (mime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)) {
                    // 锁定 AVC Main Profile，保证与系统录屏底层配置一致
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain)
                }
            }
            if (includeColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // 显式指定标准 BT.709 SDR 色彩空间与有限范围(16-235)，
                // 通知 SurfaceFlinger 将手机广色域(Display P3 / HDR)正确映射至 BT.709，消除色差与泛黄
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
        }
    }

    fun start() {
        var c = createHardwareEncoder(mime)
        // 逐项登记资源,configure/start 失败时 CapturePipeline 仍可用 stop 清理。
        codec = c
        val thread = HandlerThread("VideoEncoder")
        handlerThread = thread
        thread.start()
        val handler = Handler(thread.looper)
        val callback = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

            override fun onOutputBufferAvailable(
                codec: MediaCodec,
                index: Int,
                info: MediaCodec.BufferInfo,
            ) {
                // stop() 进行中/之后回调仍可能被触发,此时绝不能再碰 codec
                // (否则抛 IllegalStateException: Invalid to call during stop())
                if (!running.get()) return
                try {
                    // CODEC_CONFIG 包(csd 已随 format 下发)直接跳过;
                    // 释放统一在 finally 里做一次——此前此处先 release 再 return,
                    // finally 又释放一次,导致部分机型中途收到配置包时
                    // 抛 "index N is not owned by client"(重复释放)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        outputEos = true
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val buf = codec.getOutputBuffer(index)
                        if (buf != null) {
                            val data = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            buf.get(data)
                            val isKey = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            listener?.onPacket(EncodedPacket(data, info.presentationTimeUs, isKey))
                        }
                    }
                } catch (t: Throwable) {
                    // 停止过程中的竞态错误不上报(属正常现象)
                    if (running.get()) listener?.onError(t)
                } finally {
                    try {
                        codec.releaseOutputBuffer(index, false)
                    } catch (_: Exception) {
                    }
                }
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                if (!running.get()) return
                outputFormat = format
                val cs = if (format.containsKey(MediaFormat.KEY_COLOR_STANDARD)) format.getInteger(MediaFormat.KEY_COLOR_STANDARD) else -1
                val cr = if (format.containsKey(MediaFormat.KEY_COLOR_RANGE)) format.getInteger(MediaFormat.KEY_COLOR_RANGE) else -1
                val ct = if (format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) else -1
                com.highlightrecorder.data.FileLogger.log(TAG, "output format ${width}x${height} colorStandard=$cs colorRange=$cr colorTransfer=$ct")
                listener?.onOutputFormat(format)
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                if (running.get()) listener?.onError(e)
            }
        }
        c.setCallback(callback, handler)

        try {
            c.configure(buildFormat(includeColor = true, forceSdrProfile = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (t: Throwable) {
            Log.w(TAG, "encoder rejected BT.709/profile config, retrying without profile lock", t)
            runCatching { c.release() }
            c = createHardwareEncoder(mime)
            codec = c
            c.setCallback(callback, handler)
            try {
                c.configure(buildFormat(includeColor = true, forceSdrProfile = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (t2: Throwable) {
                Log.w(TAG, "encoder rejected BT.709 color config, falling back to base format", t2)
                runCatching { c.release() }
                c = createHardwareEncoder(mime)
                codec = c
                c.setCallback(callback, handler)
                c.configure(buildFormat(includeColor = false, forceSdrProfile = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        }
        inputSurface = c.createInputSurface()
        // start 可能同步触发 format/packet 回调,不能在它返回后才开放回调。
        running.set(true)
        try {
            c.start()
        } catch (t: Throwable) {
            stop()
            throw t
        }
        Log.i(TAG, "started ${width}x${height}@${frameRate} bitrate=$bitrateBps mime=$mime")
    }

    /** 请求下一帧为关键帧(降级/恢复时用于快速对齐分片边界)。 */
    fun requestKeyFrame() {
        if (!running.get()) return
        try {
            codec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        } catch (t: Throwable) {
            Log.w(TAG, "requestKeyFrame failed", t)
        }
    }

    /** 运行中调整码率(低电量/低内存降级用,API 19+)。 */
    fun adjustBitrate(bps: Int) {
        if (!running.get()) return
        try {
            codec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps)
            })
            Log.i(TAG, "bitrate adjusted to $bps")
        } catch (t: Throwable) {
            Log.w(TAG, "adjustBitrate failed", t)
        }
    }

    fun stop() {
        val wasRunning = running.getAndSet(false)
        if (!wasRunning && codec == null && handlerThread == null && inputSurface == null) return
        if (wasRunning) {
            try {
                codec?.stop()
            } catch (t: Throwable) {
                Log.w(TAG, "codec stop", t)
            }
        }
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        codec = null
        try {
            inputSurface?.release()
        } catch (_: Throwable) {
        }
        inputSurface = null
        handlerThread?.quitSafely()
        handlerThread = null
        Log.i(TAG, "stopped")
    }
}
