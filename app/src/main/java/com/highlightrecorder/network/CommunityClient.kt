package com.highlightrecorder.network

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val API_PREFIX = "/api/v1"
private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

/**
 * 社区 API HTTP 客户端(协议:docs/03)。
 * 管什么:baseUrl 读取(设置页可改)、签名拦截、JWT 附带、401 自动 refresh 重试一次、
 * 错误统一映射为中文 message 的 ApiResult。
 * JWT 只附带在社区域名请求上(本 client 只服务社区 API;OSS 直传走 OSS SDK,不经这里)。
 */
class CommunityClient(context: Context) {

    private val appContext = context.applicationContext
    private val store = CommunityStore(appContext)
    private val refreshMutex = Mutex() // 并发 401 只刷一次(docs/03:轮换制,旧 refresh 立即失效)

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    val storeAccess: CommunityStore get() = store

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .addInterceptor(AppSignInterceptor())
        .build()

    suspend fun baseUrl(): String = store.baseUrl()

    /**
     * 执行一次 API 调用,返回原始 body 字符串。
     * @param path 带 / 前缀的接口路径(不含 /api/v1),如 /auth/login、/app/upload/ticket
     */
    suspend fun execute(
        method: String,
        path: String,
        jsonBody: String? = null,
        auth: Boolean = true,
        expectedOwner: SessionOwner? = null,
    ): ApiResult<String> = withContext(Dispatchers.IO) {
        val session = store.session()
        if (expectedOwner != null && !expectedOwner.matches(session.userId, session.generation)) {
            return@withContext ApiResult.Err("上传账号已退出或切换,请重新发起上传", 401)
        }
        val baseUrl = store.baseUrl()
        val response = doRequest(method, path, jsonBody, if (auth) session.accessToken else null, baseUrl)
        if (auth && !sameSession(session, store.session())) {
            return@withContext ApiResult.Err("账号已切换,请重试")
        }
        if (response is ApiResult.Err && response.status == 401 && auth && !path.startsWith("/auth/")) {
            if (tryRefresh(session, baseUrl)) {
                val current = store.session()
                if (!sameSession(session, current)) return@withContext ApiResult.Err("账号已切换,请重试")
                return@withContext doRequest(method, path, jsonBody, current.accessToken, baseUrl)
            }
        }
        response
    }

    private suspend fun doRequest(
        method: String,
        path: String,
        jsonBody: String?,
        accessToken: String?,
        baseUrl: String,
    ): ApiResult<String> {
        val url = "$baseUrl$API_PREFIX$path"
        val builder = Request.Builder().url(url)
        accessToken?.let { builder.header("Authorization", "Bearer $it") }
        when (method.uppercase()) {
            "GET" -> builder.get()
            "POST" -> builder.post((jsonBody ?: "").toRequestBody(JSON_MEDIA))
            "PATCH" -> builder.patch((jsonBody ?: "").toRequestBody(JSON_MEDIA))
            "DELETE" -> builder.delete(jsonBody?.toRequestBody(JSON_MEDIA))
            else -> return ApiResult.Err("不支持的请求方法:$method")
        }
        return try {
            client.newCall(builder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    ApiResult.Ok(body)
                } else {
                    ApiResult.Err(mapError(body, resp.code), resp.code)
                }
            }
        } catch (e: IOException) {
            ApiResult.Err("网络异常,请检查连接后重试")
        }
    }

    /** refresh 换新对并保存;失败(含 refresh 也失效)清空本地登录态,强制重新登录 */
    private suspend fun tryRefresh(expected: CommunitySession, baseUrl: String): Boolean = refreshMutex.withLock {
        val current = store.session()
        if (!sameSession(expected, current)) return@withLock false
        if (current.accessToken != expected.accessToken) return@withLock true
        val refresh = current.refreshToken ?: return@withLock false
        when (val result = doRequest("POST", "/auth/refresh", json.encodeToString(RefreshReq(refresh)), null, baseUrl)) {
            is ApiResult.Ok -> {
                val token = runCatching { json.decodeFromString<TokenRes>(result.value) }.getOrNull()
                token != null && store.saveSession(token, current, refreshing = true)
            }
            is ApiResult.Err -> {
                if (result.status == 401) store.clearSession(current.generation)
                false
            }
        }
    }

    private fun sameSession(a: CommunitySession, b: CommunitySession) =
        a.generation == b.generation && a.userId == b.userId

    companion object {
        /** 服务端统一错误结构 {statusCode, message(中文), ...} → 取 message;兜底本地文案 */
        fun mapError(body: String?, status: Int): String {
            if (!body.isNullOrBlank()) {
                runCatching {
                    Json { ignoreUnknownKeys = true }.decodeFromString<ApiErrorBody>(body).message
                }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
            }
            return when (status) {
                401 -> "登录状态已失效,请重新登录"
                403 -> "没有权限执行此操作"
                404 -> "内容不存在或已删除"
                409 -> "视频仍在后台处理中,请稍后重试"
                429 -> "操作太频繁,请稍后再试"
                in 500..599 -> "服务器开小差了,请稍后再试"
                else -> "请求失败(HTTP $status)"
            }
        }
    }
}
