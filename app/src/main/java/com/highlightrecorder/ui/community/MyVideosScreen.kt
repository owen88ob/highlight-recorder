package com.highlightrecorder.ui.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.highlightrecorder.network.MyVideoDto

/** 状态文案与颜色(与社区站 §6.5 状态机对应) */
private fun statusLabel(status: String): Pair<String, Boolean> = when (status) {
    "uploading" -> "上传中" to false
    "transcoding" -> "转码中" to false
    "moderating" -> "审核中" to false
    "pending_review" -> "审核排队中" to false
    "published" -> "已发布" to true
    "rejected" -> "审核未通过" to true
    "failed" -> "转码失败" to true
    else -> status to false
}

/** 我的社区视频:全状态列表(GET /me/videos),分页加载。 */
@Composable
fun MyVideosScreen(onBack: () -> Unit) {
    val vm: CommunityViewModel = viewModel()
    val data by vm.myVideos.collectAsState()
    val loading by vm.myVideosLoading.collectAsState()

    LaunchedEffect(Unit) { vm.loadMyVideos(1) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("我的社区视频", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = { vm.loadMyVideos(1) }) { Text("刷新") }
        }

        if (data == null && loading) {
            Text("加载中…", style = MaterialTheme.typography.bodySmall)
        } else if (data?.items.isNullOrEmpty()) {
            Text(
                "还没有上传过视频。去视频库挑一条高光,点「上传到社区」。",
                style = MaterialTheme.typography.bodyMedium,
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(data!!.items, key = { it.id }) { video ->
                    MyVideoRow(video)
                }
                if ((data?.items?.size ?: 0) < (data?.total ?: 0)) {
                    item {
                        OutlinedButton(
                            onClick = { vm.loadMyVideos((data?.page ?: 1) + 1) },
                            enabled = !loading,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(if (loading) "加载中…" else "加载更多") }
                    }
                }
            }
        }

        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

@Composable
private fun MyVideoRow(video: MyVideoDto) {
    val (label, emphasize) = statusLabel(video.status)
    Card(
        colors = if (emphasize && video.status != "published") {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        } else {
            CardDefaults.cardColors()
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(video.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                Text(
                    buildString {
                        append(label)
                        video.rejectReason?.let { append(" · $it") }
                        append(" · ${video.views} 次观看")
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Surface(
                color = if (video.status == "published") {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                shape = MaterialTheme.shapes.small,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}
