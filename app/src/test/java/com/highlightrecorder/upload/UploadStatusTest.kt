package com.highlightrecorder.upload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 上传轮询终态与重试分类的纯判定(对应 docs/03 全档后送审/发布合同)。 */
class UploadStatusTest {

    private val ladder = listOf("480p", "720p", "1080p", "orig")

    @Test fun `published failed rejected are always terminal`() {
        assertEquals("published", uploadTerminalStatus("published", ladder, emptySet()))
        assertEquals("failed", uploadTerminalStatus("failed", null, emptySet()))
        assertEquals("rejected", uploadTerminalStatus("rejected", emptyList(), emptySet()))
    }

    @Test fun `first rendition ready does not finish upload while more tiers expected`() {
        // 核心回归:选了原画/原帧率,只有 480p ready 时即便进入审核也不能收尾。
        assertNull(uploadTerminalStatus("moderating", ladder, setOf("480p")))
        assertNull(uploadTerminalStatus("pending_review", ladder, setOf("480p", "720p", "1080p")))
        assertNull(uploadTerminalStatus("transcoding", ladder, setOf("480p")))
    }

    @Test fun `all expected tiers ready makes review a terminal state`() {
        assertEquals("moderating", uploadTerminalStatus("moderating", ladder, ladder.toSet()))
        assertEquals("pending_review", uploadTerminalStatus("pending_review", ladder, ladder.toSet()))
        // ready 是 expected 的超集也算全档就绪。
        assertEquals("moderating", uploadTerminalStatus("moderating", listOf("480p", "orig"), setOf("480p", "720p", "orig")))
    }

    @Test fun `orig must be ready when it is expected`() {
        assertNull(uploadTerminalStatus("moderating", listOf("480p", "orig"), setOf("480p")))
        assertEquals("moderating", uploadTerminalStatus("moderating", listOf("480p", "orig"), setOf("480p", "orig")))
    }

    @Test fun `unknown expected labels never finish on review alone`() {
        // 源尺寸未知的历史任务:expectedLabels 为 null/空时不据此收尾,交给"我的视频"跟踪。
        assertNull(uploadTerminalStatus("moderating", null, setOf("480p", "orig")))
        assertNull(uploadTerminalStatus("pending_review", emptyList(), setOf("480p")))
        // 但明确的失败/发布仍是终态。
        assertEquals("published", uploadTerminalStatus("published", null, emptySet()))
    }

    @Test fun `uploading and transcoding are never terminal`() {
        assertNull(uploadTerminalStatus("uploading", ladder, ladder.toSet()))
        assertNull(uploadTerminalStatus("transcoding", ladder, ladder.toSet()))
    }

    @Test fun `only network and 5xx and 408 are transient`() {
        listOf(null, 408, 500, 502, 503, 504).forEach {
            assertTrue("应可重试: $it", isTransientUploadStatus(it))
        }
    }

    @Test fun `business errors are not retried to avoid duplicate videos`() {
        listOf(200, 400, 401, 403, 404, 409, 422, 429).forEach {
            assertFalse("不应重试: $it", isTransientUploadStatus(it))
        }
    }
}
