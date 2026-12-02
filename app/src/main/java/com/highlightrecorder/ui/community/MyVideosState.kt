package com.highlightrecorder.ui.community

import com.highlightrecorder.network.MyVideosRes
import com.highlightrecorder.network.MyVideosQuery
import com.highlightrecorder.network.MyVideoDto
import com.highlightrecorder.network.NotificationItemDto
import com.highlightrecorder.network.PlayInfoRes
import com.highlightrecorder.network.PlayQualityDto

/** 请求作用域同时包含登录世代与序号,防止切号及刷新后的旧分页覆盖新状态。 */
internal data class VideoAccountKey(val userId: Int?, val generation: Long)
internal data class VideoRequestStamp(val owner: VideoAccountKey, val serial: Long)
internal class VideoRequestGate {
    private var owner = VideoAccountKey(null, -1)
    private var serial = 0L
    fun switchOwner(next: VideoAccountKey) {
        if (owner != next) { owner = next; serial++ }
    }
    fun next(): VideoRequestStamp = VideoRequestStamp(owner, ++serial)
    fun accepts(stamp: VideoRequestStamp): Boolean = stamp.owner == owner && stamp.serial == serial
    fun invalidate() { serial++ }
}

internal fun mergeMyVideos(current: MyVideosRes?, incoming: MyVideosRes): MyVideosRes {
    if (incoming.page == 1) return incoming.copy(items = incoming.items.distinctBy { it.id })
    if (current == null || incoming.page != current.page + 1) return current ?: incoming
    return incoming.copy(items = (current.items + incoming.items).distinctBy { it.id })
}

internal fun PlayInfoRes.playableQualities(): List<PlayQualityDto> = qualities.filter {
    it.url?.startsWith("https://", ignoreCase = true) == true ||
        it.url?.startsWith("http://", ignoreCase = true) == true
}

internal fun PlayInfoRes.preferredQuality(previous: String?): String? {
    val available = playableQualities()
    return available.firstOrNull { it.label == previous }?.label
        ?: available.firstOrNull { it.label == defaultQuality }?.label
        ?: available.firstOrNull()?.label
}

internal fun MyVideoDto.readyProgressText(): String {
    val ready = renditions.filter { it.status == "ready" }.map { it.label }.distinct()
    val expected = expectedLabels.orEmpty().distinct()
    return if (expected.isEmpty()) "${ready.size} 档就绪"
        else "${ready.count { it in expected }}/${expected.size} 档就绪"
}

/** 处理中(非终态)状态:这些视频需要"我的视频"低频自动刷新跟踪,全部终态后停止。 */
internal fun isProcessingVideoStatus(status: String): Boolean =
    status == "uploading" || status == "transcoding" || status == "moderating" || status == "pending_review"

internal fun MyVideosRes.hasProcessingVideos(): Boolean = items.any { isProcessingVideoStatus(it.status) }

internal fun videoStatusLabel(status: String): String = when (status) {
    "uploading" -> "上传中"
    "transcoding" -> "转码中"
    "moderating" -> "审核中"
    "pending_review" -> "审核排队中"
    "published" -> "已发布"
    "rejected" -> "审核未通过"
    "failed" -> "转码失败"
    "takedown", "taken_down" -> "已下架"
    else -> status
}

data class MyVideosUiState(
    val data: MyVideosRes? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val failedPage: Int? = null,
    val query: MyVideosQuery = MyVideosQuery(),
) {
    /** 换查询才清空旧结果;刷新、失败重试和分页始终保留已提交查询。 */
    fun forQuery(next: MyVideosQuery): MyVideosUiState {
        val normalized = next.normalized()
        return if (query == normalized) this else MyVideosUiState(query = normalized)
    }

    fun loaded(incoming: MyVideosRes, refresh: Boolean): MyVideosUiState = copy(
        data = mergeMyVideos(if (refresh) null else data, incoming),
        loading = false, error = null, failedPage = null,
    )
}

data class VideoPreviewState(
    val videoId: Int? = null,
    val info: PlayInfoRes? = null,
    val loading: Boolean = false,
    val error: String? = null,
)

data class VideoActionsState(
    val busyIds: Set<Int> = emptySet(),
    val error: String? = null,
    val message: String? = null,
)

data class NotificationsUiState(
    val items: List<NotificationItemDto> = emptyList(),
    val total: Int = 0,
    val unreadCount: Int = 0,
    val loading: Boolean = false,
    val error: String? = null,
    val page: Int = 0,
)

internal fun notificationTypeLabel(type: String): String = when (type) {
    "video_liked" -> "收到点赞"
    "video_rated" -> "收到评分"
    "video_commented" -> "收到评论"
    "comment_replied" -> "收到回复"
    "video_rejected" -> "审核未通过"
    "video_published" -> "已发布"
    "moderation_queued" -> "审核排队"
    "appeal_accepted" -> "申诉受理"
    "admin_action" -> "管理员操作"
    else -> type
}
