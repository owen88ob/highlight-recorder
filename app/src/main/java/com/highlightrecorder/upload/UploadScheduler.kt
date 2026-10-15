package com.highlightrecorder.upload

import android.content.Context
import android.net.Uri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 上传调度(管什么:把 MediaStore 视频拷贝到缓存 + 排队 UploadWorker)。
 * 同一本地视频用固定 workName(community-upload-{mediaStoreId})保证:
 * 重复点击只留一个任务;中断后重跑接上断点续传记录(见 OssUploader)。
 */
object UploadScheduler {

    /** 拷贝 MediaStore 内容到缓存并排队上传,返回 workName(UI 用它观察进度) */
    suspend fun enqueue(
        context: Context,
        mediaStoreId: Long,
        source: Uri,
        fileName: String,
        title: String,
        description: String,
        sizeBytes: Long,
        width: Int = 0,
        height: Int = 0,
        fps: Double = 0.0,
        coverTimeSec: Double = -1.0,
    ): String = withContext(Dispatchers.IO) {
        // OSS SDK 需要文件路径;MediaStore uri 先流式拷到缓存(断点记录也按此文件)
        val cacheFile = File(context.cacheDir, "upload-pending/$fileName").apply {
            parentFile?.mkdirs()
        }
        context.contentResolver.openInputStream(source)!!.use { input ->
            cacheFile.outputStream().use { output -> input.copyTo(output) }
        }

        val workName = "${UploadWorker.UNIQUE_PREFIX}$mediaStoreId"
        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .setInputData(
                Data.Builder()
                    .putString(UploadWorker.KEY_TITLE, title)
                    .putString(UploadWorker.KEY_DESCRIPTION, description)
                    .putString(UploadWorker.KEY_FILE_NAME, fileName)
                    .putLong(UploadWorker.KEY_SIZE, sizeBytes)
                    .putInt(UploadWorker.KEY_WIDTH, width)
                    .putInt(UploadWorker.KEY_HEIGHT, height)
                    .putDouble(UploadWorker.KEY_FPS, fps)
                    .putDouble(UploadWorker.KEY_COVER_TIME, coverTimeSec)
                    .build(),
            )
            .build()

        WorkManager.getInstance(context)
            .enqueueUniqueWork(workName, ExistingWorkPolicy.KEEP, request)
        workName
    }

    fun observe(context: Context, workName: String) =
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkLiveData(workName)
}
