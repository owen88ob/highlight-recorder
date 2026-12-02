package com.highlightrecorder.ui

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings

/** 各项权限的检测与跳转。MediaProjection 属每次会话同意,不在此列。 */
object PermissionHelper {

    private const val MIUI_OP_BACKGROUND_START_ACTIVITY = 10021

    fun overlayGranted(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun notificationGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    /** 仅 API 26-28 需要写外置存储。 */
    fun storageGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT > 28 ||
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    fun micGranted(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun batteryWhitelistGranted(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java)
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /** 录制硬性前置:悬浮窗 + 通知(33+)+ 存储(26-28)。 */
    fun mandatoryGranted(context: Context): Boolean =
        overlayGranted(context) && notificationGranted(context) && storageGranted(context)

    fun overlaySettingsIntent(context: Context): Intent = Intent(
        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    )

    fun batteryWhitelistIntent(context: Context): Intent = Intent(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
        Uri.parse("package:${context.packageName}"),
    )

    fun appSettingsIntent(context: Context): Intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}"),
    )

    private fun checkMiuiOp(context: Context, op: Int): Int? = runCatching {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return null
        val method = AppOpsManager::class.java.getMethod(
            "checkOpNoThrow",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java,
        )
        method.invoke(ops, op, Process.myUid(), context.packageName) as? Int
    }.getOrNull()

    private fun miuiPermEditorIntent(context: Context): Intent = Intent("miui.intent.action.APP_PERM_EDITOR")
        .putExtra("extra_pkgname", context.packageName)

    /** 仅在 Xiaomi / HyperOS 等存在 MIUIOP(10021) 后台弹出拦截的系统上展示提示与入口。 */
    fun backgroundStartSupported(context: Context): Boolean =
        miuiPermEditorIntent(context).resolveActivity(context.packageManager) != null &&
            checkMiuiOp(context, MIUI_OP_BACKGROUND_START_ACTIVITY) != null

    fun backgroundStartGranted(context: Context): Boolean {
        if (!backgroundStartSupported(context)) return true
        return checkMiuiOp(context, MIUI_OP_BACKGROUND_START_ACTIVITY) == AppOpsManager.MODE_ALLOWED
    }

    fun backgroundStartSettingsIntent(context: Context): Intent {
        val miui = miuiPermEditorIntent(context)
        return if (miui.resolveActivity(context.packageManager) != null) miui else appSettingsIntent(context)
    }
}
