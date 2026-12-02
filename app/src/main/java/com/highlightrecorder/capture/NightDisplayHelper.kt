package com.highlightrecorder.capture

import android.content.Context
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings

class NightDisplayHelper(private val context: Context) {
    companion object {
        const val NIGHT_DISPLAY_ACTIVATED = "night_display_activated"
        const val NIGHT_DISPLAY_COLOR_TEMPERATURE = "night_display_color_temperature"
        const val DEFAULT_KELVIN = 3200

        fun isNightLightActive(context: Context): Boolean = try {
            Settings.Secure.getInt(context.contentResolver, NIGHT_DISPLAY_ACTIVATED, 0) == 1
        } catch (_: Exception) { false }

        fun getColorTemperature(context: Context): Int = try {
            val v = Settings.Secure.getInt(context.contentResolver, NIGHT_DISPLAY_COLOR_TEMPERATURE)
            if (v in 2000..6000) v else DEFAULT_KELVIN
        } catch (_: Exception) { DEFAULT_KELVIN }

        fun getCorrectionGain(context: Context, isFullScreen: Boolean): FloatArray {
            // isFullScreen 仅为历史签名保留:实测单应用(任务级)采集同样带上系统暖色矩阵,
            // 是否补偿只取决于系统护眼是否生效。
            if (!isNightLightActive(context)) {
                return floatArrayOf(1.0f, 1.0f, 1.0f)
            }
            val kelvin = getColorTemperature(context)
            val t = ((kelvin - 2500f) / 1600f).coerceIn(0.0f, 1.0f)
            val gScale = 0.88f + 0.12f * t
            val bScale = 0.55f + 0.45f * t
            return floatArrayOf(1.0f, 1.0f / gScale, 1.0f / bScale)
        }
    }

    private val uriActivated: Uri? = Settings.Secure.getUriFor(NIGHT_DISPLAY_ACTIVATED)
    private val uriTemp: Uri? = Settings.Secure.getUriFor(NIGHT_DISPLAY_COLOR_TEMPERATURE)

    @Volatile
    var isActivated: Boolean = false
        private set

    @Volatile
    var colorTemp: Int = DEFAULT_KELVIN
        private set

    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            refresh()
        }
    }

    fun startListening() {
        refresh()
        runCatching {
            uriActivated?.let { context.contentResolver.registerContentObserver(it, false, observer) }
            uriTemp?.let { context.contentResolver.registerContentObserver(it, false, observer) }
        }
    }

    fun stopListening() {
        runCatching {
            context.contentResolver.unregisterContentObserver(observer)
        }
    }

    fun refresh() {
        isActivated = isNightLightActive(context)
        colorTemp = getColorTemperature(context)
    }
}
