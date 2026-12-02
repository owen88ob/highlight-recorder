package com.highlightrecorder

import android.app.Application
import com.highlightrecorder.data.FileLogger

class HighlightApp : Application() {
    override fun onCreate() {
        super.onCreate()
        FileLogger.init(this)
        runCatching { com.highlightrecorder.data.MaterialStore.get(this) }
            .onFailure { FileLogger.log("MaterialStore", "startup recovery requires attention", it) }
        Thread {
            val repository = com.highlightrecorder.data.FullGameRepository(this)
            runCatching { repository.cleanupDiscarded() }
            repository.recoverable(includePendingConfirmation = false).forEach { record ->
                runCatching {
                    kotlinx.coroutines.runBlocking { repository.publish(record) }
                }.onFailure {
                    FileLogger.log("HighlightApp", "startup recovery failed for session ${record.id}", it)
                }
            }
            // 旧版本的“双击=打开软件”默认值需要落盘迁移为保存，避免每次启动重复换算。
            runCatching {
                kotlinx.coroutines.runBlocking {
                    com.highlightrecorder.data.SettingsRepository(this@HighlightApp).migrateLegacyDefaults()
                }
            }.onFailure {
                FileLogger.log("Settings", "double-click migration write failed", it)
            }
        }.start()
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
