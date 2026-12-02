package com.highlightrecorder.network

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用户名正则(与服务端一致)与 DTO 解析、错误映射。 */
class CommunityProtocolTest {

    // ======================== 用户名正则 ========================

    @Test
    fun `用户名正则边界`() {
        listOf("ab", "张三", "_a", "A1", "玩家_001", "中文English123_", "a".repeat(16))
            .forEach { assertTrue("应合法: $it", USERNAME_REGEX.matches(it)) }
        listOf("a", "a".repeat(17), "has space", "带-横线", "name!", "", "点.com")
            .forEach { assertFalse("应非法: $it", USERNAME_REGEX.matches(it)) }
    }

    // ======================== DTO 解析 ========================

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `票据响应解析(含多余字段兼容)`() {
        val body = """
        {
          "videoId": 42,
          "objectKey": "source/7/42/source.mp4",
          "bucket": "hl-community",
          "region": "oss-cn-hangzhou",
          "credentials": {
            "accessKeyId": "STS.xxx",
            "accessKeySecret": "yyy",
            "securityToken": "zzz",
            "expiration": "2026-09-27T09:00:00Z"
          },
          "callbackUrl": "https://hrec.top/api/v1/callback/oss",
          "hint": null,
          "futureField": "服务端以后加的字段不能炸"
        }
        """.trimIndent()
        val ticket = json.decodeFromString<TicketRes>(body)
        assertEquals(42, ticket.videoId)
        assertEquals("source/7/42/source.mp4", ticket.objectKey)
        assertEquals("STS.xxx", ticket.credentials.accessKeyId)
        assertNull(ticket.hint)
        // objectKey 前缀拆 userId(UploadWorker 依赖)
        assertEquals(7, ticket.objectKey.split('/')[1].toInt())
    }

    @Test
    fun `我的视频分页解析`() {
        val body = """
        {
          "items": [
            { "id": 42, "title": "五连绝世", "status": "published", "rejectReason": null,
              "durationSec": 75, "views": 1024, "likesCount": 3, "commentsCount": 1,
              "ratingAvg": 4.5, "ratingCount": 2, "createdAt": "2026-09-27T08:00:00.000Z",
              "publishedAt": "2026-09-27T09:00:00.000Z",
              "renditions": [{ "label": "480p", "status": "ready" }],
              "coverUrl": "https://oss...?Signature=..." }
          ],
          "total": 21, "page": 2, "pageSize": 20
        }
        """.trimIndent()
        val res = json.decodeFromString<MyVideosRes>(body)
        assertEquals(21, res.total)
        assertEquals(2, res.page)
        assertEquals(1, res.items.size)
        assertEquals("published", res.items[0].status)
        assertEquals(1024, res.items[0].views)
        assertEquals("2026-09-27T08:00:00.000Z", res.items[0].createdAt)
    }

    @Test
    fun `视频和票据tags往返及历史无tags默认空列表`() {
        val oldVideo = json.decodeFromString<MyVideoDto>("""{"id":7,"title":"旧视频","status":"published"}""")
        assertTrue(oldVideo.tags.isEmpty())
        val oldTicket = json.decodeFromString<TicketReq>("""{"title":"旧票据"}""")
        assertTrue(oldTicket.tags.isEmpty())
        val video = oldVideo.copy(tags = listOf("五杀", "竞技"))
        val page = MyVideosRes(listOf(video), 1, 1, 12)
        assertEquals(page, json.decodeFromString<MyVideosRes>(json.encodeToString(page)))
        val ticket = TicketReq(title = "高光", tags = video.tags, watermarkEnabled = false)
        assertEquals(ticket, json.decodeFromString<TicketReq>(json.encodeToString(ticket)))
    }

    @Test
    fun `搜索查询编码保留中文与特殊字符及所有搜索字段`() {
        val text = "五杀 & a+b/#?"
        VideoSearchField.entries.forEach { field ->
            val path = MyVideosQuery(" $text ", field).path(3, 12)
            assertTrue(path.startsWith("/me/videos?page=3&pageSize=12&q="))
            val encoded = path.substringAfter("&q=").substringBefore("&searchField=")
            assertEquals(text, java.net.URLDecoder.decode(encoded, "UTF-8"))
            assertTrue(path.endsWith("&searchField=${field.wireValue}"))
        }
        assertEquals("/me/videos?page=1&pageSize=12&q=&searchField=all", MyVideosQuery().path(1, 12))
    }

