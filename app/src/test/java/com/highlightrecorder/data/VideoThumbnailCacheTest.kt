package com.highlightrecorder.data

import android.graphics.Bitmap
import android.net.Uri
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@Config(sdk = [35])
class VideoThumbnailCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    private val context get() = RuntimeEnvironment.getApplication()
    private val item = VideoItem(
        id = -42L,
        uri = Uri.parse("file:///private/material.mp4"),
        name = "material.mp4",
        durationMs = 12_345L,
        sizeBytes = 1_024L,
        dateAddedSec = 1_700_000_000L,
        filePath = "/private/material.mp4",
        sourceKey = "6da32e0c-0bb5-4c45-a44a-a906f4707347",
        source = VideoItem.Source.MATERIAL,
    )

    @Test
    fun cacheKeyChangesWithIdentityAndMetadata() {
        val original = VideoThumbnailDiskCache.key(item)
        assertEquals(original, VideoThumbnailDiskCache.key(item.copy()))
        assertNotEquals(original, VideoThumbnailDiskCache.key(item.copy(sourceKey = "other")))
        assertNotEquals(original, VideoThumbnailDiskCache.key(item.copy(sizeBytes = 2_048L)))
        assertNotEquals(original, VideoThumbnailDiskCache.key(item.copy(uri = Uri.parse("content://media/42"))))
    }

    @Test
    fun diskCacheRoundTripAndCorruptFileRecovery() {
        val directory = temporary.newFolder("thumbnail-cache")
        val expected = ByteArray(32) { it.toByte() }
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        // Robolectric 会为任意文件构造模拟 Bitmap，故在解码边界注入真实“有效字节”判定。
        val cache = VideoThumbnailDiskCache(directory, bitmapDecoder = { path ->
            if (File(path).readBytes().contentEquals(expected)) bitmap else null
        })
        cache.writeBytes("cover", expected)
        assertSame(bitmap, cache.read("cover"))

        val target = directory.listFiles().orEmpty().single { it.name.startsWith("thumbnail-") }
        target.writeBytes(byteArrayOf(0, 1, 2, 3))
        assertNull(cache.read("cover"))
        assertFalse(target.exists())
    }

    @Test
    fun diskCacheEvictionOnlyTouchesGeneratedCovers() {
        val directory = temporary.newFolder("thumbnail-eviction")
        val unrelated = File(directory, "user-video.mp4").apply { writeBytes(ByteArray(32) { 7 }) }
        var now = 1_000L
        val cache = VideoThumbnailDiskCache(directory, maxBytes = 100L, clock = { now })
        cache.writeBytes("old", ByteArray(60) { 1 })
        now += 1_000L
        cache.writeBytes("new", ByteArray(60) { 2 })

        assertNull(cache.read("old"))
        val files = directory.listFiles().orEmpty().filter { it.name.startsWith("thumbnail-") }
        assertEquals(1, files.size)
        assertEquals(60L, files.single().length())
        assertEquals(32L, unrelated.length())
        assertTrue(directory.listFiles().orEmpty().none { it.extension == "tmp" })
    }

    @Test
    fun replacementPublishesCompleteBytesAndLeavesNoTemporaryFile() {
        val directory = temporary.newFolder("thumbnail-atomic")
        val cache = VideoThumbnailDiskCache(directory)
        val expected = ByteArray(32) { it.toByte() }
        cache.writeBytes("replace", ByteArray(8) { 0 })
        cache.writeBytes("replace", expected)
        val target = directory.listFiles().orEmpty().single { it.name.startsWith("thumbnail-") }
        assertTrue(expected.contentEquals(target.readBytes()))
        assertTrue(directory.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
    }

    @Test
    fun memoryCacheAvoidsDecoderAndDisk() = runTest {
        val calls = AtomicInteger()
        val cache = CountingCache(temporary.newFolder("memory"))
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        val loader = ThumbnailLoader(context, cache) { _, _ ->
            calls.incrementAndGet()
            bitmap
        }
        assertSame(bitmap, loader.load(context, item))
        assertSame(bitmap, loader.load(context, item))
        assertEquals(1, calls.get())
        assertEquals(1, cache.writes.get())
        assertEquals(1, cache.reads.get())
    }

    @Test
    fun diskCacheIsUsedByNewLoader() = runTest {
        val cache = VideoThumbnailDiskCache(temporary.newFolder("disk-reuse"))
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        cache.write(VideoThumbnailDiskCache.key(item), bitmap)
        val calls = AtomicInteger()
        val loader = ThumbnailLoader(context, cache) { _, _ ->
            calls.incrementAndGet()
            null
        }
        assertNotNull(loader.load(context, item))
        assertEquals(0, calls.get())
    }

    @Test
    fun concurrentRequestsShareOneDecode() = runTest {
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        val loader = ThumbnailLoader(context) { _, _ ->
            calls.incrementAndGet()
            started.complete(Unit)
            runBlocking { finish.await() }
            bitmap
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { loader.load(context, item) }
        started.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { loader.load(context, item) }
        finish.complete(Unit)
        runCurrent()
        assertSame(bitmap, first.await())
        assertSame(bitmap, second.await())
        assertEquals(1, calls.get())
    }

    @Test
    fun oneCancelledWaiterDoesNotCancelSharedDecode() = runTest {
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        val loader = ThumbnailLoader(context) { _, _ ->
            calls.incrementAndGet()
            started.complete(Unit)
            runBlocking { finish.await() }
            bitmap
        }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { loader.load(context, item) }
        started.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { loader.load(context, item) }
        first.cancelAndJoin()
        finish.complete(Unit)
        runCurrent()
        assertSame(bitmap, second.await())
        assertEquals(1, calls.get())
    }

    @Test
    fun cancelledOnlyWaiterFinishesStartedDecodeAndCaches() = runTest {
        val calls = AtomicInteger()
        val firstStarted = CompletableDeferred<Unit>()
        val firstFinish = CompletableDeferred<Unit>()
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        val loader = ThumbnailLoader(context) { _, _ ->
            if (calls.incrementAndGet() == 1) {
                firstStarted.complete(Unit)
                runBlocking { firstFinish.await() }
                bitmap
            } else bitmap
        }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { loader.load(context, item) }
        firstStarted.await()
        first.cancelAndJoin()

        // 原生解码已开始时不可中断，新等待者复用它，离屏调用则不等待结果。
        val second = async(start = CoroutineStart.UNDISPATCHED) { loader.load(context, item) }
        firstFinish.complete(Unit)
        runCurrent()
        assertSame(bitmap, second.await())
        assertEquals(1, calls.get())
    }

    @Test
    fun soleWaiterCancellationKeepsAlreadyStartedResult() = runTest {
        val cache = CountingCache(temporary.newFolder("cancel-cache"))
        val calls = AtomicInteger()
        val bitmap = Bitmap.createBitmap(32, 18, Bitmap.Config.ARGB_8888)
        val started = CompletableDeferred<Unit>()
        val loader = ThumbnailLoader(context, cache) { _, _ ->
            calls.incrementAndGet()
            started.complete(Unit)
            bitmap
        }
        val first = launch(start = CoroutineStart.UNDISPATCHED) { loader.load(context, item) }
        started.await()
        first.cancelAndJoin()
        assertSame(bitmap, loader.load(context, item))
        assertEquals(1, calls.get())
        assertEquals(1, cache.writes.get())
    }

    private class CountingCache(directory: File) : ThumbnailDiskCache {
        private val delegate = VideoThumbnailDiskCache(directory)
        val reads = AtomicInteger()
        val writes = AtomicInteger()
        override fun read(key: String): Bitmap? {
            reads.incrementAndGet()
            return delegate.read(key)
        }
        override fun write(key: String, bitmap: Bitmap) {
            writes.incrementAndGet()
            delegate.write(key, bitmap)
        }
    }
}
