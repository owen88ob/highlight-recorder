package com.highlightrecorder.network

import com.highlightrecorder.BuildConfig
import okhttp3.Interceptor
import okhttp3.Response
import okio.Buffer

/** 服务端全局前缀(docs/03:签名规范串的 path 不带此前缀) */
private const val API_PREFIX = "/api/v1"

/**
 * App 签名拦截器(docs/03 §1):只给以 /app/ 开头的路径加 5 个签名头。
 * HMAC 覆盖最终发送的原始 body 字节——在拦截器里、body 已完全序列化之后计算,
 * 绝不再二次加工(与 docs/03「注意」一致)。
 * secret 来自 BuildConfig(由 local.properties 注入;NDK 硬化为后续项)。
 * version = versionCode(服务端按 APP_SIGN_SECRET_V{version} 取 key)。
 */
class AppSignInterceptor : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = request.url.encodedPath.removePrefix(API_PREFIX)
        if (!path.startsWith("/app/")) {
            return chain.proceed(request)
        }
        // 读出最终 body 字节(JSON 小体,内存代价可忽略);无 body 用空数组
        val bodyBytes = request.body?.let { body ->
            val buffer = Buffer()
            body.writeTo(buffer)
            buffer.readByteArray()
        } ?: ByteArray(0)

        val headers = AppSigner.signHeaders(
            method = request.method,
            path = path,
            body = bodyBytes,
            appVersion = BuildConfig.VERSION_CODE,
            secret = BuildConfig.APP_SIGN_SECRET,
        )
        val signed = request.newBuilder().apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        return chain.proceed(signed)
    }
}