    @Test
    fun `历史上传中视频显式null预期档位不破坏整页解析`() {
        // 对应 UsersService + encodingStatus 在源尺寸未知时的真实响应形状。
        val body = """{
            "items":[{
                "id":6,"title":"历史上传","status":"uploading","rejectReason":null,
                "durationSec":null,"views":0,"likesCount":0,"commentsCount":0,
                "ratingAvg":null,"ratingCount":0,"createdAt":null,"publishedAt":null,
                "renditions":[],"maxShortSide":null,"maxFps":null,"watermarkEnabled":true,
                "expectedLabels":null,"coverUrl":null
            }],"total":1,"page":1,"pageSize":12
        }"""
        val video = json.decodeFromString<MyVideosRes>(body).items.single()
        assertEquals(6, video.id)
        assertEquals("uploading", video.status)
        assertNull(video.durationSec)
        assertNull(video.createdAt)
        assertNull(video.expectedLabels)
        assertTrue(video.renditions.isEmpty())
        val missing = json.decodeFromString<MyVideoDto>("""{"id":7,"title":"旧字段","status":"uploading"}""")
        assertNull(missing.expectedLabels)
        val ready = json.decodeFromString<MyVideoDto>("""{"id":8,"title":"新字段","status":"transcoding","expectedLabels":["480p","orig"]}""")
        assertEquals(listOf("480p", "orig"), ready.expectedLabels)
    }

    @Test
    fun `状态接口兼容预期档位null和缺失及有效数组`() {
        val unknown = json.decodeFromString<VideoStatusRes>("""{"videoId":6,"status":"uploading","renditions":[],"publishedAt":null,"expectedLabels":null}""")
        assertNull(unknown.expectedLabels)
        val missing = json.decodeFromString<VideoStatusRes>("""{"videoId":6,"status":"uploading"}""")
        assertNull(missing.expectedLabels)
        val known = json.decodeFromString<VideoStatusRes>("""{"videoId":6,"status":"transcoding","expectedLabels":["480p","720p","orig"]}""")
        assertEquals(listOf("480p", "720p", "orig"), known.expectedLabels)
    }

    @Test
    fun `状态轮询响应解析`() {
        val body = """
        { "videoId": 42, "status": "transcoding",
          "renditions": [{ "label": "480p", "status": "ready" }],
          "publishedAt": null }
        """.trimIndent()
        val res = json.decodeFromString<VideoStatusRes>(body)
        assertEquals("transcoding", res.status)
        assertEquals("480p", res.renditions[0].label)
    }

    @Test
    fun `作者管理DTO及播放清晰度按服务端字段解析`() {
        val deletion = json.decodeFromString<DeleteVideoRes>("""{"videoId":42,"deleted":true}""")
        assertEquals(42, deletion.videoId)
        assertTrue(deletion.deleted)
        assertEquals("moderating", json.decodeFromString<AppealRes>("""{"status":"moderating"}""").status)
        val playback = json.decodeFromString<PlayInfoRes>("""{
            "videoId":42,"status":"rejected","defaultQuality":"720p","urlTtlSec":7200,
            "coverUrl":null,"qualities":[{"label":"720p","width":1280,"height":720,"sizeBytes":"12345","url":"https://media.example/video.mp4?signature=test"}]
        }""")
        assertEquals("rejected", playback.status)
        assertEquals("720p", playback.defaultQuality)
        assertEquals("12345", playback.qualities.single().sizeBytes)
        assertFalse(playback.qualities.single().url!!.contains("Bearer"))
    }

    @Test
    fun `删除冲突优先展示中文且状态码有重试兜底`() {
        assertEquals("视频后台任务仍在处理中，请稍后重试", CommunityClient.mapError("""{"statusCode":409,"message":"视频后台任务仍在处理中，请稍后重试"}""", 409))
        assertEquals("视频仍在后台处理中,请稍后重试", CommunityClient.mapError(null, 409))
        assertEquals("没有权限执行此操作", CommunityClient.mapError(null, 403))
    }

    // ======================== 错误映射 ========================

    @Test
    fun `服务端中文 message 原样透出`() {
        val body = """{"statusCode":429,"message":"今天上传次数已达上限(20 次),请明天再来"}"""
        assertEquals(
            "今天上传次数已达上限(20 次),请明天再来",
            CommunityClient.mapError(body, 429),
        )
    }

    @Test
    fun `非 JSON 错误体走状态码兜底文案`() {
        assertEquals("服务器开小差了,请稍后再试", CommunityClient.mapError("<html>502</html>", 502))
        assertEquals("内容不存在或已删除", CommunityClient.mapError("", 404))
        assertEquals("登录状态已失效,请重新登录", CommunityClient.mapError(null, 401))
        assertEquals("操作太频繁,请稍后再试", CommunityClient.mapError("{}", 429))
    }
}
