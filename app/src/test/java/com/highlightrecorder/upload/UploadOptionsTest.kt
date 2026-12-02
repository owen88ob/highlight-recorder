package com.highlightrecorder.upload

import com.highlightrecorder.network.TicketReq
import com.highlightrecorder.network.SessionOwner
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class UploadOptionsTest {
    @Test fun `only known and not above source presets are offered`() {
        val source = SourceVideoMetadata(2560, 1440, 164.5)
        assertEquals(listOf(480, 720, 1080, 1440), source.shortSideOptions)
        assertEquals(listOf(30, 60, 90, 120, 144), source.fpsOptions)
        assertEquals(source.shortSideOptions, source.copy(width = 1440, height = 2560).shortSideOptions)
        assertFalse(SourceVideoMetadata(1920, 1080, 59.94).fpsOptions.contains(60))
    }

    @Test fun `unknown source retains source and never invents metadata`() {
        val request = UploadTaskSnapshot(title = "测试", fileName = "clip.mp4", options = UploadOptions(2160, 185, false)).toTicket()
        assertNull(request.width)
        assertNull(request.height)
        assertNull(request.fps)
        assertNull(request.maxShortSide)
        assertNull(request.maxFps)
        assertFalse(request.watermarkEnabled)
        assertTrue(SourceVideoMetadata().shortSideOptions.isEmpty())
        assertTrue(SourceVideoMetadata(fps = Double.NaN).fpsOptions.isEmpty())
    }

    @Test fun `snapshot round trip freezes metadata and selected options for worker`() {
        val frozen = UploadTaskSnapshot(
            title = "我的视频", description = "描述", fileName = "clip.mp4", sizeBytes = 512000,
            source = SourceVideoMetadata(3840, 2160, 185.0), options = UploadOptions(1440, 165, false), coverTimeSec = 2.5,
            owner = SessionOwner(7, 4), tags = listOf("五杀", "竞技"),
        )
        val restored = UploadTaskSnapshot.decode(frozen.encode())
        assertEquals(frozen, restored)
        val ticket = restored.toTicket()
        assertEquals(1440, ticket.maxShortSide)
        assertEquals(165, ticket.maxFps)
        assertEquals(185.0, ticket.fps!!, 0.0)
        assertEquals(3840, ticket.width)
        assertFalse(ticket.watermarkEnabled)
        assertEquals(listOf("五杀", "竞技"), restored.tags)
        assertEquals(restored.tags, ticket.tags)
        assertEquals(SessionOwner(7, 4), restored.owner)
        assertEquals(2.5, restored.coverTimeSec, 0.0)
    }

    @Test fun `client upload id is frozen across retries and carried into ticket`() {
        val id = "11111111-1111-4111-8111-111111111111"
        val frozen = UploadTaskSnapshot(clientUploadId = id, title = "幂等", fileName = "clip.mp4")
        // 进程恢复/重试读同一份 WorkData:UUID 不变,票据携带同一 clientUploadId。
        val restored = UploadTaskSnapshot.decode(frozen.encode())
        assertEquals(id, restored.clientUploadId)
        assertEquals(id, restored.toTicket().clientUploadId)
        assertEquals(id, UploadTaskSnapshot.decode(restored.encode()).toTicket().clientUploadId)
        // 空白 ID 不上送(服务端按可空兼容),旧快照无该字段也默认 null。
        assertNull(UploadTaskSnapshot(clientUploadId = "  ", title = "t", fileName = "a.mp4").toTicket().clientUploadId)
        assertNull(UploadTaskSnapshot.decode("""{"title":"旧任务","fileName":"old.mp4"}""").toTicket().clientUploadId)
    }

    @Test fun `old snapshots default to retain source and watermark on`() {
        val old = UploadTaskSnapshot.decode("""{"title":"旧任务","fileName":"old.mp4"}""")
        assertNull(old.toTicket().maxShortSide)
        assertNull(old.toTicket().maxFps)
        assertTrue(old.toTicket().watermarkEnabled)
        assertEquals(UploadOptions(), old.options)
        assertTrue(old.tags.isEmpty())
        assertTrue(old.toTicket().tags.isEmpty())
        val ownedOld = UploadTaskSnapshot.decode("""{"title":"历史任务","fileName":"old.mp4","owner":{"userId":7,"generation":4}}""")
        assertTrue(ownedOld.canRunAs(7, 4))
        assertTrue(ownedOld.tags.isEmpty())
        assertTrue(ownedOld.toTicket().tags.isEmpty())
        assertFalse(old.canRunAs(7, 0))
        assertFalse(old.canRunAs(null, 0))
    }

    @Test fun `tags parse mixed separators trim deduplicate and preserve first order`() {
        assertEquals(listOf("竞技", "五杀", "团队"), parseUploadTags(" 五杀，团队,五杀\n 竞技\r\n", listOf(" 竞技 ")))
        assertTrue(parseUploadTags(" ,，\n \r").isEmpty())
        assertEquals(listOf("a", "A"), parseUploadTags("a,A,a"))
        assertEquals(listOf("中".repeat(20)), parseUploadTags("中".repeat(20)))
        val emoji = "\uD83C\uDFAE".repeat(20)
        assertEquals(listOf(emoji), parseUploadTags(emoji))
    }

    @Test fun `invalid tags reject the whole addition without dropping input or existing tags`() {
        val existing = listOf("一", "二", "三", "四", "五")
        assertEquals(existing, parseUploadTags("一,二", existing))
        assertThrows(IllegalArgumentException::class.java) { parseUploadTags("六", existing) }
        assertEquals(5, existing.size)
        assertThrows(IllegalArgumentException::class.java) { parseUploadTags("正常,${"长".repeat(21)}") }
        assertThrows(IllegalArgumentException::class.java) { normalizeUploadTags(listOf(" ")) }
        assertThrows(IllegalArgumentException::class.java) {
            UploadTaskSnapshot(title = "标题", fileName = "a.mp4", tags = existing + "六").toTicket()
        }
        val normalized = UploadTaskSnapshot(title = "标题", fileName = "a.mp4", tags = listOf(" 竞技 ", "竞技")).toTicket()
        assertEquals(listOf("竞技"), normalized.tags)
    }

    @Test fun `cover times preserve target precision clamp to final valid microsecond and handle invalid inputs`() {
        assertEquals(500_000L, coverFrameTimeUs(0.5, 5000))
        assertEquals(4_000_000L, coverFrameTimeUs(4.0, 5000))
        assertNotEquals(coverFrameTimeUs(0.5, 5000), coverFrameTimeUs(4.0, 5000))
        assertEquals(4_999_999L, lastCoverFrameTimeUs(5000))
        assertEquals(4_999_999L, coverFrameTimeUs(5.0, 5000))
        assertEquals(4_999_999L, coverFrameTimeUs(Double.POSITIVE_INFINITY, 5000))
        assertEquals(0L, coverFrameTimeUs(-1.0, 5000))
        assertEquals(0L, coverFrameTimeUs(Double.NaN, 5000))
        assertEquals(0L, coverFrameTimeUs(4.0, 0))
        assertEquals(0L, coverFrameTimeUs(4.0, -100))
        assertEquals(999L, coverFrameTimeUs(1.0, 1))
        assertTrue(lastCoverFrameTimeUs(Long.MAX_VALUE) > 0)
        val selected = coverFrameTimeUs(2.345678, 5000) / 1_000_000.0
        val restored = UploadTaskSnapshot.decode(UploadTaskSnapshot(title = "封面", fileName = "a.mp4", coverTimeSec = selected).encode())
        assertEquals(selected, restored.coverTimeSec, 0.0)
    }

    @Test fun `preview dimensions preserve aspect within 480 pixels without upscaling`() {
        assertEquals(480 to 270, coverPreviewDimensions(1920, 1080))
        assertEquals(270 to 480, coverPreviewDimensions(1080, 1920))
        assertEquals(320 to 180, coverPreviewDimensions(320, 180))
        assertEquals(480 to 480, coverPreviewDimensions(0, 0))
        assertEquals(480 to 1, coverPreviewDimensions(1920, 1))
    }

    @Test fun `offline upload cannot transfer between users or login generations`() {
        val frozen = UploadTaskSnapshot(title = "账号A", fileName = "a.mp4", owner = SessionOwner(7, 4))
        val restored = UploadTaskSnapshot.decode(frozen.encode())
        assertTrue(restored.canRunAs(7, 4))
        assertFalse(restored.canRunAs(8, 4))
        assertFalse(restored.canRunAs(7, 5))
        assertFalse(restored.canRunAs(null, 4))
        assertNotEquals(uploadWorkName(42, SessionOwner(7, 4)), uploadWorkName(42, SessionOwner(8, 4)))
        assertNotEquals(uploadWorkName(42, SessionOwner(7, 4)), uploadWorkName(42, SessionOwner(7, 5)))
    }

    @Test fun `timestamp fallback estimates actual rate and leaves insufficient samples unknown`() {
        val sixty = (0..120).map { it * 1_000_000L / 60 }
        assertEquals(60.0, estimateSampleFps(sixty)!!, 0.001)
        val fractional = (0..120).map { (it * 1_000_000.0 / 59.94).toLong() }
        val fps = estimateSampleFps(fractional)!!
        assertEquals(59.94, fps, 0.001)
        assertFalse(SourceVideoMetadata(fps = fps).fpsOptions.contains(60))
        assertNull(estimateSampleFps(listOf(0, 16_667)))
        assertNull(estimateSampleFps(List(20) { 0L }))
    }

    @Test fun `invalid or oversized options are reset to retain source`() {
        val source = SourceVideoMetadata(1920, 1080, 60.0)
        assertEquals(UploadOptions(), UploadOptions(2160, 185).forSource(source))
        assertEquals(UploadOptions(), UploadOptions(1000, 45).forSource(source))
        assertEquals(UploadOptions(720, 30, false), UploadOptions(720, 30, false).forSource(source))
    }

    @Test fun `frozen backend field names and false watermark serialize exactly`() {
        val json = Json { encodeDefaults = true }
        val body = json.parseToJsonElement(json.encodeToString(TicketReq(title = "标题", maxShortSide = 1080, maxFps = 60, watermarkEnabled = false))).jsonObject
        assertEquals(1080, body.getValue("maxShortSide").jsonPrimitive.int)
        assertEquals(60, body.getValue("maxFps").jsonPrimitive.int)
        assertFalse(body.getValue("watermarkEnabled").jsonPrimitive.boolean)
        assertTrue(json.decodeFromString<TicketReq>("""{"title":"旧客户端"}""").watermarkEnabled)
    }
}
