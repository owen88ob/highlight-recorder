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
import com.highlightrecorder.network.CommunityRepository
import com.highlightrecorder.network.SessionOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 同一源文件先检查活动任务,然后在锁内准备独立缓存并提交不可变选项。 */
object UploadScheduler {
    internal const val CACHE_TAG = "upload-cache:"
    internal suspend fun withEnqueueLock(action: () -> Unit) = enqueueMutex.withLock { action() }

    private val enqueueMutex = Mutex()

    fun workName(mediaStoreId: Long, owner: SessionOwner) = uploadWorkName(mediaStoreId, owner)

    suspend fun activeWorkName(context: Context, mediaStoreId: Long, owner: SessionOwner): String? = withContext(Dispatchers.IO) {
        val name = workName(mediaStoreId, owner)
        name.takeIf {
            WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get().any { !it.state.isFinished }
        }
    }

    suspend fun enqueue(
        context: Context,
        mediaStoreId: Long,
        source: Uri,
        snapshot: UploadTaskSnapshot,
    ): String {
        // 在第一次挂起前复制标签,之后页面编辑或调用方修改原列表都不影响任务。
        val frozen = snapshot.copy(
            options = snapshot.options.forSource(snapshot.source),
            tags = normalizeUploadTags(snapshot.tags),
        )
        return withContext(Dispatchers.IO) {
            enqueueMutex.withLock {
                val workManager = WorkManager.getInstance(context)
                val owner = frozen.owner ?: error("上传任务缺少账号归属,请重新发起")
                val repo = CommunityRepository(context)
                check(repo.matchesOwner(owner)) { "上传账号已退出或切换,请重新发起" }
                val name = workName(mediaStoreId, owner)
                // KEEP 只阻止新 WorkRequest,无法保护之前拷贝的缓存;检查必须在拷贝之前。
                if (workManager.getWorkInfosForUniqueWork(name).get().any { !it.state.isFinished }) {
                    return@withLock name
                }
                val cacheName = "${owner.userId}-${owner.generation}-$mediaStoreId-${UUID.randomUUID()}.mp4"
                val cacheFile = File(context.cacheDir, "upload-pending/$cacheName")
                cacheFile.parentFile?.mkdirs()
                var enqueued = false
                try {
                    val input = context.contentResolver.openInputStream(source)
                        ?: error("无法读取源视频,请返回视频库重试")
                    input.use { stream -> cacheFile.outputStream().use { stream.copyTo(it) } }
                    check(repo.matchesOwner(owner)) { "上传账号已退出或切换,请重新发起" }
                    val request = OneTimeWorkRequestBuilder<UploadWorker>()
                        .addTag(CACHE_TAG + cacheName)
                        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                        .setInputData(
                            Data.Builder()
                                .putString(UploadWorker.KEY_SNAPSHOT, frozen.encode())
                                .putString(UploadWorker.KEY_CACHE_FILE, cacheName)
                                .build(),
                        )
                        .build()
                    workManager.enqueueUniqueWork(name, ExistingWorkPolicy.KEEP, request).result.get()
                    enqueued = true
                    name
                } finally {
                    if (!enqueued) cacheFile.delete()
                }
            }
        }
    }

    fun observe(context: Context, workName: String) =
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkLiveData(workName)
}
