package com.highlightrecorder.upload

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.highlightrecorder.network.ApiResult
import com.highlightrecorder.network.CommunityRepository
import com.highlightrecorder.network.TicketReq
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 上传任务(WorkManager;docs/03 上传全流程的 App 侧执行体)。
 *
 * 为什么选 WorkManager 而不是前台服务:
 * 上传是"可推迟、可重试"的离线任务,WorkManager 自带网络约束、进程死亡恢复、
 * 指数退避重试;前台服务适合"用户实时感知、不可中断"的录制,语义不符。
 * 上传中的进度用通知承载(用户可见),UI 经 WorkInfo 观察。
 *
 * 步骤(docs/03 §0 总览):拷贝到缓存 → 申请票据 → OSS 断点直传 → 轮询转码/审核状态。
 * 状态轮询终态:published / moderating(审核中,过审自动发布)/ failed / rejected。
 */
class UploadWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    companion object {
        const val KEY_TITLE = "title"
        const val KEY_DESCRIPTION = "description"
        const val KEY_FILE_NAME = "fileName"
        const val KEY_SIZE = "sizeBytes"
        const val KEY_WIDTH = "width"
        const val KEY_HEIGHT = "height"
        const val KEY_FPS = "fps"
        const val KEY_COVER_TIME = "coverTimeSec" // Double;-1 = 不提交(服务端默认 1s)

        const val PROGRESS_PERCENT = "percent"
        const val PROGRESS_STAGE = "stage"
        const val OUT_VIDEO_ID = "videoId"
        const val OUT_STATUS = "status"
        const val OUT_MESSAGE = "message"

