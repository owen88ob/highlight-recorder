package com.highlightrecorder.ui.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.highlightrecorder.network.MyVideoDto
import com.highlightrecorder.network.VideoSearchField

/** 作者全状态分页管理,保持与网页 MyVideosPage 的范围一致。 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
fun MyVideosScreen(onBack: () -> Unit, onAccount: () -> Unit, onWatch: (MyVideoDto) -> Unit) {
    val vm: CommunityViewModel = viewModel()
    val account by vm.account.collectAsStateWithLifecycle()
    val state by vm.videos.collectAsStateWithLifecycle()
    val actions by vm.videoActions.collectAsStateWithLifecycle()
    val baseUrl by vm.baseUrl.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    var searchText by rememberSaveable(account.generation) { mutableStateOf(state.query.q) }
    var searchField by rememberSaveable(account.generation) { mutableStateOf(state.query.searchField) }
    val submitSearch: () -> Unit = {
        vm.searchMyVideos(searchText, searchField)
        keyboard?.hide()
    }
    var deletingId by rememberSaveable(account.generation) { mutableStateOf<Int?>(null) }
    var deletingTitle by rememberSaveable(account.generation) { mutableStateOf("") }
    var appealingId by rememberSaveable(account.generation) { mutableStateOf<Int?>(null) }
    var appealingTitle by rememberSaveable(account.generation) { mutableStateOf("") }

    LaunchedEffect(account.hydrated, account.userId, account.generation) {
        if (account.loggedIn && state.data == null) vm.loadMyVideos()
    }

    // 存在处理中视频时低频自动刷新，离开页面或全部终态后停止（LaunchedEffect 随组合取消）。
    val hasProcessing = state.data?.hasProcessingVideos() == true
    LaunchedEffect(hasProcessing, account.generation) {
        if (hasProcessing) {
            kotlinx.coroutines.delay(15_000)
            vm.loadMyVideos(refresh = true)
        }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("我的视频", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onAccount) { Text("账号信息") }
            TextButton(onClick = { vm.loadMyVideos() }, enabled = !state.loading) { Text("刷新") }
        }
        OutlinedTextField(
            value = searchText, onValueChange = { searchText = it },
            label = { Text("搜索我的视频") }, singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { submitSearch() }),
            modifier = Modifier.fillMaxWidth(),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            VideoSearchField.entries.forEach { field ->
                FilterChip(selected = searchField == field, onClick = { searchField = field }, label = { Text(field.label) })
            }
            TextButton(onClick = submitSearch) { Text("搜索") }
            TextButton(onClick = {
                searchText = ""
                vm.searchMyVideos("", searchField)
                keyboard?.hide()
            }) { Text("清空") }
        }
        Text("${state.data?.total ?: 0} 条 · ${account.username.orEmpty()}", style = MaterialTheme.typography.bodySmall)
        actions.message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
        if (deletingId == null && appealingId == null) actions.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        state.error?.let { message ->
            Text(message, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { vm.loadMyVideos(refresh = state.failedPage == 1) }, enabled = !state.loading) {
                Text("重试")
            }
        }
        if (state.loading && state.data == null) CircularProgressIndicator()
        if (!state.loading && state.error == null && state.data?.items.isNullOrEmpty()) {
            if (state.query.q.isNotEmpty()) {
                Text("没有匹配的视频", style = MaterialTheme.typography.titleMedium)
                Text("试试其他关键词，或清空搜索查看全部视频。")
            } else {
                Text("还没有视频", style = MaterialTheme.typography.titleMedium)
                Text("去视频库挑一条高光，点「上传到社区」，即可在这里查看转码和审核进度。")
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(3), modifier = Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(state.data?.items.orEmpty(), key = { it.id }) { video ->
                MyVideoCard(
                    video = video, busy = video.id in actions.busyIds,
                    onWatch = { onWatch(video) },
                    onShare = { sharePublishedVideo(context, baseUrl, video.id) },
                    onDelete = { deletingId = video.id; deletingTitle = video.title },
                    onAppeal = { appealingId = video.id; appealingTitle = video.title },
                )
            }
            if ((state.data?.items?.size ?: 0) < (state.data?.total ?: 0)) item(span = { GridItemSpan(maxLineSpan) }) {
                OutlinedButton(onClick = { vm.loadMyVideos(refresh = false) }, enabled = !state.loading, modifier = Modifier.fillMaxWidth()) {
                    Text(if (state.loading) "加载中…" else "加载更多")
                }
            }
        }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }

    deletingId?.let { id ->
        val busy = id in actions.busyIds
        AlertDialog(
            onDismissRequest = { if (!busy) deletingId = null },
            title = { Text("删除视频？") },
            text = { Text("确认删除《$deletingTitle》？删除后无法恢复。" + (actions.error?.let { "\n\n$it" } ?: "")) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    vm.deleteVideo(MyVideoDto(id, deletingTitle, "")) { deletingId = null }
                }) { Text(if (busy) "删除中…" else "确认删除") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { deletingId = null }) { Text("取消") } },
        )
    }
    appealingId?.let { id ->
        AppealConfirmation(
            title = appealingTitle, busy = id in actions.busyIds, error = actions.error,
            onDismiss = { appealingId = null }, onConfirm = { vm.appealVideo(id) { appealingId = null } },
        )
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun MyVideoCard(video: MyVideoDto, busy: Boolean, onWatch: () -> Unit, onShare: () -> Unit, onDelete: () -> Unit, onAppeal: () -> Unit) {
    Card(onClick = onWatch, modifier = Modifier.fillMaxWidth()) {
        NativeVideoCover(video.coverUrl, video.title, Modifier.fillMaxWidth().height(110.dp))
        Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(video.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("${video.views} 次观看", style = MaterialTheme.typography.bodySmall)
            Text((video.publishedAt ?: video.createdAt)?.take(10) ?: "日期未知", style = MaterialTheme.typography.bodySmall)
            Text(videoStatusLabel(video.status), style = MaterialTheme.typography.labelMedium, color = if (video.status in setOf("rejected", "failed")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            if (video.tags.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                video.tags.forEach { tag ->
                    SuggestionChip(onClick = onWatch, label = { Text(tag, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall) })
                }
            }
            video.rejectReason?.takeIf { it.isNotBlank() }?.let { Text("拒绝原因：$it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            val ready = video.renditions.filter { it.status == "ready" }
            Text(video.readyProgressText() + if (ready.isEmpty()) "，暂不可预览" else " · ${ready.joinToString { it.label }}", style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                TextButton(onClick = onWatch, enabled = !busy, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("原生预览", style = MaterialTheme.typography.labelSmall) }
                if (video.status == "published") TextButton(onClick = onShare, enabled = !busy, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("分享链接", style = MaterialTheme.typography.labelSmall) }
                if (video.status == "rejected") TextButton(onClick = onAppeal, enabled = !busy, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("申诉", style = MaterialTheme.typography.labelSmall) }
                TextButton(onClick = onDelete, enabled = !busy, contentPadding = PaddingValues(horizontal = 4.dp)) { Text(if (busy) "处理中…" else "删除", style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
}

@Composable
internal fun AppealConfirmation(title: String, busy: Boolean, error: String?, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("申诉重新送审？") },
        text = { Text("确认对《$title》发起申诉并重新送审？" + (error?.let { "\n\n$it" } ?: "")) },
        confirmButton = { TextButton(enabled = !busy, onClick = onConfirm) { Text(if (busy) "提交中…" else "确认申诉") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") } },
    )
}
