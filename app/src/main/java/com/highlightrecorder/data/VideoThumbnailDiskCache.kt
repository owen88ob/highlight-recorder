package com.highlightrecorder.data

import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * 应用私有封面磁盘缓存。只管理 cacheDir 内以 thumbnail- 开头的生成图片，绝不触碰视频。
 * 写入先落临时文件再原子替换；淘汰按最后访问时间执行，可被系统随时清空。
 */
internal interface ThumbnailDiskCache {
    fun read(key: String): Bitmap?
    fun write(key: String, bitmap: Bitmap)
}

internal class VideoThumbnailDiskCache(
    private val directory: File,
    private val maxBytes: Long = 16L * 1024L * 1024L,
    private val clock: () -> Long = System::currentTimeMillis,
    private val bitmapDecoder: (String) -> Bitmap? = android.graphics.BitmapFactory::decodeFile,
) : ThumbnailDiskCache {
    private val lock = writeLock
    private var index: LinkedHashMap<String, Entry>? = null
    private var totalBytes = 0L

    override fun read(key: String): Bitmap? {
        // 锁只保护索引与文件存在性判断;BitmapFactory 解码移出全局锁,
        // 避免快速滚动时多个磁盘读/写互相串行(解码期间允许并发淘汰/替换,读到的旧/新文件均为完整 webp)。
        val file = synchronized(lock) {
            ensureIndex()
            fileFor(key).takeIf { it.isFile }
        } ?: return null
        val decoded = runCatching { bitmapDecoder(file.absolutePath) }.getOrNull()
        if (decoded == null) {
            // 损坏或写入中断的封面允许下次重新解码，不能成为永久空封面。
            synchronized(lock) {
                val length = file.length()
                if (file.delete()) removeEntry(file.name, length)
            }
            return null
        }
        val now = clock()
        file.setLastModified(now)
        synchronized(lock) { touch(file.name, file.length(), now) }
        return decoded
    }

    override fun write(key: String, bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        val format = if (android.os.Build.VERSION.SDK_INT >= 30) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        val bytes = runCatching {
            if (bitmap.isRecycled) return
            java.io.ByteArrayOutputStream().use { output ->
                if (!bitmap.compress(format, 82, output)) return
                output.toByteArray()
            }
        }.getOrNull() ?: return
        writeBytes(key, bytes)
    }

    internal fun writeBytes(key: String, bytes: ByteArray) {
        synchronized(lock) {
            ensureIndex()
            if (bytes.size > maxBytes) return
            if (!directory.isDirectory && !directory.mkdirs()) return
            val target = fileFor(key)
            val staging = File(directory, ".${target.name}.${Thread.currentThread().id}.tmp")
            try {
                val stream = FileOutputStream(staging)
                stream.buffered().use { output ->
                    output.write(bytes)
                    output.flush()
                    stream.fd.sync()
                }
                runCatching {
                    Files.move(
                        staging.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                }.recoverCatching {
                    // 文件系统不支持 ATOMIC_MOVE 时，同文件系统替换仍不暴露半截图片。
                    Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }.getOrElse { return }
                target.setLastModified(clock())
                val previousLength = index?.remove(target.name)?.length ?: 0L
                totalBytes = (totalBytes - previousLength + target.length()).coerceAtLeast(0L)
                touch(target.name, target.length(), clock())
                prune()
            } catch (_: Throwable) {
                // 缓存失败不影响正常视频解码；临时文件限制在本缓存目录内。
            } finally {
                if (staging.exists()) staging.delete()
            }
        }
    }

    private fun ensureIndex() {
        if (index != null) return
        var total = 0L
        val entries = directory.listFiles { file ->
            file.isFile && file.name.startsWith(FILE_PREFIX) && file.name.endsWith(FILE_SUFFIX)
        }?.sortedBy { it.lastModified() }?.associateTo(LinkedHashMap()) { file ->
            total += file.length()
            file.name to Entry(file.length(), file.lastModified())
        } ?: LinkedHashMap()
        index = entries
        totalBytes = total
    }

    private fun touch(name: String, length: Long, now: Long) {
        val entries = index ?: return
        entries.remove(name)
        entries[name] = Entry(length, now)
    }

    private fun removeEntry(name: String, length: Long) {
        index?.remove(name)
        totalBytes = (totalBytes - length).coerceAtLeast(0L)
    }

    /** 目录索引复用同一把锁，任何写入后都保证总容量不越界。 */
    private fun prune() {
        val entries = index ?: return
        val iterator = entries.entries.iterator()
        while (totalBytes > maxBytes && iterator.hasNext()) {
            val entry = iterator.next()
            val file = File(directory, entry.key)
            val length = file.length()
            if (!file.exists() || file.delete()) {
                iterator.remove()
                totalBytes = (totalBytes - length).coerceAtLeast(0L)
            }
        }
    }

    private data class Entry(val length: Long, val lastAccessMs: Long)

    private fun fileFor(key: String): File = File(directory, "$FILE_PREFIX${sha256(key)}$FILE_SUFFIX")

    companion object {
        internal val writeLock = Any()
        private const val FILE_PREFIX = "thumbnail-"
        private const val FILE_SUFFIX = ".webp"

        fun key(item: VideoItem): String = listOf(
            item.source.name,
            item.sourceKey,
            item.uri.toString(),
            item.name,
            item.sizeBytes.toString(),
            item.durationMs.toString(),
            item.dateAddedSec.toString(),
            item.filePath.orEmpty(),
        ).joinToString("\u001f")
    }
}

private val HEX_DIGITS = "0123456789abcdef".toCharArray()

/** 输出与逐字节 "%02x" 格式化完全一致,但省去滚动加载封面时每字节一次的 Formatter 分配。 */
private fun sha256(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    val hex = CharArray(digest.size * 2)
    for (i in digest.indices) {
        val b = digest[i].toInt() and 0xFF
        hex[i * 2] = HEX_DIGITS[b ushr 4]
        hex[i * 2 + 1] = HEX_DIGITS[b and 0x0F]
    }
    return String(hex)
}
