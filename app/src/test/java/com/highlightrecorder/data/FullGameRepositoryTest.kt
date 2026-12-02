package com.highlightrecorder.data

import android.content.Context
import android.content.ContextWrapper
import com.highlightrecorder.buffer.FullGameIndex
import com.highlightrecorder.buffer.FullGameRecord
import com.highlightrecorder.buffer.FullGameSegment
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FullGameRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun testContext(root: File): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getFilesDir(): File = root
    }

    @Test fun `unstopped session with sealed segments is recoverable on crash restart`() {
        val root = temporary.newFolder("fullgame-test")
        val sessionDir = File(root, "material-box/sessions/crash-session-1").apply { mkdirs() }
        val index = FullGameIndex(sessionDir)
        val record = FullGameRecord(
            id = "crash-session-1",
            startedAtMs = 1000L,
            stopped = false, // Process crashed while recording, stopped is never written
            segments = listOf(
                FullGameSegment("segment-0.mp4", 1024L, 60000L, "video:video/avc:1616:1080"),
            ),
            publishedKey = null,
        )
        index.write(record)

        val repo = FullGameRepository(testContext(root))
        val recoverable = repo.recoverable()
        assertEquals(1, recoverable.size)
        assertEquals("crash-session-1", recoverable[0].id)
        assertEquals(1, recoverable[0].segments.size)
    }

    @Test fun `published session is not reclaimed again`() {
        val root = temporary.newFolder("fullgame-test-2")
        val sessionDir = File(root, "material-box/sessions/published-session").apply { mkdirs() }
        val index = FullGameIndex(sessionDir)
        val record = FullGameRecord(
            id = "published-session",
            startedAtMs = 1000L,
            stopped = true,
            segments = listOf(
                FullGameSegment("segment-0.mp4", 1024L, 60000L, "video:video/avc:1616:1080"),
            ),
            publishedKey = "already-published-key",
        )
        index.write(record)

        val repo = FullGameRepository(testContext(root))
        assertTrue(repo.recoverable().isEmpty())
    }

    @Test fun `pending confirmation session is hidden from startup recovery but visible when included`() {
        val root = temporary.newFolder("fullgame-test-3")
        val sessionDir = File(root, "material-box/sessions/pending-session").apply { mkdirs() }
        val index = FullGameIndex(sessionDir)
        val record = FullGameRecord(
            id = "pending-session",
            startedAtMs = 1000L,
            stopped = true,
            segments = listOf(FullGameSegment("segment-0.mp4", 1024L, 60000L, "video:video/avc:1616:1080")),
            pendingConfirmation = true,
        )
        index.write(record)

        val repo = FullGameRepository(testContext(root))
        assertTrue(repo.recoverable(includePendingConfirmation = false).isEmpty())
        assertEquals(1, repo.recoverable(includePendingConfirmation = true).size)
    }

    @Test fun `rotation splits volumes and completed progress remains recoverable`() {
        val root = temporary.newFolder("fullgame-rotation")
        val sessionDir = File(root, "material-box/sessions/rotation-session").apply { mkdirs() }
        val segments = listOf(
            FullGameSegment("segment-0.mp4", 100L, 60000L, "video:video/hevc:3200:2136"),
            FullGameSegment("segment-1.mp4", 100L, 60000L, "video:video/hevc:3200:2136"),
            FullGameSegment("segment-2.mp4", 100L, 5000L, "video:video/hevc:2136:3200"),
        )
        val record = FullGameRecord("rotation-session", 1000L, true, segments)
        FullGameIndex(sessionDir).write(record)
        val repo = FullGameRepository(testContext(root))
        assertEquals(listOf(2, 1), repo.volumeRuns(segments).map { it.size })
        val committed = record.copy(completedVolumes = listOf(0, 1))
        FullGameIndex(sessionDir).write(committed)
        assertEquals(listOf(0, 1), FullGameIndex(sessionDir).read().completedVolumes)
        assertTrue(repo.recoverable().isNotEmpty())
        FullGameIndex(sessionDir).write(committed.copy(publishedKey = "volume-key"))
        assertTrue(repo.recoverable().isEmpty())
    }

    @Test fun `discard permanently removes session files and prevents recovery`() = runBlocking {
        val root = temporary.newFolder("fullgame-test-4")
        val sessionDir = File(root, "material-box/sessions/discard-session").apply { mkdirs() }
        val segFile = File(sessionDir, "segment-0.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        FullGameIndex(sessionDir).write(
            FullGameRecord(
                id = "discard-session",
                startedAtMs = 1000L,
                stopped = true,
                segments = listOf(FullGameSegment("segment-0.mp4", 3L, 5000L, "video:video/avc:1616:1080")),
                pendingConfirmation = true,
            ),
        )

        val repo = FullGameRepository(testContext(root))
        assertTrue(repo.discard("discard-session"))
        assertFalse(segFile.exists())
        assertFalse(sessionDir.exists())
        assertTrue(repo.recoverable(includePendingConfirmation = true).isEmpty())
    }
}
