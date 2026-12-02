package com.highlightrecorder.upload

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.highlightrecorder.network.ApiResult
import com.highlightrecorder.network.CommunityRepository
import com.highlightrecorder.network.SessionOwner
import com.highlightrecorder.network.TicketRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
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
        const val KEY_SNAPSHOT = "uploadSnapshot"
        const val KEY_CACHE_FILE = "cacheFile"
        const val KEY_MAX_SHORT_SIDE = "maxShortSide"
        const val KEY_MAX_FPS = "maxFps"
        const val KEY_WATERMARK = "watermarkEnabled"
        const val KEY_TITLE = "title"
        const val KEY_DESCRIPTION = "description"
        const val KEY_TAGS = "tags"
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
        private val ticketJson = Json { ignoreUnknownKeys = true }
    }

    private val repo = CommunityRepository(applicationContext)
    private val uploader = OssUploader(applicationContext)

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val snapshot = try {
            inputData.getString(KEY_SNAPSHOT)?.let { UploadTaskSnapshot.decode(it) } ?: UploadTaskSnapshot(
                title = inputData.getString(KEY_TITLE) ?: return@withContext failure("缺少标题"),
                description = inputData.getString(KEY_DESCRIPTION).orEmpty(),
                fileName = inputData.getString(KEY_FILE_NAME) ?: "highlight.mp4",
                sizeBytes = inputData.getLong(KEY_SIZE, 0L),
                source = SourceVideoMetadata(
                    width = inputData.getInt(KEY_WIDTH, 0).takeIf { it > 0 },
                    height = inputData.getInt(KEY_HEIGHT, 0).takeIf { it > 0 },
                    fps = inputData.getDouble(KEY_FPS, 0.0).takeIf { it > 0 },
                ),
                options = UploadOptions(
                    maxShortSide = inputData.getInt(KEY_MAX_SHORT_SIDE, 0).takeIf { it > 0 },
                    maxFps = inputData.getInt(KEY_MAX_FPS, 0).takeIf { it > 0 },
                    watermarkEnabled = inputData.getBoolean(KEY_WATERMARK, true),
                ),
                coverTimeSec = inputData.getDouble(KEY_COVER_TIME, -1.0),
                tags = inputData.getStringArray(KEY_TAGS)?.toList().orEmpty(),
            )
        } catch (_: Exception) {
            return@withContext failure("上传选项损坏,请重新发起")
        }
        val owner = snapshot.owner ?: return@withContext failure("旧上传任务缺少账号归属,请重新发起上传")
        val title = snapshot.title
        // 缺少冻结归属的旧任务安全失败,不根据当前账号猜测归属。
        val cacheName = inputData.getString(KEY_CACHE_FILE) ?: snapshot.fileName
        val cacheFile = File(applicationContext.cacheDir, "upload-pending/$cacheName")
        val ticketFile = File(applicationContext.cacheDir, "upload-pending/$cacheName.ticket.json")
        if (!repo.matchesOwner(owner)) {
            cacheFile.delete()
            ticketFile.delete()
            return@withContext failure("上传账号已退出或切换,请重新发起上传")
        }

        try {
            if (!cacheFile.exists()) return@withContext failure("待上传文件不存在,请重新发起")

            // 1) App 端转码(多档+烧水印)。失败则回退"原片+服务端转码",保证可上传。
            stage("转码中", 0)
            val tiers = runCatching { prepareTranscode(cacheFile, snapshot, cacheName) }
                .getOrElse {
                    FileLogger.log("上传", "App转码失败,回退服务端转码:${it.message}")
                    emptyList()
                }
            val appTranscoded = tiers.isNotEmpty()

            // 2) 票据(docs/03 §2.1)。落盘复用同一 videoId,防重试重复建单。
            stage("申请上传票据", 0)
            val persisted = runCatching {
                if (ticketFile.exists()) ticketJson.decodeFromString<TicketRes>(ticketFile.readText()) else null
            }.getOrNull()
            val ticket: TicketRes = if (persisted != null) {
                val exp = runCatching { java.time.Instant.parse(persisted.credentials.expiration) }.getOrNull()
                if (exp != null && exp.isAfter(java.time.Instant.now().plusSeconds(60))) {
                    persisted
                } else {
                    ticketFile.delete()
                    return@withContext failure("上传票据已过期,请重新发起上传")
                }
            } else {
                when (val r = repo.createTicket(snapshot.toTicket().copy(appTranscoded = appTranscoded), owner)) {
                    is ApiResult.Ok -> r.value.also {
                        runCatching { ticketFile.writeText(ticketJson.encodeToString(TicketRes.serializer(), it)) }
                    }
                    is ApiResult.Err -> return@withContext retryOrFail(r.message, r.status)
                }
            }
            ticket.hint?.let { stage(it, 0) }

            // 3) OSS 直传。appTranscoded:各档+manifest 不带回调,orig 作为 source.mp4 带回调;
            //    否则原片带回调(服务端转码)。
            if (!repo.matchesOwner(owner)) throw UploadOwnerChanged()
            val userId = ticket.objectKey.split('/').getOrNull(1)?.toIntOrNull()
            if (userId != owner.userId) return@withContext failure("上传票据归属异常,请重新发起")
            val prefix = "source/$userId/${ticket.videoId}/"
            val progress = { uploaded: Long, total: Long ->
                val percent = if (total > 0) (uploaded * 100 / total).toInt() else 0
                kotlinx.coroutines.runBlocking { stage("上传中 $percent%", percent) }
            }
            if (appTranscoded) {
                val manifest = writeManifest(prefix, tiers)
                for (r in tiers) {
                    if (r.label == "orig") continue
                    uploader.upload(ticket, r.file, userId, objectKey = "${prefix}media/${r.label}.mp4", withCallback = false, onProgress = progress)
                }
                uploader.upload(ticket, manifest, userId, objectKey = "${prefix}manifest.json", withCallback = false, onProgress = progress)
                manifest.delete()
                val orig = tiers.first { it.label == "orig" }
                uploader.upload(ticket, orig.file, userId, objectKey = ticket.objectKey, withCallback = true, onProgress = progress)
            } else {
                uploader.upload(ticket, cacheFile, userId, onProgress = progress)
            }
            tiers.forEach { it.file.delete() }

            // 3) 可选:封面时间点(docs/03 §2.5;用户在上传页选过才提交)
            if (!repo.matchesOwner(owner)) throw UploadOwnerChanged()
            val coverTime = snapshot.coverTimeSec
            if (coverTime >= 0) {
                stage("提交封面", 100)
                when (val r = repo.updateCover(ticket.videoId, coverTime, owner)) {
                    is ApiResult.Ok -> Unit
                    is ApiResult.Err -> FileLogger.log("上传", "封面提交失败:${r.message}(不阻断)")
                }
            }

            // 4) 轮询转码/审核状态(docs/03 §2.3;指数退避)
            stage("转码处理中", 100)
            val finalStatus = pollStatus(ticket.videoId, owner)

            cacheFile.delete() // 上传成功后清缓存副本
            ticketFile.delete() // 清票据,避免残留影响下次上传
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
        } catch (_: UploadOwnerChanged) {
            cacheFile.delete()
            ticketFile.delete()
            failure("上传账号已退出或切换,请重新发起上传")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.log("上传", "上传异常:${e.message}")
            retryOrFail(e.message ?: "上传失败")
        }
    }

    /** 状态轮询:3s → ×1.5 封顶 30s;终态即停;超时按"处理中"收尾(不丢任务) */
    private class UploadOwnerChanged : Exception()

    /** App 端多档转码+烧水印;源尺寸未知时返回空(回退服务端)。 */
    private suspend fun prepareTranscode(
        cacheFile: File,
        snapshot: UploadTaskSnapshot,
        cacheName: String,
    ): List<TranscodeEngine.TierResult> {
        val meta = if ((snapshot.source.width ?: 0) > 0 && (snapshot.source.height ?: 0) > 0) {
            snapshot.source
        } else {
            readSourceVideoMetadata(applicationContext, Uri.fromFile(cacheFile))
        }
        val w = meta.width ?: return emptyList()
        val h = meta.height ?: return emptyList()
        if (w <= 0 || h <= 0) return emptyList()
        val fps = meta.validFps ?: 30.0
        val username = runCatching { repo.account.first().username }.getOrNull().orEmpty()
        val watermark = if (snapshot.options.watermarkEnabled) WatermarkOverlay.create(username) else null
        val bitrate = sourceBitrate(cacheFile)
        val engine = TranscodeEngine(applicationContext)
        val tiers = TranscodeLadder.decideRenditions(w, h, snapshot.options.maxShortSide, snapshot.options.maxFps)
        val out = mutableListOf<TranscodeEngine.TierResult>()
        for (tier in tiers) {
            val file = File(applicationContext.cacheDir, "upload-pending/$cacheName.${tier.label}.mp4")
            out.add(
                engine.transcodeTier(cacheFile, tier, w, h, fps, bitrate, watermark, file) { p ->
                    kotlinx.coroutines.runBlocking { stage("转码 ${tier.label} ${(p * 100).toInt()}%", (p * 100).toInt()) }
                },
            )
        }
        return out
    }

    private fun writeManifest(prefix: String, tiers: List<TranscodeEngine.TierResult>): File {
        val arr = JSONArray()
        for (r in tiers) {
            val key = if (r.label == "orig") "${prefix}source.mp4" else "${prefix}media/${r.label}.mp4"
            arr.put(
                JSONObject()
                    .put("label", r.label)
                    .put("key", key)
                    .put("width", r.width)
                    .put("height", r.height)
                    .put("sizeBytes", r.sizeBytes),
            )
        }
        val file = File(applicationContext.cacheDir, "upload-pending/manifest-${System.nanoTime()}.json")
        file.writeText(arr.toString())
        return file
    }

    private fun sourceBitrate(file: File): Long {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(file.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { r.release() }
        }
    }

    private suspend fun pollStatus(videoId: Int, owner: SessionOwner): String {
        var delayMs = 3000L
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < POLL_MAX_ELAPSED_MS) {
            delay(delayMs)
            if (!repo.matchesOwner(owner)) throw UploadOwnerChanged()
            when (val r = repo.videoStatus(videoId, owner)) {
                is ApiResult.Ok -> {
                    val ready = r.value.renditions.filter { it.status == "ready" }.map { it.label }.toSet()
                    // 只有全档就绪后的审核/发布才是终态；首档 ready 不算完成(判定见 UploadStatus)。
                    uploadTerminalStatus(r.value.status, r.value.expectedLabels, ready)?.let { return it }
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

    /** 按 HTTP/网络类型分类重试；409/429 等业务错误不重试，避免重复建单(判定见 UploadStatus)。 */
    private fun retryOrFail(message: String, status: Int? = null): Result =
        if (isTransientUploadStatus(status) && runAttemptCount < 5) Result.retry() else failure(message)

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
