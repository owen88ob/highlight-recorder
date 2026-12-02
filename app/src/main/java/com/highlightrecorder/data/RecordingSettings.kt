package com.highlightrecorder.data

/** 录制参数,由设置页持久化(DataStore),服务启动时读取。 */
data class RecordingSettings(
    /** 回退时长(秒)。 */
    val rewindSeconds: Int = 30,
    /** 0=跟随屏幕(推荐, 1:1直通无GPU缩放开销), 720/1080/1440/2160=固定短边像素。 */
    val resolutionShortEdge: Int = 0,
    val frameRate: Int = 60,
    /** 码率 bps。 */
    val videoBitrateBps: Int = 8_000_000,
    /** 上次自定义设定的码率 bps (默认 12_000_000 即 12 Mbps)。切到预设后再切回自定义时以此恢复。 */
    val customVideoBitrateBps: Int = 12_000_000,
    /** "video/avc" 或 "video/hevc"。 */
    val videoMime: String = "video/avc",
    /** 音频来源。 */
    val audioSource: AudioSource = AudioSource.INTERNAL,
    val overlayAlpha: Float = 0.80f,
    val overlayScale: Float = 1.0f,
    /** 松手后自动吸附到最近的屏幕边缘;关闭后保留自由位置。 */
    val overlayAutoSnap: Boolean = false,
    /** 保存时提供触觉反馈。 */
    val saveHaptics: Boolean = true,
    /** 保存时显示旋转环及成功短勾。 */
    val saveVisualFeedback: Boolean = true,
    /** 兼容旧设置键;当前不提供半隐藏行为。 */
    val overlayEdgeHide: Boolean = false,
    /** 无悬浮窗模式:完全不显示悬浮球,用通知栏按钮控制录制/保存。 */
    val overlayDisabled: Boolean = false,
    /** 悬浮球图标模式:true 显示相机图标,false 显示中心文字。 */
    val overlayIconMode: Boolean = false,
    /** 悬浮球中心文字,默认“存”,可自定义 */
    val overlayLabel: String = "存",
    /** 单击/双击/三击/长按手势,见 OverlayAction */
    val overlayClickAction: OverlayAction = OverlayAction.SAVE,
    val overlayDoubleClickAction: OverlayAction = OverlayAction.TOGGLE_FULL_GAME,
    val overlayTripleClickAction: OverlayAction = OverlayAction.NONE,
    val overlayLongPressAction: OverlayAction = OverlayAction.NONE,
    /** 音频相对视频的偏移(毫秒),正数表示声音延后 */
    val audioOffsetMs: Int = 0,
    /** 主题模式:system=跟随系统 / dark=深色 / light=浅色 */
    val themeMode: String = ThemeMode.SYSTEM.value,
    /** 强调色配色:highlight_red / ocean_blue / forest_green / violet / amber */
    val themeColor: String = "highlight_red",
    /** 录制范围:false=整个屏幕;true=录制单个应用(Android 14+,在系统弹窗里选)。 */
    val captureSingleApp: Boolean = false,
    /** 保存位置：素材箱=私有持久目录，导出时才进相册。 */
    val saveDestination: SaveDestination = SaveDestination.MATERIAL_BOX,
    /** 回收站自动清理天数。 */
    val trashAutoDeleteDays: Int = 30,
    /** 素材箱未导出素材自动清理天数(0=不自动清理)。 */
    val materialAutoDeleteDays: Int = 30,
    /** 结束整局录制时弹窗询问是否保存(支持舍弃/仅保存/保存并回软件)。 */
    val confirmSaveFullGame: Boolean = true,
    /** 素材库大图网格视图持久偏好(true=大图网格, false=紧凑列表)。 */
    val libraryLargeView: Boolean = false,
    /** 诊断:强制直连编码器(禁用 GPU 纹理桥),用于定位整屏全黑根因。默认 false。 */
    val forceDirectCapture: Boolean = false,
)

enum class AudioSource { INTERNAL, MIC, INTERNAL_AND_MIC, MUTE }

enum class SaveDestination { ALBUM, MATERIAL_BOX }

/** 画质档位预设:打包分辨率、帧率与码率,兼顾防发热与画质。 */
enum class QualityPreset(
    val label: String,
    val description: String,
    val resolution: Int,
    val fps: Int,
    val bitrateBps: Int,
) {
    FLUENT("流畅", "跟随屏幕 · 30fps · 4Mbps", 0, 30, 4_000_000),
    BALANCED("均衡", "跟随屏幕 · 60fps · 8Mbps", 0, 60, 8_000_000),
    HIGH("高清", "跟随屏幕 · 60fps · 12Mbps", 0, 60, 12_000_000),
    EXTREME("极致", "跟随屏幕 · 60fps · 16Mbps", 0, 60, 16_000_000),
    CUSTOM("自定义", "自由设定", 0, 0, 0);

    companion object {
        fun match(resolution: Int, fps: Int, bitrateBps: Int): QualityPreset =
            entries.firstOrNull {
                it != CUSTOM && it.resolution == resolution && it.fps == fps && it.bitrateBps == bitrateBps
            } ?: CUSTOM
    }
}

/** 外观主题模式:跟随系统 / 固定深色 / 固定浅色。 */
enum class ThemeMode(val value: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    DARK("dark", "深色"),
    LIGHT("light", "浅色"),
    ;

    companion object {
        fun from(value: String?): ThemeMode =
            entries.firstOrNull { it.value == value } ?: SYSTEM
    }
}

enum class OverlayAction(val label: String) {
    NONE("无操作"),
    SAVE("保存回放"),
    OPEN_APP("打开软件"),
    TOGGLE_FULL_GAME("整局录制开关"),
    STOP_RECORDING("停止录制"),
}

/** 该音源是否需要麦克风权限/前台服务 microphone 类型。 */
fun AudioSource.needsMic(): Boolean = this == AudioSource.MIC || this == AudioSource.INTERNAL_AND_MIC
