package com.highlightrecorder.buffer

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FullGameIndexTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `completed segments and stopped state survive reload`() {
        val root = temp.newFolder()
        val index = FullGameIndex(root)
        index.write(FullGameRecord("session", 100, false, emptyList()))
        val record = FullGameRecord(
            "session", 100, true,
            listOf(FullGameSegment("segment-0.mp4", 50, 1000, "1616x1080@60", 60_000_000L)),
            pendingConfirmation = true,
            discarded = false,
        )
        index.write(record)
        assertEquals(record, FullGameIndex(root).read())
    }

    @Test fun `unsafe filenames and unsupported versions are rejected`() {
        val root = temp.newFolder()
        File(root, "session.json").writeText("""{"version":1,"id":"s","startedAtMs":1,"stopped":false,"segments":[{"filename":"../x.mp4","sizeBytes":1,"durationMs":1,"videoFormatKey":"x"}]}""")
        assertThrows(IllegalArgumentException::class.java) { FullGameIndex(root).read() }
    }
}
