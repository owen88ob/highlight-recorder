package com.highlightrecorder.network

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
