package com.highlightrecorder.capture

/**
 * 录制启动时需要告诉用户的限制，做成纯函数便于单测。
 *
 * 系统护眼会把暖色烤进采集画面，应用无权代用户关闭；开录时明确引导用户手动关闭，
 * 而不是让用户录完才发现成片偏黄。
 */
object CaptureNotices {
    fun eyeCareTintNotice(nightLightActive: Boolean): String? =
        if (nightLightActive) "系统护眼已开启，成片会偏黄；建议关闭护眼后再录" else null
}
