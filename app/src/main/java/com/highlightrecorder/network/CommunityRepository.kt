package com.highlightrecorder.network

import android.content.Context
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString

/** 用户名正则(与服务端一致:^[一-龥A-Za-z0-9_]{2,16}$,方案书 §8) */
val USERNAME_REGEX = Regex("^[一-龥A-Za-z0-9_]{2,16}$")

/**
 * 社区业务仓库(UI 层唯一入口)。
 * 管什么:登录/注册/登出、票据、状态轮询、封面、我的视频;
 * 每个方法返回 ApiResult(中文错误),副作用(保存会话)在这里收口。
 */
class CommunityRepository(context: Context) {

    private val client = CommunityClient(context.applicationContext)
    val account: Flow<CommunityAccount> = client.storeAccess.account
    val baseUrlFlow: Flow<String> = client.storeAccess.baseUrlFlow

    suspend fun baseUrl(): String = client.storeAccess.baseUrl()
    suspend fun setBaseUrl(url: String) = client.storeAccess.setBaseUrl(url)

    // ======================== 账号 ========================

    suspend fun login(email: String, password: String): ApiResult<UserDto> {
        val session = client.storeAccess.session()
        val res = call<TokenRes>(
            "POST", "/auth/login",
            client.json.encodeToString(LoginReq(email, password)), auth = false,
        )
        return when (res) {
            is ApiResult.Ok -> if (client.storeAccess.saveSession(res.value, session)) ApiResult.Ok(res.value.user)
                else ApiResult.Err("账号已切换,请重试")
            is ApiResult.Err -> res
        }
    }

    suspend fun logout(): ApiResult<Unit> {
        val session = client.storeAccess.session()
        val refresh = session.refreshToken ?: return ApiResult.Err("登录信息不完整,请重新登录")
        return when (val result = call<Map<String, Boolean>>(
            "POST", "/auth/logout", client.json.encodeToString(RefreshReq(refresh)),
        )) {
            is ApiResult.Ok -> if (client.storeAccess.clearSession(session.generation)) ApiResult.Ok(Unit)
                else ApiResult.Err("账号已切换,请重试")
            is ApiResult.Err -> result
        }
    }

    suspend fun getCaptcha(): ApiResult<CaptchaRes> =
        call("POST", "/auth/captcha", "{}", auth = false)

    suspend fun sendEmailCode(captchaId: String, captchaText: String, email: String): ApiResult<Unit> =
        call<Map<String, Boolean>>(
            "POST", "/auth/email/send",
            client.json.encodeToString(SendEmailCodeReq(captchaId, captchaText, email)),
            auth = false,
        ).map { }

    suspend fun register(
        email: String, code: String, username: String, password: String,
    ): ApiResult<UserDto> =
        call<RegisterRes>(
            "POST", "/auth/register",
            client.json.encodeToString(RegisterReq(email, code, username, password)),
            auth = false,
        ).map { it.user }

    /** 校验本地会话是否仍有效(设置页展示用;401 已由 client 自动尝试 refresh) */
    suspend fun fetchMe(): ApiResult<UserDto> = call("GET", "/me")

    // ======================== 上传 ========================

    suspend fun matchesOwner(owner: SessionOwner): Boolean {
        val session = client.storeAccess.session()
        return owner.matches(session.userId, session.generation)
    }

    suspend fun createTicket(req: TicketReq, owner: SessionOwner): ApiResult<TicketRes> =
        call("POST", "/app/upload/ticket", client.json.encodeToString(req), expectedOwner = owner)

    suspend fun videoStatus(videoId: Int, owner: SessionOwner): ApiResult<VideoStatusRes> =
        call("GET", "/app/videos/$videoId/status", expectedOwner = owner)

    suspend fun updateCover(videoId: Int, coverTimeSec: Double, owner: SessionOwner): ApiResult<Unit> =
        call<Map<String, Boolean>>(
            "PATCH", "/app/videos/$videoId/cover",
            client.json.encodeToString(UpdateCoverReq(coverTimeSec)), expectedOwner = owner,
        ).map { }

    suspend fun myVideos(
        page: Int,
        pageSize: Int = 12,
        q: String = "",
        searchField: VideoSearchField = VideoSearchField.ALL,
    ): ApiResult<MyVideosRes> = call("GET", MyVideosQuery(q, searchField).path(page, pageSize))

    suspend fun notifications(page: Int, pageSize: Int = 20): ApiResult<NotificationsRes> =
        call("GET", "/me/notifications?page=$page&pageSize=$pageSize")

    suspend fun unreadNotifications(): ApiResult<UnreadNotificationsRes> =
        call("GET", "/me/notifications/unread-count")

    suspend fun markNotificationRead(id: Int): ApiResult<Unit> =
        call<Map<String, Boolean>>("POST", "/me/notifications/$id/read").map { }

    suspend fun deleteVideo(videoId: Int): ApiResult<DeleteVideoRes> =
        call("DELETE", "/me/videos/$videoId")

    suspend fun playInfo(videoId: Int): ApiResult<PlayInfoRes> =
        call("GET", "/videos/$videoId/play-info")

    suspend fun appealVideo(videoId: Int): ApiResult<AppealRes> =
        call("POST", "/videos/$videoId/appeal")

    // ======================== 内部 ========================

    private suspend inline fun <reified T> call(
        method: String,
        path: String,
        jsonBody: String? = null,
        auth: Boolean = true,
        expectedOwner: SessionOwner? = null,
    ): ApiResult<T> {
        return when (val raw = client.execute(method, path, jsonBody, auth, expectedOwner)) {
            is ApiResult.Ok -> runCatching { client.json.decodeFromString<T>(raw.value) }
                .fold(
                    onSuccess = { ApiResult.Ok(it) },
                    onFailure = { ApiResult.Err("服务器响应格式异常,请稍后再试") },
                )
            is ApiResult.Err -> raw
        }
    }

    private inline fun <T, R> ApiResult<T>.map(transform: (T) -> R): ApiResult<R> =
        when (this) {
            is ApiResult.Ok -> ApiResult.Ok(transform(value))
            is ApiResult.Err -> this
        }
}
