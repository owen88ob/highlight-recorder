package com.highlightrecorder.upload

/**
 * 上传轮询/重试的纯判定逻辑(从 UploadWorker 抽出,不依赖 Android Context,便于单测)。
 * 核心合同(docs/03):只有"全档就绪"后的审核/发布才算上传完成;首档 480p ready 不得提前收尾,
 * 否则会出现"选了原画/原帧率,发布后却只有 480p"的降档假完成。
 */

/**
 * 上传轮询终态判定:返回终态字符串,或 null 表示仍在处理、继续轮询。
 * - published / failed / rejected 永远是终态;
 * - moderating / pending_review 仅当 expectedLabels 非空且全部 ready 时才是终态;
 * - expectedLabels 为 null/空(源尺寸未知的历史任务)时不据此收尾,交给"我的视频"继续跟踪。
 */
internal fun uploadTerminalStatus(
    status: String,
    expectedLabels: List<String>?,
    readyLabels: Set<String>,
): String? {
    if (status == "published" || status == "failed" || status == "rejected") return status
    val allReady = !expectedLabels.isNullOrEmpty() && readyLabels.containsAll(expectedLabels)
    if ((status == "moderating" || status == "pending_review") && allReady) return status
    return null
}

/**
 * 重试分类:仅网络错误(status=null)/408/5xx 视为可重试;
 * 409/429/4xx 等业务错误不重试,避免重复 createTicket 建出第二个 Video。
 */
internal fun isTransientUploadStatus(status: Int?): Boolean =
    status == null || status == 408 || status == 500 || status == 502 || status == 503 || status == 504
