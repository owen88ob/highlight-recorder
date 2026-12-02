package com.highlightrecorder.upload

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * OSS endpoint 归一化。
 * 真实故障:票据 region=`cn-guangzhou`,旧实现直接拼成
 * `https://cn-guangzhou.aliyuncs.com`,TLS 握手被对端关闭(connection closed)。
 */
class OssEndpointTest {

    @Test
    fun `地域名补上 oss 前缀`() {
        assertEquals("https://oss-cn-guangzhou.aliyuncs.com", OssUploader.endpoint("cn-guangzhou"))
        assertEquals("https://oss-cn-hangzhou.aliyuncs.com", OssUploader.endpoint("cn-hangzhou"))
    }

    @Test
    fun `已带前缀不重复添加`() {
        assertEquals("https://oss-cn-shenzhen.aliyuncs.com", OssUploader.endpoint("oss-cn-shenzhen"))
    }

    @Test
    fun `完整域名原样使用`() {
        assertEquals(
            "https://oss-cn-beijing.aliyuncs.com",
            OssUploader.endpoint("oss-cn-beijing.aliyuncs.com"),
        )
    }

    @Test
    fun `完整 URL 原样使用并去掉尾部斜杠`() {
        assertEquals(
            "https://oss-cn-shanghai.aliyuncs.com",
            OssUploader.endpoint("https://oss-cn-shanghai.aliyuncs.com/"),
        )
        assertEquals(
            "http://192.168.1.10:9000",
            OssUploader.endpoint("http://192.168.1.10:9000"),
        )
    }
}
