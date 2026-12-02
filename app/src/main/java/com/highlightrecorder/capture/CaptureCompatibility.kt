package com.highlightrecorder.capture

import android.annotation.SuppressLint

/** 需要 GPU 纹理中转的 ROM/硬件组合；与 MediaCodec 色彩空间声明分开判断。 */
object CaptureCompatibility {
    fun shouldUseHyperOsTextureBridge(
        manufacturer: String?,
        brand: String?,
        enableHwcVds: String?,
        forceHwcVirtualDisplay: String?,
    ): Boolean {
        val isXiaomi = manufacturer.equals("Xiaomi", ignoreCase = true) ||
            brand.equals("Xiaomi", ignoreCase = true) ||
            brand.equals("Redmi", ignoreCase = true) ||
            brand.equals("POCO", ignoreCase = true)
        return isXiaomi &&
            enableHwcVds?.trim() == "1" &&
            forceHwcVirtualDisplay?.trim().equals("true", ignoreCase = true)
    }
}

/** 非公开系统属性只读查询；失败返回空串，不因此改变采集行为。 */
object SystemPropertiesCompat {
    @SuppressLint("PrivateApi")
    fun get(key: String): String = runCatching {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
            .invoke(null, key) as? String ?: ""
    }.getOrDefault("")
}
