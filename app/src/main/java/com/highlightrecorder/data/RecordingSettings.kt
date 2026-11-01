package com.highlightrecorder.data

/** 录制参数,由设置页持久化(DataStore),服务启动时读取。 */
data class RecordingSettings(
    /** 回退时长(秒)。 */
    val rewindSeconds: Int = 30,
    /** 0=跟随屏幕, 720/1080=短边像素。 */
    val resolutionShortEdge: Int = 720,
    val frameRate: Int = 30,
    /** 码率 bps。 */
    val videoBitrateBps: Int = 8_000_000,
    /** "video/avc" 或 "video/hevc"。 */
    val videoMime: String = "video/avc",
    /** 音频来源。 */
    val audioSource: AudioSource = AudioSource.INTERNAL,
    val overlayAlpha: Float = 0.85f,
    val overlayScale: Float = 1.0f,
    val overlayEdgeHide: Boolean = false,
    /** 无悬浮窗模式:完全不显示悬浮球,用通知栏按钮控制录制/保存。 */
    val overlayDisabled: Boolean = false,
    /** 悬浮球中心文字,默认“存”,可自定义 */
    val overlayLabel: String = "存",
    /** 单击/双击/长按手势,见 OverlayAction */
    val overlayClickAction: OverlayAction = OverlayAction.SAVE,
    val overlayDoubleClickAction: OverlayAction = OverlayAction.OPEN_APP,
    val overlayLongPressAction: OverlayAction = OverlayAction.STOP_RECORDING,
    /** 音频相对视频的偏移(毫秒),正数表示声音延后 */
    val audioOffsetMs: Int = 0,
    /** 主题配色:highlight_red / ocean_blue / forest_green / violet / amber */
    val themeColor: String = "highlight_red",
    /** 录制范围:false=整个屏幕;true=录制单个应用(Android 14+,在系统弹窗里选)。 */
    val captureSingleApp: Boolean = false,
    /** 回收站自动清理天数。 */
    val trashAutoDeleteDays: Int = 30,
)

enum class AudioSource { INTERNAL, MIC, INTERNAL_AND_MIC, MUTE }

enum class OverlayAction(val label: String) {
    SAVE("保存回放"),
    OPEN_APP("打开软件"),
    STOP_RECORDING("停止录制"),
    START_RECORDING("开始录制"),
}

/** 该音源是否需要麦克风权限/前台服务 microphone 类型。 */
fun AudioSource.needsMic(): Boolean = this == AudioSource.MIC || this == AudioSource.INTERNAL_AND_MIC
