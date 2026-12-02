package com.highlightrecorder.upload

import android.graphics.Bitmap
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

/**
 * 离线转码渲染器(替代实时录屏用的 EglVideoBridge)。
 *
 * 为什么不用 EglVideoBridge:它面向"实时录屏"——按目标帧率丢帧节流、用 eglPresentationTimeANDROID
 * 透传系统实时呈现时间戳。转码离线源时这些逻辑会吞掉几乎全部帧(实测编码器只产 1 包、产物空壳)。
 *
 * 本渲染器由解码器帧回调驱动:每帧 updateTexImage → 渲染(含水印)→ 用"帧序号×帧间隔"的合成 PTS
 * 喂给编码器,逐帧不丢。颜色恒为中性(uColorGain=1,不做护眼补偿),无实时节流、无系统时间戳依赖。
 */
class OfflineTranscodeRenderer(
    private val width: Int,
    private val height: Int,
    targetFps: Int,
    private val encoderInputSurface: Surface,
    private val overlayBitmap: Bitmap?,
    /** 逐通道增益;非空时用于抵消系统护眼烤进画面的暖色(如 [1.0, 1.11, 1.62])。 */
    private val colorGain: FloatArray? = null,
) {
    companion object {
        private const val TAG = "OfflineRenderer"
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private val VERTEX_COORDS = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val TEX_COORDS = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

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
            uniform sampler2D uOverlay;
            uniform vec4 uOverlayRect;
            uniform float uOverlayEnabled;
            uniform vec3 uColorGain;
            void main() {
                vec4 color = texture(sTexture, vTexCoord);
                vec4 base = vec4(clamp(color.rgb * uColorGain, 0.0, 1.0), color.a);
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
    private val texMatrix = FloatArray(16)
    private val vertexBuf: FloatBuffer = ByteBuffer.allocateDirect(VERTEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().put(VERTEX_COORDS).apply { position(0) }
    private val texBuf: FloatBuffer = ByteBuffer.allocateDirect(TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().put(TEX_COORDS).apply { position(0) }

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
    private var uOverlayLoc = -1
    private var uOverlayRectLoc = -1
    private var uOverlayEnabledLoc = -1
    private var uColorGainLoc = -1
    private var overlayTexId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var frameIndex = 0L
    @Volatile private var released = false

    /** 初始化 GL 并返回供解码器渲染的生产者 Surface。 */
    fun start(): Surface {
        val t = HandlerThread("OfflineTranscode", Process.THREAD_PRIORITY_DISPLAY)
        thread = t
        t.start()
        val h = Handler(t.looper)
        handler = h
        val latch = CountDownLatch(1)
        var initError: Throwable? = null
        h.post {
            try { initGl() } catch (err: Throwable) { initError = err; releaseGl() } finally { latch.countDown() }
        }
        check(latch.await(5, TimeUnit.SECONDS)) { "OfflineRenderer init timed out" }
        initError?.let { throw it }
        return checkNotNull(surfaceTexture?.let { Surface(it) }) { "OfflineRenderer surface unavailable" }
    }

    /** 解码器帧回调(在解码线程调用):转发到 GL 线程,渲染该帧并以合成 PTS 喂编码器。 */
    fun renderFrame() {
        val h = handler ?: return
        if (released) return
        val done = CountDownLatch(1)
        val ok = h.post {
            try {
                val st = surfaceTexture ?: return@post
                st.updateTexImage()
                st.getTransformMatrix(texMatrix)
                draw()
                // 合成呈现时间戳:帧序号×帧间隔,逐帧递增,与系统实时时钟无关。
                val ptsNs = frameIndex * frameIntervalNs
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
                EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                frameIndex++
            } catch (t: Throwable) {
                Log.w(TAG, "renderFrame failed", t)
            } finally {
                done.countDown()
            }
        }
        // 同步等待该帧渲染完成,保证帧序与编码器背压(不让解码器领先编码器太多)。
        if (ok) done.await(5, TimeUnit.SECONDS)
    }

    fun release() {
        released = true
        val h = handler
        val t = thread
        if (h != null && t != null && t.isAlive) {
            val latch = CountDownLatch(1)
            h.post { try { releaseGl() } finally { latch.countDown() } }
            latch.await(2, TimeUnit.SECONDS)
            t.quitSafely()
        }
        handler = null
        thread = null
    }

    private fun draw() {
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniform1i(uTextureLoc, 0)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, texMatrix, 0)
        val gain = colorGain
        if (gain != null) {
            GLES20.glUniform3f(uColorGainLoc, gain[0], gain[1], gain[2])
        } else {
            GLES20.glUniform3f(uColorGainLoc, 1f, 1f, 1f)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlayTexId)
        GLES20.glUniform1i(uOverlayLoc, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        val bmp = overlayBitmap
        if (bmp != null && overlayTexId != 0) {
            val margin = height * 0.03f
            val oh = height * 0.07f
            val ow = oh * bmp.width.toFloat() / bmp.height.toFloat()
            GLES20.glUniform4f(uOverlayRectLoc, width - margin - ow, margin, ow, oh)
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
        GLES20.glDisableVertexAttribArray(aPositionLoc)
        GLES20.glDisableVertexAttribArray(aTexCoordLoc)
    }

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "eglInitialize failed" }
        val config = chooseConfig(eglDisplay)
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, encoderInputSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "eglMakeCurrent failed" }

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uTextureLoc = GLES20.glGetUniformLocation(program, "sTexture")
        uOverlayLoc = GLES20.glGetUniformLocation(program, "uOverlay")
        uOverlayRectLoc = GLES20.glGetUniformLocation(program, "uOverlayRect")
        uOverlayEnabledLoc = GLES20.glGetUniformLocation(program, "uOverlayEnabled")
        uColorGainLoc = GLES20.glGetUniformLocation(program, "uColorGain")

        // unit1 始终绑 2D 纹理:uOverlay(sampler2D) 若默认指向 unit0(外部纹理)会
        // GL_INVALID_OPERATION→全黑。无水印时绑 1x1 占位,uOverlayEnabled=0 关闭混合。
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

        surfaceTexture = SurfaceTexture(oesTexId).apply { setDefaultBufferSize(width, height) }
        Log.i(TAG, "started ${width}x${height} frameIntervalNs=$frameIntervalNs")
    }

    private fun releaseGl() {
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        if (overlayTexId != 0) { runCatching { GLES20.glDeleteTextures(1, intArrayOf(overlayTexId), 0) }; overlayTexId = 0 }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            runCatching { EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
            if (oesTexId != 0) { runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }; oesTexId = 0 }
            if (program != 0) { runCatching { GLES20.glDeleteProgram(program) }; program = 0 }
            if (eglSurface != EGL14.EGL_NO_SURFACE) { runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }; eglSurface = EGL14.EGL_NO_SURFACE }
            if (eglContext != EGL14.EGL_NO_CONTEXT) { runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }; eglContext = EGL14.EGL_NO_CONTEXT }
            runCatching { EGL14.eglTerminate(eglDisplay) }
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun chooseConfig(display: EGLDisplay): EGLConfig {
        val attrs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT or 0x40, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, num, 0) && num[0] > 0) { "eglChooseConfig failed" }
        return configs[0]!!
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, v)
        GLES20.glAttachShader(prog, f)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        check(status[0] == GLES20.GL_TRUE) { "glLinkProgram failed: ${GLES20.glGetProgramInfoLog(prog)}" }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) { "glCompileShader failed: ${GLES20.glGetShaderInfoLog(shader)}" }
        return shader
    }
}
