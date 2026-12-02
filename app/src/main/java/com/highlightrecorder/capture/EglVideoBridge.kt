package com.highlightrecorder.capture

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 在 VirtualDisplay 与 MediaCodec inputSurface 之间插入轻量级 EGL/SurfaceTexture 中转层:
 * - VirtualDisplay 写入 GPU 纹理消费者 (SurfaceTexture), 使 SurfaceFlinger 走独立异步纹理通路 (isGpu=true),
 *   避免 SurfaceFlinger 主合成线程在 HW_VIDEO_ENCODER 队列上与编码器发生围栏/带宽争抢导致桌面及游戏卡顿;
 * - 在专用 GL 线程按目标帧率节拍抽帧并透传原始帧时间戳 (eglPresentationTimeANDROID),
 *   超出编码帧率的高刷帧直接 updateTexImage() 释放缓冲而不做无谓 GPU 渲染与编码。
 */
class EglVideoBridge(
    private val width: Int,
    private val height: Int,
    targetFps: Int,
    private val encoderInputSurface: Surface,
    private val context: Context? = null,
    var isFullScreenCapture: Boolean = false,
    private val overlayBitmap: android.graphics.Bitmap? = null,
) {
    companion object {
        private const val TAG = "EglVideoBridge"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        /** 亮度抽样:中心小块边长与最小间隔(约 1Hz),只读不改渲染,检测受保护内容全黑。 */
        private const val LUMA_PROBE_SIZE = 16
        private const val LUMA_PROBE_INTERVAL_NS = 1_000_000_000L

        private val VERTEX_COORDS = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f,
        )
        private val TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f,
        )

        private const val VERTEX_SHADER = """#version 300 es
            uniform mat4 uTexMatrix;
            in vec4 aPosition;
            in vec4 aTexCoord;
            out vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external : enable
            #extension GL_OES_EGL_image_external_essl3 : enable
            precision highp float;
            in vec2 vTexCoord;
            out vec4 fragColor;
            uniform samplerExternalOES sTexture;
            uniform vec3 uColorGain;
            uniform sampler2D uOverlay;
            uniform vec4 uOverlayRect;
            uniform float uOverlayEnabled;
            void main() {
                vec4 color = texture(sTexture, vTexCoord);
                vec3 corrected = color.rgb * uColorGain;
                vec4 base = vec4(clamp(corrected, 0.0, 1.0), color.a);
                if (uOverlayEnabled > 0.5 && uOverlayRect.z > 0.0 && uOverlayRect.w > 0.0) {
                    vec2 uv = (gl_FragCoord.xy - uOverlayRect.xy) / uOverlayRect.zw;
                    if (uv.x >= 0.0 && uv.x <= 1.0 && uv.y >= 0.0 && uv.y <= 1.0) {
                        vec4 wm = texture(uOverlay, vec2(uv.x, 1.0 - uv.y));
                        base.rgb = mix(base.rgb, wm.rgb, wm.a);
                    }
                }
                fragColor = base;
            }
        """
    }

    private val frameIntervalNs = 1_000_000_000L / targetFps.coerceAtLeast(1)
    private val stopped = AtomicBoolean(false)
    private val texMatrix = FloatArray(16)

    private val vertexBuf: FloatBuffer = ByteBuffer.allocateDirect(VERTEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(VERTEX_COORDS)
        .apply { position(0) }

    private val texBuf: FloatBuffer = ByteBuffer.allocateDirect(TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(TEX_COORDS)
        .apply { position(0) }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var oesTexId = 0
    private var aPositionLoc = -1
    private var aTexCoordLoc = -1
    private var uTexMatrixLoc = -1
    private var uTextureLoc = -1
    private var uColorGainLoc = -1
    private var uOverlayLoc = -1
    private var uOverlayRectLoc = -1
    private var uOverlayEnabledLoc = -1
    private var overlayTexId = 0
    private var surfaceTexture: SurfaceTexture? = null

    private val nightDisplayHelper: NightDisplayHelper? = context?.let { NightDisplayHelper(it) }
    private val currentGain = floatArrayOf(1.0f, 1.0f, 1.0f)
    private val targetGain = floatArrayOf(1.0f, 1.0f, 1.0f)
    private var isFirstFrame = true

    @Volatile
    var inputSurface: Surface? = null
        private set

    private var lastSwappedArrivalNs = 0L
    private var lastPresentedNs = 0L
    @Volatile private var frameArrived = 0
    @Volatile private var frameSwapped = 0
    @Volatile private var frameDropped = 0
    @Volatile private var swapFailures = 0
    private var lastDiagNs = 0L
    @Volatile private var glDrawErrors = 0
    @Volatile private var lastLuma = -1f
    /** 转码场景置 false:不因时间戳节流丢帧,保证每一帧都编码(录屏实时场景才需要节流)。 */
    @Volatile var allowFrameDrop = true

    /** 低频亮度抽样回调(中心块平均亮度 0..1);为 null 时完全不做 readback。不影响渲染输出。 */
    @Volatile var onLumaSample: ((Float) -> Unit)? = null
    private var lastLumaProbeNs = 0L
    private val lumaProbeBuf = ByteBuffer.allocateDirect(LUMA_PROBE_SIZE * LUMA_PROBE_SIZE * 4)
        .order(ByteOrder.nativeOrder())

    private fun updateTargetGain() {
        val helper = nightDisplayHelper
        // 只要系统护眼生效就补偿:实测单应用(任务级)采集同样带上系统暖色矩阵,
        // 不能再用 isFullScreen 作为闸门,否则单应用录制依旧偏黄。
        if (helper == null || !helper.isActivated) {
            targetGain[0] = 1.0f
            targetGain[1] = 1.0f
            targetGain[2] = 1.0f
        } else {
            val kelvin = helper.colorTemp
            val t = ((kelvin - 2500f) / 1600f).coerceIn(0.0f, 1.0f)
            val gScale = 0.88f + 0.12f * t
            val bScale = 0.55f + 0.45f * t
            targetGain[0] = 1.0f
            targetGain[1] = 1.0f / gScale
            targetGain[2] = 1.0f / bScale
        }
    }

    fun start(): Surface {
        val t = HandlerThread("EglVideoBridge", Process.THREAD_PRIORITY_DISPLAY)
        thread = t
        t.start()
        val h = Handler(t.looper)
        handler = h
        val latch = CountDownLatch(1)
        var initError: Throwable? = null
        h.post {
            try {
                initGl()
            } catch (err: Throwable) {
                initError = err
                releaseGl()
            } finally {
                latch.countDown()
            }
        }
        check(latch.await(3, TimeUnit.SECONDS)) { "EglVideoBridge init timed out" }
        initError?.let { throw it }
        return checkNotNull(inputSurface) { "EglVideoBridge surface unavailable" }
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        val h = handler
        val t = thread
        if (h != null && t != null && t.isAlive) {
            if (Thread.currentThread() === t) {
                releaseGl()
                t.quitSafely()
            } else {
                val latch = CountDownLatch(1)
                val posted = h.post {
                    try {
                        releaseGl()
                    } finally {
                        latch.countDown()
                    }
                }
                if (posted) {
                    latch.await(1500, TimeUnit.MILLISECONDS)
                }
                t.quitSafely()
            }
        } else {
            releaseGl()
        }
        handler = null
        thread = null
    }

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }

        val config = chooseConfig(eglDisplay)
        eglContext = EGL14.eglCreateContext(
            eglDisplay, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
        )
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed: 0x${EGL14.eglGetError().toString(16)}" }

        eglSurface = EGL14.eglCreateWindowSurface(
            eglDisplay, config, encoderInputSurface, intArrayOf(EGL14.EGL_NONE), 0,
        )
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed: 0x${EGL14.eglGetError().toString(16)}" }

        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "eglMakeCurrent failed: 0x${EGL14.eglGetError().toString(16)}"
        }

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTextureLoc = GLES20.glGetUniformLocation(program, "sTexture")
        uColorGainLoc = GLES20.glGetUniformLocation(program, "uColorGain")
        uOverlayLoc = GLES20.glGetUniformLocation(program, "uOverlay")
        uOverlayRectLoc = GLES20.glGetUniformLocation(program, "uOverlayRect")
        uOverlayEnabledLoc = GLES20.glGetUniformLocation(program, "uOverlayEnabled")

        // unit1 必须始终绑一个 2D 纹理:uOverlay 是 sampler2D,若默认指向 unit0(外部纹理)
        // 会因采样器类型冲突使 glDrawArrays 报 GL_INVALID_OPERATION(0x502)→整屏全黑。
        // 无水印时绑 1x1 占位纹理,由 uOverlayEnabled=0 关闭混合。
        run {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            overlayTexId = ids[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val bmp = overlayBitmap
            if (bmp != null) {
                android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            } else {
                val one = ByteBuffer.allocateDirect(4).put(byteArrayOf(0, 0, 0, 0)).apply { position(0) }
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, one)
            }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }

        val texIds = IntArray(1)
        GLES20.glGenTextures(1, texIds, 0)
        oesTexId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTexId).apply {
            setDefaultBufferSize(width, height)
            setOnFrameAvailableListener({ onFrameAvailable() }, handler)
        }
        surfaceTexture = st
        inputSurface = Surface(st)

        nightDisplayHelper?.startListening()
        isFirstFrame = true
        updateTargetGain()
        currentGain[0] = targetGain[0]
        currentGain[1] = targetGain[1]
        currentGain[2] = targetGain[2]

        Log.i(TAG, "started ${width}x${height} frameIntervalNs=$frameIntervalNs")
    }

    private fun onFrameAvailable() {
        val st = surfaceTexture ?: return
        if (stopped.get()) return
        try {
            st.updateTexImage()
        } catch (t: Throwable) {
            if (!stopped.get()) Log.w(TAG, "updateTexImage failed", t)
            return
        }
        if (stopped.get()) return
        frameArrived++
        // 节流一律用本线程的到达时钟(System.nanoTime, CLOCK_MONOTONIC)。
        // 生产者时间戳(st.timestamp)在部分 ROM 上可能恒定/回跳/基差巨大,用它做节流会永久饿死
        // (实测 arrived=936 但 swapped=1)。到达时钟单调递增,任何生产者行为都不会饿死。
        val arrivalNs = System.nanoTime()
        val rawTs = st.timestamp

        if (allowFrameDrop && lastSwappedArrivalNs != 0L &&
            arrivalNs - lastSwappedArrivalNs < frameIntervalNs - 2_000_000L
        ) {
            frameDropped++
            return
        }

        // PTS 优先用生产者时间戳(与音频/系统时钟同源),但必须单调;无效或回跳时退回到达时钟。
        val ptsNs = maxOf(lastPresentedNs + 1_000L, if (rawTs > 0L) rawTs else arrivalNs)
        lastPresentedNs = ptsNs

        st.getTransformMatrix(texMatrix)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniform1i(uTextureLoc, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)

        // 1. 获取目标Gain（如果不是全屏或者没开护眼，目标是1.0；否则是补偿值）
        updateTargetGain()

        // 2. 平滑插值（首次绘制直接对齐目标Gain避免开局渐变，后续每帧贴近约 8%，平滑拟合系统约1秒过渡动画）
        if (isFirstFrame) {
            isFirstFrame = false
            currentGain[0] = targetGain[0]
            currentGain[1] = targetGain[1]
            currentGain[2] = targetGain[2]
        } else {
            val lerpFactor = 0.08f
            currentGain[0] += (targetGain[0] - currentGain[0]) * lerpFactor
            currentGain[1] += (targetGain[1] - currentGain[1]) * lerpFactor
            currentGain[2] += (targetGain[2] - currentGain[2]) * lerpFactor
        }

        // 3. 传给Shader
        GLES20.glUniform3f(uColorGainLoc, currentGain[0], currentGain[1], currentGain[2])

        // 4. 水印叠加(2D 纹理,右下角,半透明)。unit1 始终绑 2D 纹理并指向 uOverlay,
        // 避免 sampler2D 默认落在 unit0(外部纹理)导致 GL_INVALID_OPERATION 全黑。
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
        GLES20.glUniform1i(uOverlayLoc, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        val bmp = overlayBitmap
        if (bmp != null && overlayTexId != 0) {
            val margin = height * 0.03f
            val oh = height * 0.07f
            val ow = oh * bmp.width.toFloat() / bmp.height.toFloat()
            val rx = width - margin - ow
            val ry = margin
            GLES20.glUniform4f(uOverlayRectLoc, rx, ry, ow, oh)
            GLES20.glUniform1f(uOverlayEnabledLoc, 1f)
        } else {
            GLES20.glUniform1f(uOverlayEnabledLoc, 0f)
        }

        vertexBuf.position(0)
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vertexBuf)

        texBuf.position(0)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, texBuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        // draw 静默失败(如外部纹理采样不支持)会输出清屏色=全黑,必须暴露错误码。
        val drawErr = GLES20.glGetError()
        if (drawErr != GLES20.GL_NO_ERROR) {
            glDrawErrors++
            if (glDrawErrors <= 5 || glDrawErrors % 300 == 0) {
                Log.e(TAG, "glDrawArrays error=0x${drawErr.toString(16)} count=$glDrawErrors")
            }
        }

        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)

        // 在交换前读取刚绘制的中心小块亮度(约 1Hz),用于受保护内容全黑提示;失败静默忽略。
        maybeProbeLuma()

        // 返回值必须检查:失败时不更新节流记账,否则后续帧会基于"虚假已提交"被丢弃且无任何日志。
        val ptsOk = EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
        val swapOk = EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        if (!ptsOk || !swapOk) {
            swapFailures++
            if (swapFailures <= 5 || swapFailures % 300 == 0) {
                Log.e(TAG, "swap failed ptsOk=$ptsOk swapOk=$swapOk err=0x${EGL14.eglGetError().toString(16)} failures=$swapFailures")
            }
            return
        }
        lastSwappedArrivalNs = arrivalNs
        frameSwapped++
        // 周期诊断:真机上据此区分"节流饿死"(swapped≈1)与"SF 写黑"(swapped 正常但 luma≈0)。
        if (arrivalNs - lastDiagNs > 5_000_000_000L) {
            lastDiagNs = arrivalNs
            Log.i(TAG, "diag arrived=$frameArrived swapped=$frameSwapped dropped=$frameDropped swapFail=$swapFailures glErr=$glDrawErrors luma=$lastLuma")
        }
    }

    /**
     * 低频亮度抽样:仅当设置了 [onLumaSample] 且距上次抽样足够久时,读取中心 [LUMA_PROBE_SIZE] 方块
     * 并回调平均亮度。SECURE/受保护内容会被系统整屏置黑,中心块即可代表;不修改渲染结果。
     * 注意:glReadPixels 会引入一次 GPU→CPU 同步,已限频到约 1Hz、16×16 以尽量减小对流畅度的影响。
     */
    private fun maybeProbeLuma() {
        val cb = onLumaSample ?: return
        val now = System.nanoTime()
        if (now - lastLumaProbeNs < LUMA_PROBE_INTERVAL_NS) return
        lastLumaProbeNs = now
        runCatching {
            val size = LUMA_PROBE_SIZE
            val x = ((width - size) / 2).coerceAtLeast(0)
            val y = ((height - size) / 2).coerceAtLeast(0)
            lumaProbeBuf.clear()
            GLES20.glReadPixels(x, y, size, size, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lumaProbeBuf)
            var sum = 0L
            val n = size * size
            for (i in 0 until n) {
                val r = lumaProbeBuf.get(i * 4).toInt() and 0xFF
                val g = lumaProbeBuf.get(i * 4 + 1).toInt() and 0xFF
                val b = lumaProbeBuf.get(i * 4 + 2).toInt() and 0xFF
                sum += (r * 299 + g * 587 + b * 114) / 1000
            }
            lastLuma = sum.toFloat() / n / 255f
            cb(lastLuma)
        }
    }

    private fun releaseGl() {
        Log.i(TAG, "bridge frames arrived=$frameArrived swapped=$frameSwapped")
        runCatching { nightDisplayHelper?.stopListening() }
        runCatching { surfaceTexture?.setOnFrameAvailableListener(null) }
        runCatching { inputSurface?.release() }
        inputSurface = null
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        if (overlayTexId != 0) {
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(overlayTexId), 0) }
            overlayTexId = 0
        }

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            }
            if (oesTexId != 0) {
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
                oesTexId = 0
            }
            if (program != 0) {
                runCatching { GLES20.glDeleteProgram(program) }
                program = 0
            }
            uColorGainLoc = -1
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            runCatching { EGL14.eglTerminate(eglDisplay) }
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun chooseConfig(display: EGLDisplay): EGLConfig {
        // 上下文是 ES3(#version 300 es),config 必须同时声明 ES2|ES3 位(EGL_OPENGL_ES3_BIT_KHR=0x40)。
        // 只声明 ES2 时部分驱动选出的 config 与 ES3 上下文/编码器输入面不兼容,渲染结果为全黑。
        // 不再提供丢 RECORDABLE 的回退:对 MediaCodec 输入面非 recordable 会 EGL_BAD_MATCH。
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT or 0x40,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            "eglChooseConfig failed"
        }
        return configs[0]!!
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val prog = GLES20.glCreateProgram()
        check(prog != 0) { "glCreateProgram failed" }
        GLES20.glAttachShader(prog, v)
        GLES20.glAttachShader(prog, f)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        check(status[0] == GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            "glLinkProgram failed: $log"
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        check(shader != 0) { "glCreateShader failed" }
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            "glCompileShader failed: $log"
        }
        return shader
    }
}