        const val UNIQUE_PREFIX = "community-upload-"
        private const val NOTIFY_CHANNEL = "community_upload"
        private const val NOTIFY_ID = 42
        /** 状态轮询:3s 起步指数退避,封顶 30s,最多 ~10 分钟 */
        private const val POLL_MAX_ELAPSED_MS = 10 * 60 * 1000L
    }

    private val repo = CommunityRepository(applicationContext)
    private val uploader = OssUploader(applicationContext)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val title = inputData.getString(KEY_TITLE) ?: return@withContext failure("缺少标题")
        val description = inputData.getString(KEY_DESCRIPTION).orEmpty()
        val fileName = inputData.getString(KEY_FILE_NAME) ?: "highlight.mp4"
        val cacheFile = File(applicationContext.cacheDir, "upload-pending/$fileName")

        try {
            stage("申请上传票据", 0)
            if (!cacheFile.exists()) return@withContext failure("待上传文件不存在,请重新发起")

            // 1) 票据(docs/03 §2.1;签名+JWT 由网络层自动处理)
            val ticket = when (val r = repo.createTicket(
                TicketReq(
                    title = title,
                    description = description.ifBlank { null },
                    width = inputData.getInt(KEY_WIDTH, 0).takeIf { it > 0 },
                    height = inputData.getInt(KEY_HEIGHT, 0).takeIf { it > 0 },
                    fps = inputData.getDouble(KEY_FPS, 0.0).takeIf { it > 0 },
                    sizeBytes = inputData.getLong(KEY_SIZE, 0L).takeIf { it > 0 },
                ),
            )) {
                is ApiResult.Ok -> r.value
                is ApiResult.Err -> return@withContext retryOrFail(r.message)
            }
            ticket.hint?.let { stage(it, 0) }

            // 2) OSS 分片直传(断点续传;回调参数由票据与 docs/03 §2.2 决定)
            val userId = ticket.objectKey.split('/').getOrNull(1)?.toIntOrNull() ?: 0
            uploader.upload(ticket, cacheFile, userId) { uploaded, total ->
                // 进度回调在 SDK 的工作线程,非挂起环境:runBlocking 桥接(worker IO 线程,代价可忽略)
                val percent = if (total > 0) (uploaded * 100 / total).toInt() else 0
                kotlinx.coroutines.runBlocking { stage("上传中 $percent%", percent) }
            }

            // 3) 可选:封面时间点(docs/03 §2.5;用户在上传页选过才提交)
            val coverTime = inputData.getDouble(KEY_COVER_TIME, -1.0)
            if (coverTime >= 0) {
                stage("提交封面", 100)
                when (val r = repo.updateCover(ticket.videoId, coverTime)) {
                    is ApiResult.Ok -> Unit
                    is ApiResult.Err -> FileLogger.log("上传", "封面提交失败:${r.message}(不阻断)")
                }
            }

            // 4) 轮询转码/审核状态(docs/03 §2.3;指数退避)
            stage("转码处理中", 100)
            val finalStatus = pollStatus(ticket.videoId)

            cacheFile.delete() // 上传成功后清缓存副本
            val message = when (finalStatus) {
                "published" -> "已发布,去分享吧"
                "moderating" -> "已提交审核,过审自动发布"
                "pending_review" -> "审核排队中,过审自动发布"
                "failed" -> "转码失败,请重试上传"
                "rejected" -> "审核未通过,详情见社区站内信"
                else -> "已上传,处理中"
            }
            notifyDone(title, message)
            Result.success(
                Data.Builder()
                    .putInt(OUT_VIDEO_ID, ticket.videoId)
                    .putString(OUT_STATUS, finalStatus)
                    .putString(OUT_MESSAGE, message)
                    .build(),
            )
        } catch (e: Exception) {
            FileLogger.log("上传", "上传异常:${e.message}")
            retryOrFail(e.message ?: "上传失败")
        }
    }

    /** 状态轮询:3s → ×1.5 封顶 30s;终态即停;超时按"处理中"收尾(不丢任务) */
    private suspend fun pollStatus(videoId: Int): String {
        var delayMs = 3000L
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < POLL_MAX_ELAPSED_MS) {
            delay(delayMs)
            when (val r = repo.videoStatus(videoId)) {
                is ApiResult.Ok -> {
                    val s = r.value.status
                    if (s in setOf("published", "moderating", "pending_review", "failed", "rejected")) {
                        return s
                    }
                }
                is ApiResult.Err -> {
                    // 轮询失败(网络抖动/401 刷新失败)继续等,下一轮再试
                    FileLogger.log("上传", "状态轮询失败:${r.message}")
                }
            }
            delayMs = (delayMs * 3 / 2).coerceAtMost(30_000L)
        }
        return "processing"
    }

    /** 可重试错误(网络类)交 WorkManager 退避;业务错误(限流/鉴权)直接失败 */
    private fun retryOrFail(message: String): Result {
        val transient = message.contains("网络") || message.contains("超时") || message.contains("稍后")
        return if (transient && runAttemptCount < 5) Result.retry() else failure(message)
    }

    private fun failure(message: String): Result =
        Result.failure(Data.Builder().putString(OUT_MESSAGE, message).build())

    private suspend fun stage(text: String, percent: Int) {
        setProgress(
            Data.Builder()
                .putString(PROGRESS_STAGE, text)
                .putInt(PROGRESS_PERCENT, percent)
                .build(),
        )
        notifyProgress(text, percent)
    }

    private fun notificationManager(): NotificationManager =
        applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun ensureChannel() {
        notificationManager().createNotificationChannel(
            NotificationChannel(NOTIFY_CHANNEL, "社区上传", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun notifyProgress(text: String, percent: Int) {
        ensureChannel()
        val n = NotificationCompat.Builder(applicationContext, NOTIFY_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("上传到社区")
            .setContentText(text)
            .setProgress(100, percent, percent <= 0)
            .setOngoing(true)
            .build()
        runCatching { notificationManager().notify(NOTIFY_ID, n) }
    }

    private fun notifyDone(title: String, message: String) {
        ensureChannel()
        val n = NotificationCompat.Builder(applicationContext, NOTIFY_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(message)
            .setAutoCancel(true)
            .build()
        runCatching { notificationManager().notify(NOTIFY_ID + 1, n) }
    }
}

/** Worker 内日志(复用 data 层的 FileLogger,不引新依赖) */
private typealias FileLogger = com.highlightrecorder.data.FileLogger
