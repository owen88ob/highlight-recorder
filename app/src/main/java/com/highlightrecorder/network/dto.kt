package com.highlightrecorder.network

import kotlinx.serialization.Serializable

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
    val title: String,
    val description: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val fps: Double? = null,
    val sizeBytes: Long? = null,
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
)

@Serializable
data class UpdateCoverReq(val coverTime: Double)

// ---------- my videos ----------
@Serializable
data class MyVideoDto(
    val id: Int,
    val title: String,
    val status: String,
    val rejectReason: String? = null,
    val durationSec: Double? = null,
    val views: Int = 0,
    val publishedAt: String? = null,
    val coverUrl: String? = null,
    val renditions: List<RenditionStatusDto> = emptyList(),
)

@Serializable
data class MyVideosRes(
    val items: List<MyVideoDto>,
    val total: Int,
    val page: Int,
    val pageSize: Int,
)
