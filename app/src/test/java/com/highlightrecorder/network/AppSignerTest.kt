package com.highlightrecorder.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * App 验签(docs/03 §1 冻结协议):规范串逐字节对拍、HMAC 固定向量、
 * 空 body 哈希、改动任一字段签名必变(防回归)。
 *
 * 注意:docs/03 示例 body `{"title":"五连绝世"}` 的真实 SHA-256 是
 * 8550c80b...(指南曾误写 3a6eb079...,已修正;以下期望值均为实测固定向量)。
 */
class AppSignerTest {

    private val body = """{"title":"五连绝世"}""".toByteArray(Charsets.UTF_8)
    private val bodyHash = "8550c80bbab1fdc52eaf6efd86ed9f01d7875ee36d9d84fb156caa7c56aa65a9"

    @Test
    fun `body 的 SHA-256 与固定向量一致`() {
        assertEquals(bodyHash, AppSigner.sha256Hex(body))
    }

    @Test
    fun `空 body 哈希与 docs-03 给定值一致`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            AppSigner.sha256Hex(ByteArray(0)),
        )
    }

    @Test
    fun `规范串严格按 docs-03 五段格式`() {
        val canonical = AppSigner.buildCanonical(
            "post", "/app/upload/ticket", "1727400000000",
            "550e8400-e29b-41d4-a716-446655440000", bodyHash,
        )
        assertEquals(
            "POST\n/app/upload/ticket\n1727400000000\n" +
                "550e8400-e29b-41d4-a716-446655440000\n$bodyHash",
            canonical,
        )
        assertEquals(5, canonical.split("\n").size)
    }

    @Test
    fun `HMAC 输出与固定向量一致`() {
        // 固定 secret + 固定规范串 → 期望签名(实测向量,防实现漂移)
        val canonical = AppSigner.buildCanonical(
            "POST", "/app/upload/ticket", "1727400000000",
            "550e8400-e29b-41d4-a716-446655440000", bodyHash,
        )
        assertEquals(
            "pMRa6olce1m2o4G5+vqLEPewEONIbqPCSoM8WN2249E=",
            AppSigner.hmacSign("dev-secret-change-me", canonical),
        )
    }

    @Test
    fun `signHeaders 五个头齐全且版本号正确`() {
        val headers = AppSigner.signHeaders(
            method = "POST",
            path = "/app/upload/ticket",
            body = body,
            appVersion = 11,
            secret = "dev-secret-change-me",
            timestampMs = 1727400000000L,
            nonce = "550e8400-e29b-41d4-a716-446655440000",
        )
        assertEquals("android", headers["X-App-Id"])
        assertEquals("11", headers["X-App-Version"])
        assertEquals("1727400000000", headers["X-Timestamp"])
        assertEquals("550e8400-e29b-41d4-a716-446655440000", headers["X-Nonce"])
        assertTrue(headers["X-Signature"]!!.isNotBlank())
    }

    @Test
    fun `改动任一字段签名必变`() {
        val base = AppSigner.buildCanonical("POST", "/app/upload/ticket", "1", "n", "h")
        val sig = AppSigner.hmacSign("secret", base)
        assertNotEquals(sig, AppSigner.hmacSign("secret", AppSigner.buildCanonical("POST", "/app/upload/ticket", "2", "n", "h")))
        assertNotEquals(sig, AppSigner.hmacSign("secret", AppSigner.buildCanonical("GET", "/app/upload/ticket", "1", "n", "h")))
        assertNotEquals(sig, AppSigner.hmacSign("secret", AppSigner.buildCanonical("POST", "/app/videos/1/cover", "1", "n", "h")))
        assertNotEquals(sig, AppSigner.hmacSign("other-secret", base))
    }
}
