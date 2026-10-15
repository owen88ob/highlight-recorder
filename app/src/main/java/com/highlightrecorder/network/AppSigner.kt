package com.highlightrecorder.network

import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * App 验签(协议冻结稿 docs/03-App对接指南.md §1,逐字实现)。
 * 规范串:"{METHOD}\n{path}\n{timestamp}\n{nonce}\n{sha256Hex(body)}"
 * 签名:X-Signature = Base64(HMAC-SHA256(secret, 规范串))。
 *
 * 纯 JVM 实现(java.util.Base64 / javax.crypto),单测直接对拍(AppSignerTest)。
 * 任何改动必须与社区站 apps/api/src/modules/upload/app-sign.util.ts 同步——协议冻结!
 */
object AppSigner {
    const val APP_ID = "android"

    /** body 的 SHA-256(小写 hex)。空 body 传 byteArrayOf(),与 docs/03 一致 */
    fun sha256Hex(body: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }

    /** 规范串(五段,\n 连接;path 不带 /api/v1 前缀、不带 query) */
    fun buildCanonical(
        method: String,
        path: String,
        timestamp: String,
        nonce: String,
        bodySha256Hex: String,
    ): String = listOf(method.uppercase(), path, timestamp, nonce, bodySha256Hex).joinToString("\n")

    /** Base64(HMAC-SHA256(secret, canonical)),NO_WRAP */
    fun hmacSign(secret: String, canonical: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(canonical.toByteArray(Charsets.UTF_8)))
    }

    /**
     * 按 docs/03 §1 生成 5 个签名头(不含 Authorization)。
     * @param path 不带 /api/v1 前缀的路径,如 /app/upload/ticket
     * @param body 请求体原始字节(必须是最终发送的字节,不得二次序列化)
     */
    fun signHeaders(
        method: String,
        path: String,
        body: ByteArray,
        appVersion: Int,
        secret: String,
        timestampMs: Long = System.currentTimeMillis(),
        nonce: String = UUID.randomUUID().toString(),
    ): Map<String, String> {
        val timestamp = timestampMs.toString()
        val canonical = buildCanonical(method, path, timestamp, nonce, sha256Hex(body))
        return mapOf(
            "X-App-Id" to APP_ID,
            "X-App-Version" to appVersion.toString(),
            "X-Timestamp" to timestamp,
            "X-Nonce" to nonce,
            "X-Signature" to hmacSign(secret, canonical),
        )
    }
}
