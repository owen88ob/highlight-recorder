package com.highlightrecorder.data

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.media.ThumbnailUtils
import android.os.Build
import android.util.LruCache
import android.util.Size
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 视频封面：内存优先、私有磁盘缓存复用，保留本地文件/系统相册/Retriever 三级回退。
 * 原生解码无法立即中断；已开始的工作完成后缓存，未开始的排队工作允许在无人等待时取消。
 */
object VideoThumbnailLoader {
    private val loader = ThumbnailLoader()

    suspend fun loadThumbnail(context: Context, item: VideoItem): Bitmap? =
        loader.load(context.applicationContext, item)
}

internal class ThumbnailLoader(
    context: Context? = null,
    private val diskCache: ThumbnailDiskCache? = null,
    private val decoder: (Context, VideoItem) -> Bitmap? = ::fetchThumbnail,
) {
    private val appContext = context?.applicationContext
    private val cache = diskCache ?: appContext?.let {
        VideoThumbnailDiskCache(File(it.cacheDir, "video-thumbnails-v1"))
    }
    private val decodeDispatcher = Dispatchers.IO.limitedParallelism(2)
    // 磁盘封面读/写单独用 IO 并发,不占 Default 线程、也不与原生视频解码抢额度;
    // 快速滚动时多个磁盘读可并行,消除"读+解码+touch 共用全局锁"的串行瓶颈。
    private val diskDispatcher = Dispatchers.IO.limitedParallelism(4)
    private val decodeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val inFlight = HashMap<String, SharedThumbnail>()
    private val inFlightLock = Mutex()
    private val memoryCache = object : LruCache<String, Bitmap>(MEMORY_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            if (value.isRecycled) 0 else value.byteCount
    }

    private fun getOrCreateDiskCache(context: Context): ThumbnailDiskCache? {
        if (diskCache != null) return diskCache
        if (cache != null) return cache
        val dir = context.applicationContext?.cacheDir ?: return null
        return VideoThumbnailDiskCache(File(dir, "video-thumbnails-v1"))
    }

    suspend fun load(context: Context, item: VideoItem): Bitmap? {
        val activeDiskCache = getOrCreateDiskCache(context)
        val key = VideoThumbnailDiskCache.key(item)
        memoryCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }

        // 锁只保护任务表，不包含磁盘 IO 或视频解码；内存命中不切线程。
        val (shared, leader) = inFlightLock.withLock {
            memoryCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }
            val existing = inFlight[key]
            if (existing != null) {
                existing.waiters.incrementAndGet()
                return@withLock existing to false
            }
            val created = SharedThumbnail(key, AtomicInteger(1))
            created.job = decodeScope.async(start = CoroutineStart.LAZY) {
                decode(created, context, item, key, activeDiskCache)
            }
            inFlight[key] = created
            created to true
        }
        if (leader) {
            shared.job.invokeOnCompletion {
                decodeScope.launch {
                    inFlightLock.withLock {
                        if (inFlight[key] === shared) inFlight.remove(key)
                    }
                }
            }
            shared.job.start()
        }
        return try {
            shared.job.await()
        } catch (_: CancellationException) {
            // 离屏卡片无需继续等待；已开始的原生解码仍完成并保留封面。
            null
        } catch (_: Exception) {
            // 解码/缓存的任何异常都不允许冒泡成 FATAL，封面降级为占位符。
            null
        } finally {
            release(shared)
        }
    }

    private suspend fun decode(
        shared: SharedThumbnail,
        context: Context,
        item: VideoItem,
        key: String,
        activeDiskCache: ThumbnailDiskCache?,
    ): Bitmap? {
        // 如果卡片已经离屏，不能浪费并发额度去读取无人需要的磁盘封面。
        if (shared.waiters.get() == 0 &&
            shared.state.compareAndSet(State.QUEUED, State.ABANDONED)
        ) return null
        val cached = runCatching {
            withContext(diskDispatcher) { activeDiskCache?.read(key) }
        }.getOrNull()
        if (cached != null && !cached.isRecycled) {
            memoryCache.put(key, cached)
            return cached
        }
        return runCatching {
            withContext(decodeDispatcher) {
                // 有限并发本身也会挂起；排队期间被取消时无须再进入阻塞式原生解码。
                currentCoroutineContext().ensureActive()
                shared.state.set(State.RUNNING)
                val bitmap = withContext(NonCancellable) { decoder(context, item) }
                bitmap?.takeIf { !it.isRecycled }?.also { decoded ->
                    runCatching { withContext(diskDispatcher) { activeDiskCache?.write(key, decoded) } }
                }
            }
        }.getOrNull()?.takeIf { !it.isRecycled }?.also { bitmap ->
            memoryCache.put(key, bitmap)
        }
    }

    private suspend fun release(shared: SharedThumbnail) {
        val lastWaiter = shared.waiters.decrementAndGet() == 0
        if (lastWaiter && !shared.job.isCompleted &&
            shared.state.compareAndSet(State.QUEUED, State.ABANDONED)
        ) {
            shared.job.cancel()
            remove(shared)
        } else if (shared.job.isCompleted) {
            remove(shared)
        }
    }

    private suspend fun remove(shared: SharedThumbnail) {
        withContext(NonCancellable) {
            inFlightLock.withLock {
                if (inFlight[shared.key] === shared) inFlight.remove(shared.key)
            }
        }
    }

    private enum class State { QUEUED, RUNNING, ABANDONED }

    private class SharedThumbnail(val key: String, val waiters: AtomicInteger) {
        val state = AtomicReference(State.QUEUED)
        lateinit var job: Deferred<Bitmap?>
    }

    companion object {
        private const val MEMORY_CACHE_BYTES = 24 * 1024 * 1024
    }
}

