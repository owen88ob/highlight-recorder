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
        val res = call<TokenRes>(
            "POST", "/auth/login",
            client.json.encodeToString(LoginReq(email, password)), auth = false,
        )
        if (res is ApiResult.Ok) client.storeAccess.saveSession(res.value)
        return res.map { it.user }
    }

    suspend fun logout() {
        runCatching { call<Map<String, Boolean>>("POST", "/auth/logout", "{}") }
        client.storeAccess.clearSession()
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

    suspend fun createTicket(req: TicketReq): ApiResult<TicketRes> =
        call("POST", "/app/upload/ticket", client.json.encodeToString(req))

    suspend fun videoStatus(videoId: Int): ApiResult<VideoStatusRes> =
        call("GET", "/app/videos/$videoId/status")

    suspend fun updateCover(videoId: Int, coverTimeSec: Double): ApiResult<Unit> =
        call<Map<String, Boolean>>(
            "PATCH", "/app/videos/$videoId/cover",
            client.json.encodeToString(UpdateCoverReq(coverTimeSec)),
        ).map { }

    suspend fun myVideos(page: Int, pageSize: Int = 20): ApiResult<MyVideosRes> =
        call("GET", "/me/videos?page=$page&pageSize=$pageSize")

    // ======================== 内部 ========================

    private suspend inline fun <reified T> call(
        method: String,
        path: String,
        jsonBody: String? = null,
        auth: Boolean = true,
    ): ApiResult<T> {
        return when (val raw = client.execute(method, path, jsonBody, auth)) {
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
