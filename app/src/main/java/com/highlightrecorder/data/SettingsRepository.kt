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

    // 编解码不依赖 Context,可直接以纯 Preferences 验证旧数据迁移和默认值。
    internal companion object Codec {
        private object Keys {
            val REWIND = intPreferencesKey("rewind_seconds")
            val RESOLUTION = intPreferencesKey("resolution_short_edge")
            val FPS = intPreferencesKey("frame_rate")
            val BITRATE = intPreferencesKey("video_bitrate_bps")
            val CUSTOM_BITRATE = intPreferencesKey("custom_video_bitrate_bps")
            val MIME = stringPreferencesKey("video_mime")
            val AUDIO = stringPreferencesKey("audio_source")
            val OVERLAY_ALPHA = floatPreferencesKey("overlay_alpha")
            val OVERLAY_SCALE = floatPreferencesKey("overlay_scale")
            val OVERLAY_AUTO_SNAP = booleanPreferencesKey("overlay_auto_snap")
            val SAVE_HAPTICS = booleanPreferencesKey("save_haptics")
            val SAVE_VISUAL_FEEDBACK = booleanPreferencesKey("save_visual_feedback")
            val OVERLAY_EDGE = booleanPreferencesKey("overlay_edge_hide")
            val OVERLAY_HIDDEN = booleanPreferencesKey("overlay_hidden")
            val OVERLAY_DISABLED = booleanPreferencesKey("overlay_disabled")
            val OVERLAY_ICON_MODE = booleanPreferencesKey("overlay_icon_mode")
            val OVERLAY_LABEL = stringPreferencesKey("overlay_label")
            val OVERLAY_CLICK = stringPreferencesKey("overlay_click_action")
            val OVERLAY_DOUBLE_CLICK = stringPreferencesKey("overlay_double_click_action")
            val OVERLAY_DOUBLE_CLICK_MIGRATED = booleanPreferencesKey("overlay_double_click_migrated")
            val OVERLAY_TRIPLE_CLICK = stringPreferencesKey("overlay_triple_click_action")
            val OVERLAY_LONG_PRESS = stringPreferencesKey("overlay_long_press_action")
            val AUDIO_OFFSET_MS = intPreferencesKey("audio_offset_ms")
            val THEME_MODE = stringPreferencesKey("theme_mode")
            val THEME_COLOR = stringPreferencesKey("theme_color")
            val CAPTURE_SINGLE_APP = booleanPreferencesKey("capture_single_app")
            val TRASH_DAYS = intPreferencesKey("trash_auto_delete_days")
            val MATERIAL_DAYS = intPreferencesKey("material_auto_delete_days")
            val CONFIRM_SAVE_FULL_GAME = booleanPreferencesKey("confirm_save_full_game")
            val LIBRARY_LARGE_VIEW = booleanPreferencesKey("library_large_view")
            val FORCE_DIRECT_CAPTURE = booleanPreferencesKey("force_direct_capture")
            val SAVE_DESTINATION = stringPreferencesKey("save_destination")
            val INSTALL_INITIALIZED = booleanPreferencesKey("install_initialized")
        }

        internal fun fromPrefs(p: Preferences) = RecordingSettings(
            rewindSeconds = p[Keys.REWIND] ?: 30,
            resolutionShortEdge = p[Keys.RESOLUTION] ?: 0,
            frameRate = p[Keys.FPS] ?: 60,
            videoBitrateBps = p[Keys.BITRATE] ?: 8_000_000,
            customVideoBitrateBps = p[Keys.CUSTOM_BITRATE]
                ?: p[Keys.BITRATE]?.takeIf { it !in listOf(4_000_000, 8_000_000, 16_000_000) }
                ?: 12_000_000,
            videoMime = p[Keys.MIME] ?: "video/avc",
            audioSource = p[Keys.AUDIO]?.let {
                runCatching { AudioSource.valueOf(it) }.getOrNull()
            } ?: AudioSource.INTERNAL,
            overlayAlpha = p[Keys.OVERLAY_ALPHA] ?: 0.80f,
            overlayScale = p[Keys.OVERLAY_SCALE] ?: 1.0f,
            overlayAutoSnap = p[Keys.OVERLAY_AUTO_SNAP] ?: false,
            saveHaptics = p[Keys.SAVE_HAPTICS] ?: true,
            saveVisualFeedback = p[Keys.SAVE_VISUAL_FEEDBACK] ?: true,
            overlayEdgeHide = p[Keys.OVERLAY_EDGE] ?: false,
            overlayDisabled = p[Keys.OVERLAY_DISABLED] ?: false,
            overlayIconMode = p[Keys.OVERLAY_ICON_MODE] ?: false,
            overlayLabel = p[Keys.OVERLAY_LABEL]?.trim()?.takeIf { it.isNotEmpty() }?.take(4) ?: "存",
            overlayClickAction = p[Keys.OVERLAY_CLICK]?.let { runCatching { OverlayAction.valueOf(it) }.getOrNull() } ?: OverlayAction.SAVE,
            overlayDoubleClickAction = migratedDoubleClickAction(p),
            overlayTripleClickAction = p[Keys.OVERLAY_TRIPLE_CLICK]?.let { runCatching { OverlayAction.valueOf(it) }.getOrNull() } ?: OverlayAction.NONE,
            overlayLongPressAction = p[Keys.OVERLAY_LONG_PRESS]?.let { runCatching { OverlayAction.valueOf(it) }.getOrNull() } ?: OverlayAction.NONE,
            audioOffsetMs = (p[Keys.AUDIO_OFFSET_MS] ?: 0).coerceIn(-500, 500),
            themeMode = ThemeMode.from(p[Keys.THEME_MODE]).value,
            themeColor = p[Keys.THEME_COLOR] ?: "highlight_red",
            captureSingleApp = p[Keys.CAPTURE_SINGLE_APP] ?: false,
            trashAutoDeleteDays = p[Keys.TRASH_DAYS] ?: 30,
            materialAutoDeleteDays = p[Keys.MATERIAL_DAYS] ?: 30,
            confirmSaveFullGame = p[Keys.CONFIRM_SAVE_FULL_GAME] ?: true,
            libraryLargeView = p[Keys.LIBRARY_LARGE_VIEW] ?: false,
            forceDirectCapture = p[Keys.FORCE_DIRECT_CAPTURE] ?: false,
            saveDestination = p[Keys.SAVE_DESTINATION]?.let {
                runCatching { SaveDestination.valueOf(it) }.getOrNull()
            } ?: SaveDestination.MATERIAL_BOX,
        )

        /**
         * 旧版本把“打开软件”作为双击默认值存入 DataStore，仅改代码默认值不会影响这些用户。
         * 未迁移过的 OPEN_APP 视为旧默认，一次性改为整局录制开关；
         * 迁移标记写入后，用户再主动选择打开软件会按原样保留。
         */
        private fun migratedDoubleClickAction(p: Preferences): OverlayAction {
            val stored = p[Keys.OVERLAY_DOUBLE_CLICK]?.let {
                runCatching { OverlayAction.valueOf(it) }.getOrNull()
            }
            if (p[Keys.OVERLAY_DOUBLE_CLICK_MIGRATED] != true && stored == OverlayAction.OPEN_APP) {
                return OverlayAction.TOGGLE_FULL_GAME
            }
            return stored ?: OverlayAction.TOGGLE_FULL_GAME
        }

        internal fun writeTo(p: MutablePreferences, s: RecordingSettings) {
            p[Keys.REWIND] = s.rewindSeconds
            p[Keys.RESOLUTION] = s.resolutionShortEdge
            p[Keys.FPS] = s.frameRate
            p[Keys.BITRATE] = s.videoBitrateBps
            p[Keys.CUSTOM_BITRATE] = s.customVideoBitrateBps
            p[Keys.MIME] = s.videoMime
            p[Keys.AUDIO] = s.audioSource.name
            p[Keys.OVERLAY_ALPHA] = s.overlayAlpha
            p[Keys.OVERLAY_SCALE] = s.overlayScale
            p[Keys.OVERLAY_AUTO_SNAP] = s.overlayAutoSnap
            p[Keys.SAVE_HAPTICS] = s.saveHaptics
            p[Keys.SAVE_VISUAL_FEEDBACK] = s.saveVisualFeedback
            p[Keys.OVERLAY_EDGE] = s.overlayEdgeHide
            p[Keys.OVERLAY_DISABLED] = s.overlayDisabled
            p[Keys.OVERLAY_ICON_MODE] = s.overlayIconMode
            p[Keys.OVERLAY_LABEL] = s.overlayLabel.trim().takeIf { it.isNotEmpty() }?.take(4) ?: "存"
            p[Keys.OVERLAY_CLICK] = s.overlayClickAction.name
            p[Keys.OVERLAY_DOUBLE_CLICK] = s.overlayDoubleClickAction.name
            p[Keys.OVERLAY_DOUBLE_CLICK_MIGRATED] = true
            p[Keys.OVERLAY_TRIPLE_CLICK] = s.overlayTripleClickAction.name
            p[Keys.OVERLAY_LONG_PRESS] = s.overlayLongPressAction.name
            p[Keys.AUDIO_OFFSET_MS] = s.audioOffsetMs.coerceIn(-500, 500)
            p[Keys.THEME_MODE] = s.themeMode
            p[Keys.THEME_COLOR] = s.themeColor
            p[Keys.CAPTURE_SINGLE_APP] = s.captureSingleApp
            p[Keys.TRASH_DAYS] = s.trashAutoDeleteDays
            p[Keys.MATERIAL_DAYS] = s.materialAutoDeleteDays
            p[Keys.CONFIRM_SAVE_FULL_GAME] = s.confirmSaveFullGame
            p[Keys.LIBRARY_LARGE_VIEW] = s.libraryLargeView
            p[Keys.FORCE_DIRECT_CAPTURE] = s.forceDirectCapture
            p[Keys.SAVE_DESTINATION] = s.saveDestination.name
            p[Keys.INSTALL_INITIALIZED] = true
        }
    }

    val settings: Flow<RecordingSettings> = context.dataStore.data.map { fromPrefs(it) }

    /** 仅落盘一次旧版双击默认值迁移，避免每次启动重写全部设置。 */
    suspend fun migrateLegacyDefaults() {
        context.dataStore.edit { p ->
            if (p[Codec.Keys.OVERLAY_DOUBLE_CLICK_MIGRATED] == true) return@edit
            val stored = p[Codec.Keys.OVERLAY_DOUBLE_CLICK]?.let {
                runCatching { OverlayAction.valueOf(it) }.getOrNull()
            }
            if (stored == OverlayAction.OPEN_APP || stored == null) {
                p[Codec.Keys.OVERLAY_DOUBLE_CLICK] = OverlayAction.TOGGLE_FULL_GAME.name
            }
            p[Codec.Keys.OVERLAY_DOUBLE_CLICK_MIGRATED] = true
        }
    }

    suspend fun update(transform: (RecordingSettings) -> RecordingSettings) {
        context.dataStore.edit { p ->
            writeTo(p, transform(fromPrefs(p)))
        }
    }
}
