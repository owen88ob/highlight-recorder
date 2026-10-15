package com.highlightrecorder

import android.app.Application
import com.highlightrecorder.data.FileLogger

class HighlightApp : Application() {
    override fun onCreate() {
        super.onCreate()
        FileLogger.init(this)
        installCrashLogger()
    }

    /**
     * 全局崩溃兜底:未捕获异常先写 highlight.log(私有外部目录,adb 可拉取),
     * 再交给系统默认处理。MIUI/HyperOS 抑制应用 logcat,闪退排查只能靠它。
     */
    private fun installCrashLogger() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            FileLogger.log("Crash", "uncaught on ${thread.name}", throwable)
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }
}
