package com.highlightrecorder.data

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore by preferencesDataStore(name = "settings")

/** 设置持久化(DataStore)。服务启动时经 [SettingsHolder] 读取快照。 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val REWIND = intPreferencesKey("rewind_seconds")
        val RESOLUTION = intPreferencesKey("resolution_short_edge")
        val FPS = intPreferencesKey("frame_rate")
        val BITRATE = intPreferencesKey("video_bitrate_bps")
        val MIME = stringPreferencesKey("video_mime")
        val AUDIO = stringPreferencesKey("audio_source")
        val OVERLAY_ALPHA = floatPreferencesKey("overlay_alpha")
        val OVERLAY_SCALE = floatPreferencesKey("overlay_scale")
        val OVERLAY_EDGE = booleanPreferencesKey("overlay_edge_hide")
        val OVERLAY_HIDDEN = booleanPreferencesKey("overlay_hidden")
        val OVERLAY_DISABLED = booleanPreferencesKey("overlay_disabled")
        val OVERLAY_LABEL = stringPreferencesKey("overlay_label")
        val OVERLAY_CLICK = stringPreferencesKey("overlay_click_action")
        val OVERLAY_DOUBLE_CLICK = stringPreferencesKey("overlay_double_click_action")
        val OVERLAY_LONG_PRESS = stringPreferencesKey("overlay_long_press_action")
        val AUDIO_OFFSET_MS = intPreferencesKey("audio_offset_ms")
        val THEME_COLOR = stringPreferencesKey("theme_color")
        val CAPTURE_SINGLE_APP = booleanPreferencesKey("capture_single_app")
        val TRASH_DAYS = intPreferencesKey("trash_auto_delete_days")
    }

    private fun fromPrefs(p: Preferences) = RecordingSettings(
        rewindSeconds = p[Keys.REWIND] ?: 30,
        resolutionShortEdge = p[Keys.RESOLUTION] ?: 720,
        frameRate = p[Keys.FPS] ?: 30,
        videoBitrateBps = p[Keys.BITRATE] ?: 8_000_000,
        videoMime = p[Keys.MIME] ?: "video/avc",
        audioSource = p[Keys.AUDIO]?.let {
            runCatching { AudioSource.valueOf(it) }.getOrNull()
        } ?: AudioSource.INTERNAL,
        overlayAlpha = p[Keys.OVERLAY_ALPHA] ?: 0.85f,
        overlayScale = p[Keys.OVERLAY_SCALE] ?: 1.0f,
        overlayEdgeHide = p[Keys.OVERLAY_EDGE] ?: false,
        overlayDisabled = p[Keys.OVERLAY_DISABLED] ?: false,
        overlayLabel = p[Keys.OVERLAY_LABEL]?.trim()?.takeIf { it.isNotEmpty() }?.take(4) ?: "存",
        overlayClickAction = p[Keys.OVERLAY_CLICK]?.let { runCatching { OverlayAction.valueOf(it) }.getOrNull() } ?: OverlayAction.SAVE,
        overlayDoubleClickAction = p[Keys.OVERLAY_DOUBLE_CLICK]?.let { runCatching { OverlayAction.valueOf(it) }.getOrNull() } ?: OverlayAction.OPEN_APP,
        overlayLongPressAction = p[Keys.OVERLAY_LONG_PRESS]?.let { runCatching { OverlayAction.valueOf(it) }.getOrNull() } ?: OverlayAction.STOP_RECORDING,
        audioOffsetMs = (p[Keys.AUDIO_OFFSET_MS] ?: 0).coerceIn(-500, 500),
        themeColor = p[Keys.THEME_COLOR] ?: "highlight_red",
        captureSingleApp = p[Keys.CAPTURE_SINGLE_APP] ?: false,
        trashAutoDeleteDays = p[Keys.TRASH_DAYS] ?: 30,
    )

    private fun writeTo(p: MutablePreferences, s: RecordingSettings) {
        p[Keys.REWIND] = s.rewindSeconds
        p[Keys.RESOLUTION] = s.resolutionShortEdge
        p[Keys.FPS] = s.frameRate
        p[Keys.BITRATE] = s.videoBitrateBps
        p[Keys.MIME] = s.videoMime
        p[Keys.AUDIO] = s.audioSource.name
        p[Keys.OVERLAY_ALPHA] = s.overlayAlpha
        p[Keys.OVERLAY_SCALE] = s.overlayScale
        p[Keys.OVERLAY_EDGE] = s.overlayEdgeHide
        p[Keys.OVERLAY_DISABLED] = s.overlayDisabled
        p[Keys.OVERLAY_LABEL] = s.overlayLabel.trim().takeIf { it.isNotEmpty() }?.take(4) ?: "存"
        p[Keys.OVERLAY_CLICK] = s.overlayClickAction.name
        p[Keys.OVERLAY_DOUBLE_CLICK] = s.overlayDoubleClickAction.name
        p[Keys.OVERLAY_LONG_PRESS] = s.overlayLongPressAction.name
        p[Keys.AUDIO_OFFSET_MS] = s.audioOffsetMs.coerceIn(-500, 500)
        p[Keys.THEME_COLOR] = s.themeColor
        p[Keys.CAPTURE_SINGLE_APP] = s.captureSingleApp
        p[Keys.TRASH_DAYS] = s.trashAutoDeleteDays
    }

    val settings: Flow<RecordingSettings> = context.dataStore.data.map { fromPrefs(it) }

    suspend fun update(transform: (RecordingSettings) -> RecordingSettings) {
        context.dataStore.edit { p ->
            writeTo(p, transform(fromPrefs(p)))
        }
    }
}
