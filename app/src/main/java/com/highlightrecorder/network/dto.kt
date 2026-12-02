package com.highlightrecorder.network

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder

/**
 * 社区 API DTO(协议冻结稿 docs/03 与 docs/02;字段名与服务端逐字一致)。
 * 服务端响应可能加字段,统一配 Json { ignoreUnknownKeys = true }(CommunityClient)。
 */

/** 服务端统一错误结构(全局异常过滤器输出,message 为中文可直接展示) */
@Serializable
data class ApiErrorBody(
    val statusCode: Int? = null,
    val message: String? = null,
)

// ---------- auth / me ----------
@Serializable
data class UserDto(
    val id: Int,
    val username: String,
    val email: String? = null,
    val role: String? = null,
    val createdAt: String? = null,
)

@Serializable
data class SessionOwner(val userId: Int, val generation: Long) {
    fun matches(currentUserId: Int?, currentGeneration: Long): Boolean =
        userId > 0 && generation >= 0 && userId == currentUserId && generation == currentGeneration
}

@Serializable
data class LoginReq(val email: String, val password: String)

@Serializable
data class TokenRes(
    val user: UserDto,
    val accessToken: String,
    val refreshToken: String,
    val accessTtlSec: Long? = null,
    val refreshTtlSec: Long? = null,
)

@Serializable
data class RefreshReq(val refreshToken: String)

@Serializable
data class CaptchaRes(val captchaId: String, val svg: String)

@Serializable
data class SendEmailCodeReq(val captchaId: String, val captchaText: String, val email: String)

@Serializable
data class RegisterReq(val email: String, val code: String, val username: String, val password: String)

@Serializable
data class RegisterRes(val user: UserDto)

// ---------- upload ----------
@Serializable
data class TicketReq(
    val clientUploadId: String? = null,
    val title: String,
    val description: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val fps: Double? = null,
    val sizeBytes: Long? = null,
    val maxShortSide: Int? = null,
    val maxFps: Int? = null,
    val watermarkEnabled: Boolean = true,
    val tags: List<String> = emptyList(),
    /** App 端已完成转码+烧水印,服务端只登记/抽封面/审核,不再 FFmpeg 转码。 */
    val appTranscoded: Boolean = false,
)

@Serializable
data class StsCredentialsDto(
    val accessKeyId: String,
    val accessKeySecret: String,
    val securityToken: String,
    val expiration: String,
)

@Serializable
data class TicketRes(
    val videoId: Int,
    val objectKey: String,
    val bucket: String,
    val region: String,
    val credentials: StsCredentialsDto,
    val callbackUrl: String,
    val hint: String? = null,
)

@Serializable
data class RenditionStatusDto(val label: String, val status: String)

@Serializable
data class VideoStatusRes(
    val videoId: Int,
    val status: String,
    val renditions: List<RenditionStatusDto> = emptyList(),
    val publishedAt: String? = null,
    val expectedLabels: List<String>? = null,
)

@Serializable
data class UpdateCoverReq(val coverTime: Double)

// ---------- my videos ----------
enum class VideoSearchField(val wireValue: String, val label: String) {
    ALL("all", "全部"), TITLE("title", "标题"), TAGS("tags", "标签"),
}

/** 查询随分页一起传给服务端;输入中的 &、+、中文等不能改变查询参数结构。 */
data class MyVideosQuery(val q: String = "", val searchField: VideoSearchField = VideoSearchField.ALL) {
    fun normalized(): MyVideosQuery = copy(q = q.trim())

    fun path(page: Int, pageSize: Int): String {
        val encoded = URLEncoder.encode(q.trim(), "UTF-8")
        return "/me/videos?page=$page&pageSize=$pageSize&q=$encoded&searchField=${searchField.wireValue}"
    }
}

@Serializable
data class MyVideoDto(
    val id: Int,
    val title: String,
    val status: String,
    val rejectReason: String? = null,
    val durationSec: Double? = null,
    val views: Int = 0,
    val createdAt: String? = null,
    val publishedAt: String? = null,
    val coverUrl: String? = null,
    val renditions: List<RenditionStatusDto> = emptyList(),
    val expectedLabels: List<String>? = null,
    val tags: List<String> = emptyList(),
)

@Serializable
data class MyVideosRes(
    val items: List<MyVideoDto>,
    val total: Int,
    val page: Int,
    val pageSize: Int,
)

@Serializable
data class DeleteVideoRes(val videoId: Int, val deleted: Boolean)

// ---------- 站内消息 ----------
@Serializable
data class NotificationItemDto(
    val id: Int,
    val type: String,
    val title: String,
    val body: String,
    val payload: JsonObject? = null,
    val read: Boolean = false,
    val createdAt: String? = null,
)

@Serializable
data class NotificationsRes(
    val items: List<NotificationItemDto> = emptyList(),
    val total: Int = 0,
    val unreadCount: Int = 0,
    val page: Int = 1,
    val pageSize: Int = 20,
)

@Serializable
data class UnreadNotificationsRes(val unreadCount: Int = 0)

/** 申诉接口没有正文参数,只返回重新送审后的状态。 */
@Serializable
data class AppealRes(val status: String)

@Serializable
data class PlayQualityDto(
    val label: String,
    val width: Int? = null,
    val height: Int? = null,
    val sizeBytes: String? = null,
    val url: String? = null,
)

@Serializable
data class PlayInfoRes(
    val videoId: Int,
    val status: String,
    val defaultQuality: String? = null,
    val urlTtlSec: Int = 0,
    val qualities: List<PlayQualityDto> = emptyList(),
    val coverUrl: String? = null,
)
