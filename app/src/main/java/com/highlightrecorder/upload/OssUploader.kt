package com.highlightrecorder.upload

import android.content.Context
import com.alibaba.sdk.android.oss.ClientConfiguration
import com.alibaba.sdk.android.oss.OSSClient
import com.alibaba.sdk.android.oss.common.OSSLog
import com.alibaba.sdk.android.oss.common.auth.OSSStsTokenCredentialProvider
import com.alibaba.sdk.android.oss.model.ResumableUploadRequest
import com.highlightrecorder.network.TicketRes
import java.io.File

/**
 * OSS 分片断点直传(docs/03 §2.2;视频文件永不经过我们自己的服务器)。
 * 管什么:STS 初始化 OSSClient、ResumableUploadRequest(带回调参数)、进度回调。
 * 同步执行(syncResumableUpload),由 UploadWorker 在后台线程调用。
 *
 * 断点续传:recordDirectory 开启后,分片进度落盘;同一文件同一 objectKey
 * 中断后重传会从未完成的分片继续(UploadWorker 用固定 workName 保证同一任务续跑)。
 */
class OssUploader(private val context: Context) {

    /**
     * @param ticket 服务端签发的直传票据(docs/03 §2.1)
     * @param localFile 待上传的本地文件(调用方已把 MediaStore 内容拷贝到缓存)
     * @param userId 当前登录用户 ID(回调参数)
     * @param onProgress (已传字节, 总字节)
     * @throws Exception 上传失败(网络/凭证过期/OSS 拒绝),由调用方决定重试
     */
    fun upload(
        ticket: TicketRes,
        localFile: File,
        userId: Int,
        onProgress: (uploaded: Long, total: Long) -> Unit,
    ) {
        val credentialProvider = OSSStsTokenCredentialProvider(
            ticket.credentials.accessKeyId,
            ticket.credentials.accessKeySecret,
            ticket.credentials.securityToken,
        )
        val oss = OSSClient(
            context,
            "https://${ticket.region}.aliyuncs.com",
            credentialProvider,
            ClientConfiguration().apply {
                connectionTimeout = 15_000
                socketTimeout = 30_000
                maxConcurrentRequest = 3 // 分片并发:移动网络下保守取值
                maxErrorRetry = 2 // SDK 层分片重试;整任务重试由 WorkManager 负责
            },
        )

        val request = ResumableUploadRequest(
            ticket.bucket,
            ticket.objectKey,
            localFile.absolutePath,
        ).apply {
            // 回调参数(docs/03 §2.2 模板,${bucket}/${object}/${size} 是 OSS 占位符原样保留)
            setCallbackParam(
                mapOf(
                    "callbackUrl" to ticket.callbackUrl,
                    "callbackBody" to
                        """{"bucket":${"$"}{bucket},"object":${"$"}{object},"size":${"$"}{size},"videoId":"${ticket.videoId}","userId":"$userId"}""",
                    "callbackBodyType" to "application/json",
                ),
            )
            // 断点续传记录目录(分片进度落盘;SDK 要的参数是路径字符串)
            setRecordDirectory(
                File(context.cacheDir, "oss-record").apply { mkdirs() }.absolutePath,
            )
            setProgressCallback { _, currentSize, totalSize ->
                onProgress(currentSize, totalSize)
            }
        }

        OSSLog.enableLog()
        // 同步阻塞;OSS 回调失败(验签不过/服务端 5xx)会在这里抛错,见 docs/03 附录 B
        oss.resumableUpload(request)
    }
}