private fun fetchThumbnail(context: Context, item: VideoItem): Bitmap? {
    val localPath = item.filePath ?: if (item.uri.scheme == "file") item.uri.path else null
    val localFile = if (localPath != null) File(localPath) else null

    // 私有素材不能用 ContentResolver.loadThumbnail，保留直接物理文件通路。
    if (localFile != null && localFile.isFile && localFile.length() > 0) {
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching {
                ThumbnailUtils.createVideoThumbnail(localFile, Size(320, 180), null)
            }.getOrNull()?.let { return it }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                ThumbnailUtils.createVideoThumbnail(
                    localFile.absolutePath,
                    android.provider.MediaStore.Video.Thumbnails.MINI_KIND,
                )
            }.getOrNull()?.let { return it }
        }
    }

    if (item.source != VideoItem.Source.MATERIAL && item.uri.scheme == "content" && Build.VERSION.SDK_INT >= 29) {
        runCatching {
            context.contentResolver.loadThumbnail(item.uri, Size(320, 180), null)
        }.getOrNull()?.let { return it }
    }

    return extractFrameWithRetriever(context, item, localFile)
}

private fun extractFrameWithRetriever(context: Context, item: VideoItem, localFile: File?): Bitmap? {
    val retriever = MediaMetadataRetriever()
    return try {
        if (localFile != null && localFile.isFile && localFile.length() > 0) {
            retriever.setDataSource(localFile.absolutePath)
        } else {
            val uri = if (item.source == VideoItem.Source.MATERIAL) {
                VideoRepository(context).contentUri(item)
            } else item.uri
            retriever.setDataSource(context, uri)
        }
        val frame = if (Build.VERSION.SDK_INT >= 27) {
            retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
                ?: retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST, 320, 180)
                ?: retriever.frameAtTime
        } else {
            @Suppress("DEPRECATION")
            retriever.frameAtTime
        }
        frame?.let { boundedThumbnail(it) }
    } catch (_: Throwable) {
        null
    } finally {
        runCatching { retriever.release() }
    }
}

/** OEM 解码器可能忽略尺寸参数；兜底帧也必须限制大小，避免原分辨率 Bitmap 拖慢列表。
 * 注意：严禁对 source 调用 recycle()，在现代 Android 上 Bitmap 像素由 GC 管理，主动 recycle 会导致 RenderThread 并发绘制闪退。
 */
private fun boundedThumbnail(source: Bitmap): Bitmap {
    if (source.isRecycled) return source
    val scale = minOf(1f, 320f / source.width, 180f / source.height)
    if (scale >= 1f) return source
    return runCatching {
        Bitmap.createScaledBitmap(
            source,
            (source.width * scale).toInt().coerceAtLeast(1),
            (source.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }.getOrDefault(source)
}
