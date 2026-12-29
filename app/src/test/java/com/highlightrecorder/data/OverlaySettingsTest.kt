package com.highlightrecorder.data

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlaySettingsTest {
    @Test fun `fresh and old stores use safe frozen defaults`() {
        val defaults = RecordingSettings()
        assertEquals(30, defaults.rewindSeconds)
        assertEquals(0, defaults.resolutionShortEdge)
        assertEquals(60, defaults.frameRate)
        assertEquals(8_000_000, defaults.videoBitrateBps)
        assertEquals(QualityPreset.BALANCED, QualityPreset.match(defaults.resolutionShortEdge, defaults.frameRate, defaults.videoBitrateBps))
        assertEquals("video/avc", defaults.videoMime)
        assertEquals(SaveDestination.MATERIAL_BOX, defaults.saveDestination)
        assertEquals(AudioSource.INTERNAL, defaults.audioSource)
        assertEquals("system", defaults.themeMode)
        assertEquals("highlight_red", defaults.themeColor)
        assertEquals(OverlayAction.SAVE, defaults.overlayClickAction)
        assertEquals(OverlayAction.TOGGLE_FULL_GAME, defaults.overlayDoubleClickAction)
        assertEquals(OverlayAction.NONE, defaults.overlayTripleClickAction)
        assertEquals(OverlayAction.NONE, defaults.overlayLongPressAction)
        assertEquals(12_000_000, defaults.customVideoBitrateBps)
        assertEquals(0.80f, defaults.overlayAlpha)
        assertEquals(1.0f, defaults.overlayScale)
        assertFalse(defaults.overlayAutoSnap)
        assertTrue(defaults.saveHaptics)
        assertTrue(defaults.saveVisualFeedback)
        assertTrue(defaults.overlayIconMode)
        assertEquals(30, defaults.materialAutoDeleteDays)
        assertTrue(defaults.confirmSaveFullGame)

        assertEquals(SaveDestination.MATERIAL_BOX, SettingsRepository.fromPrefs(emptyPreferences()).saveDestination)
        assertEquals(defaults, SettingsRepository.fromPrefs(emptyPreferences()))
        val old = mutablePreferencesOf(
            booleanPreferencesKey("overlay_edge_hide") to true,
            stringPreferencesKey("overlay_label") to "五杀",
        )
        val migrated = SettingsRepository.fromPrefs(old)
        assertFalse(migrated.overlayAutoSnap)
        assertTrue(migrated.saveHaptics)
        assertTrue(migrated.saveVisualFeedback)
        assertTrue(migrated.overlayEdgeHide)
        assertEquals("五杀", migrated.overlayLabel)
    }

    @Test fun `free mode and independent feedback switches round trip`() {
        val expected = RecordingSettings(
            overlayAutoSnap = false,
            saveHaptics = false,
            saveVisualFeedback = true,
            overlayLabel = "高光",
            overlayLongPressAction = OverlayAction.OPEN_APP,
            themeMode = ThemeMode.DARK.value,
        )
        val prefs = mutablePreferencesOf()
        SettingsRepository.writeTo(prefs, expected)
        assertFalse(prefs[booleanPreferencesKey("overlay_auto_snap")]!!)
        assertFalse(prefs[booleanPreferencesKey("save_haptics")]!!)
        assertTrue(prefs[booleanPreferencesKey("save_visual_feedback")]!!)
        assertEquals(expected, SettingsRepository.fromPrefs(prefs))
    }

    @Test fun `updating an old store preserves legacy keys and existing appearance`() {
        val prefs = mutablePreferencesOf(
            booleanPreferencesKey("overlay_hidden") to true,
            booleanPreferencesKey("overlay_edge_hide") to true,
            stringPreferencesKey("theme_mode") to "light",
            stringPreferencesKey("theme_color") to "ocean_blue",
        )
        val original = SettingsRepository.fromPrefs(prefs)
        SettingsRepository.writeTo(prefs, original.copy(overlayAutoSnap = false))
        assertTrue(prefs[booleanPreferencesKey("overlay_hidden")]!!)
        assertTrue(prefs[booleanPreferencesKey("overlay_edge_hide")]!!)
        val updated = SettingsRepository.fromPrefs(prefs)
        assertEquals("light", updated.themeMode)
        assertEquals("ocean_blue", updated.themeColor)
        assertFalse(updated.overlayAutoSnap)
        assertTrue(updated.saveHaptics)
        assertTrue(updated.saveVisualFeedback)
    }

    @Test fun `all feedback combinations persist independently`() {
        for (snap in listOf(false, true)) {
            for (haptics in listOf(false, true)) {
                for (visual in listOf(false, true)) {
                    val settings = RecordingSettings(overlayAutoSnap = snap, saveHaptics = haptics, saveVisualFeedback = visual)
                    val prefs = mutablePreferencesOf()
                    SettingsRepository.writeTo(prefs, settings)
                    assertEquals(settings, SettingsRepository.fromPrefs(prefs))
                }
            }
        }
    }

    @Test fun `label remains at most four characters with a nonblank default`() {
        val prefs = mutablePreferencesOf(stringPreferencesKey("overlay_label") to "  一二三四五  ")
        assertEquals("一二三四", SettingsRepository.fromPrefs(prefs).overlayLabel)
        SettingsRepository.writeTo(prefs, RecordingSettings(overlayLabel = "    "))
        assertEquals("存", SettingsRepository.fromPrefs(prefs).overlayLabel)
    }

    @Test fun `quality presets correctly match common configurations`() {
        assertEquals(QualityPreset.FLUENT, QualityPreset.match(0, 30, 4_000_000))
        assertEquals(QualityPreset.BALANCED, QualityPreset.match(0, 60, 8_000_000))
        assertEquals(QualityPreset.HIGH, QualityPreset.match(0, 60, 12_000_000))
        assertEquals(QualityPreset.EXTREME, QualityPreset.match(0, 60, 16_000_000))
        assertEquals(QualityPreset.CUSTOM, QualityPreset.match(1080, 60, 12_000_000))
        assertEquals(QualityPreset.CUSTOM, QualityPreset.match(1440, 60, 16_000_000))
    }

    @Test fun `gesture and icon options persist safely`() {
        val custom = RecordingSettings(
            overlayDoubleClickAction = OverlayAction.NONE,
            overlayLongPressAction = OverlayAction.TOGGLE_FULL_GAME,
            overlayIconMode = false,
            materialAutoDeleteDays = 15,
        )
        val prefs = mutablePreferencesOf()
        SettingsRepository.writeTo(prefs, custom)
        val loaded = SettingsRepository.fromPrefs(prefs)
        assertEquals(OverlayAction.NONE, loaded.overlayDoubleClickAction)
        assertEquals(OverlayAction.TOGGLE_FULL_GAME, loaded.overlayLongPressAction)
        assertFalse(loaded.overlayIconMode)
        assertEquals(15, loaded.materialAutoDeleteDays)
    }

    @Test fun `capture options round trip without resetting confirmation`() {
        val original = RecordingSettings(
            captureSingleApp = true,
            confirmSaveFullGame = false,
            forceDirectCapture = true,
        )
        val prefs = mutablePreferencesOf()
        SettingsRepository.writeTo(prefs, original.copy(overlayAlpha = 0.5f))
        val loaded = SettingsRepository.fromPrefs(prefs)
        assertTrue(loaded.captureSingleApp)
        assertFalse(loaded.confirmSaveFullGame)
        assertTrue(loaded.forceDirectCapture)
        assertEquals(0.5f, loaded.overlayAlpha)
    }

    @Test fun `legacy open-app double click migrates to toggle full game once`() {
        val legacy = mutablePreferencesOf(stringPreferencesKey("overlay_double_click_action") to "OPEN_APP")
        assertEquals(OverlayAction.TOGGLE_FULL_GAME, SettingsRepository.fromPrefs(legacy).overlayDoubleClickAction)

        val migratedPrefs = mutablePreferencesOf()
        SettingsRepository.writeTo(migratedPrefs, RecordingSettings())
        assertTrue(migratedPrefs[booleanPreferencesKey("overlay_double_click_migrated")]!!)
        migratedPrefs[stringPreferencesKey("overlay_double_click_action")] = "OPEN_APP"
        assertEquals(
            OverlayAction.OPEN_APP,
            SettingsRepository.fromPrefs(migratedPrefs).overlayDoubleClickAction,
        )
    }
}
