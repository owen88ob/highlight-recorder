package com.highlightrecorder.data

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.read
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TransientCacheCleanerTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root.canonicalFile
    private val cleaner = TransientCacheCleaner()

    private fun create(path: String): File = File(root, path).apply {
        parentFile!!.mkdirs()
        writeText("123")
    }

    @Test fun cleansAbandonedSegmentsAndOrphansButPreservesIndexedAndPersistentData() {
        val sessions = File(root, "files/material-box/sessions")
        val media = File(root, "files/material-box/media")
        val deleted = listOf("sessions/interrupted/segment-0.mp4", "sessions/interrupted/session.json.new",
            "sessions/pending/part-1.part", "media/.clip.part", "media/orphan.mp4", "media/export.tmp")
            .map { create("files/material-box/$it") }
        val kept = listOf("files/material-box/index.json", "files/material-box/index.json.bak",
            "files/material-box/media/library.mp4", "files/material-box/media/trash.mp4",
            "files/material-box/sessions/live/part-0.part", "files/datastore/settings.preferences_pb",
            "files/datastore/community.preferences_pb", "shared_prefs/video_tags.xml",
            "Movies/高光回录/final.mp4").map(::create)
        RecordingFiles.claim("live")
        try {
            RecordingFiles.cleanSessions(sessions, cleaner)
            cleaner.cleanMedia(media) { setOf("library.mp4", "trash.mp4") }
        } finally {
            RecordingFiles.release("live")
        }
        assertTrue(deleted.none { it.exists() })
        assertFalse(File(sessions, "pending").exists())
        assertTrue(kept.all { it.readText() == "123" })
        assertEquals(6, cleaner.files)
        assertEquals(18L, cleaner.bytes)
        assertEquals(0, cleaner.failures)
    }

    @Test fun cleansInternalAndExternalScratchAndPreservesResumableUpload() {
        val removed = listOf("cache/full-game-1.mp4", "external/export.tmp",
            "cache/video-thumbnails-v1/.thumbnail-key.3.tmp", "cache/upload-pending/dead.mp4",
            "cache/upload-pending/dead.mp4.ticket.json").map(::create)
        val active = listOf("cache/upload-pending/live.mp4", "cache/upload-pending/live.mp4.ticket.json",
            "cache/upload-pending/live.mp4.720p.mp4", "cache/upload-pending/manifest-1.json",
            "cache/oss-record/resume").map(::create)
        val thumb = create("cache/video-thumbnails-v1/thumbnail-key.webp")
        val cache = File(root, "cache")
        cleaner.cache(cache)
        cleaner.cache(File(root, "external"))
        cleaner.uploads(cache, setOf("live.mp4"))
        assertTrue(removed.none { it.exists() })
        assertTrue(active.all { it.exists() })
        cleaner.uploads(cache, emptySet())
        assertTrue(active.none { it.exists() })
        assertTrue(thumb.exists())
    }

    @Test fun unreadableIndexPreservesMediaAndLinksNeverTraverseOutsideSession() {
        val saved = create("media/saved.mp4")
        assertTrue(runCatching { cleaner.cleanMedia(saved.parentFile!!) { error("bad index") } }.isFailure)
        val sessions = File(root, "sessions").apply { mkdir() }
        Files.createSymbolicLink(File(sessions, "alias").toPath(), saved.parentFile!!.toPath())
        RecordingFiles.cleanSessions(sessions, cleaner)
        assertTrue(saved.exists())
        assertEquals(1, cleaner.files)
        assertEquals(0L, cleaner.bytes)
    }

    @Test fun cleanupReadsIndexAfterInFlightCommit() {
        val indexed = mutableSetOf<String>()
        val executor = Executors.newSingleThreadExecutor()
        val started = CountDownLatch(1)
        val media = File(root, "media")
        try {
            val cleanup = RecordingFiles.transactions.read {
                val clip = create("media/committing.mp4")
                val future = executor.submit {
                    started.countDown()
                    cleaner.cleanMedia(media) { indexed.toSet() }
                }
                assertTrue(started.await(5, TimeUnit.SECONDS))
                indexed.add(clip.name)
                future
            }
            cleanup.get(5, TimeUnit.SECONDS)
            assertTrue(File(media, "committing.mp4").exists())
            assertEquals(0, cleaner.files)
        } finally {
            executor.shutdownNow()
        }
    }
}
