package com.highlightrecorder.ui

import android.content.Intent
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.DriveFileRenameOutline
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.Label
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.highlightrecorder.data.VideoItem
import com.highlightrecorder.data.VideoRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 离线索引:标签快照+预计算小写搜索字段,避免主线程逐条读 prefs/JSON 与每次输入重复 lowercase。 */
private data class ClipSearchIndex(
    val tags: Set<String>,
    val nameLower: String,
    val tagsLower: List<String>,
)

/**
 * 已保存高光列表:缩略图/时长/大小/时间。
 * 单点播放;长按进入多选模式,支持全选、批量删除、批量分享。
 * 删除一律经二次确认后移入回收站(见 TrashScreen)。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LibraryScreen(
    viewModel: MainViewModel = androidx.lifecycle.viewmodel.compose.viewModel(),
    onBack: () -> Unit,
    onGoTrash: () -> Unit,
    onUpload: (VideoItem) -> Unit,
    onWatch: (VideoItem, List<VideoItem>) -> Unit,
) {
    val context = LocalContext.current
    val repo = remember { VideoRepository(context) }
    val tagRepo = remember { com.highlightrecorder.data.TagRepository(context) }
    val scope = rememberCoroutineScope()
    val settings by viewModel.settings.collectAsState()
    val isLargeView = settings.libraryLargeView
    var clips by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    var selectedTag by remember { mutableStateOf<String?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var tagInput by remember { mutableStateOf("") }
    var tagsVersion by remember { mutableStateOf(0) }
    var tagEditor by remember { mutableStateOf<VideoItem?>(null) }
    var renamingItem by remember { mutableStateOf<VideoItem?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var pendingTrash by remember { mutableStateOf<List<VideoItem>?>(null) }
    var exporting by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var exportedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    val selectionMode = selected.isNotEmpty()
    val trashDays = com.highlightrecorder.data.SettingsHolder.current.trashAutoDeleteDays
    val materialDays = com.highlightrecorder.data.SettingsHolder.current.materialAutoDeleteDays

    val gridState = rememberLazyGridState()
    var refreshJob by remember { mutableStateOf<Job?>(null) }

    // 标签切换(包括切回“全部”)时立即自动滚动回顶部, 解决切回全部时停留在旧位置需手动滑上去的问题
    LaunchedEffect(selectedTag) {
        gridState.scrollToItem(0)
    }

    // 多选模式下拦截系统返回手势, 清空多选并留在视频库, 避免直接退出到主界面
    BackHandler(enabled = selectionMode) {
        selected = emptySet()
    }

    fun refresh() {
        val runInitialCleanup = !loaded
        refreshJob?.cancel()
        refreshJob = scope.launch {
            try {
                if (runInitialCleanup) {
                    repo.purgeExpired(trashDays)
                    repo.purgeUnexportedMaterial(materialDays)
                }
                val result = repo.listClips()
                val store = com.highlightrecorder.data.MaterialStore.get(context)
                val exports = result.filter {
                    it.source == VideoItem.Source.MATERIAL && store.exportedUri(it.sourceKey) != null
                }.mapTo(mutableSetOf()) { it.sourceKey }
                clips = result
                exportedKeys = exports
                loaded = true
                selected = emptySet()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                loaded = true
                Toast.makeText(context, "视频库加载失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // 录制秒数和大小每 500ms 更新，但本页只关心结束保存提示，避免整库反复重组。
    val initialFullGameNotice = remember {
        com.highlightrecorder.service.RecordingService.fullGameStatus.value.let {
            it.stopping to it.message
        }
    }
    val fullGameNotice by remember {
        com.highlightrecorder.service.RecordingService.fullGameStatus
            .map { it.stopping to it.message }
            .distinctUntilChanged()
    }.collectAsState(initial = initialFullGameNotice)

    LaunchedEffect(Unit) {
        refresh()
        com.highlightrecorder.service.RecordingService.fullGamePublishedEvents.collect { ok ->
            if (ok) refresh()
        }
    }

    // 标签快照与搜索字段在 IO 线程一次性构建,主线程只接收快照;
    // 筛选/搜索仅对预计算的小写字段做 contains,不再逐条读 prefs/JSON、不再每次输入重复 lowercase。
    var searchIndex by remember { mutableStateOf<Map<Long, ClipSearchIndex>>(emptyMap()) }
    LaunchedEffect(clips, tagsVersion) {
        searchIndex = withContext(Dispatchers.IO) {
            clips.associate { item ->
                val tags = tagRepo.tagsFor(item.id)
                item.id to ClipSearchIndex(tags, item.name.lowercase(), tags.map { it.lowercase() })
            }
        }
    }
    val tagsById = remember(searchIndex) { searchIndex.mapValues { it.value.tags } }
    val allTags = remember(tagsById) { tagsById.values.flatten().toSortedSet() }
    val visibleClips = remember(clips, searchIndex, selectedTag, searchQuery) {
        val q = searchQuery.trim().lowercase()
        clips.filter { item ->
            val idx = searchIndex[item.id]
            val tagOk = selectedTag == null || idx?.tags?.contains(selectedTag) == true
            val searchOk = q.isEmpty() ||
                idx?.nameLower?.contains(q) == true ||
                idx?.tagsLower?.any { it.contains(q) } == true
            tagOk && searchOk
        }
    }
    val visibleIds = remember(visibleClips) { visibleClips.mapTo(mutableSetOf()) { it.id } }

    // 搜索词变化时回到顶部，避免停留在旧位置
    LaunchedEffect(searchQuery) {
        gridState.scrollToItem(0)
    }

    fun addTag() {
        val item = tagEditor ?: return
        val clean = tagInput.trim()
        if (clean.isEmpty()) return
        scope.launch {
            tagRepo.addTag(item.id, clean)
            tagInput = ""
            tagsVersion++
        }
    }

    tagEditor?.let { item ->
        val currentItemTags = tagRepo.tagsFor(item.id).toSortedSet()
        val candidateTags = allTags.filter { it !in currentItemTags }
        AlertDialog(
            onDismissRequest = { tagEditor = null; tagInput = "" },
            title = { Text("编辑标签") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(formatDisplayName(item.name), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (currentItemTags.isEmpty()) {
                        Text("当前未添加标签", style = MaterialTheme.typography.bodySmall)
                    } else {
                        Text("已添加的标签(点击移除):", style = MaterialTheme.typography.labelSmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            currentItemTags.forEach { tag ->
                                OutlinedButton(
                                    onClick = { scope.launch { tagRepo.removeTag(item.id, tag); tagsVersion++ } },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) {
                                    Text("$tag  ×", style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }

                    if (candidateTags.isNotEmpty()) {
                        Spacer(Modifier.height(2.dp))
                        Text("选用已有标签(点击直接添加):", style = MaterialTheme.typography.labelSmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            candidateTags.forEach { tag ->
                                SuggestionChip(
                                    onClick = {
                                        scope.launch {
                                            tagRepo.addTag(item.id, tag)
                                            tagsVersion++
                                        }
                                    },
                                    label = { Text("+ $tag", style = MaterialTheme.typography.bodySmall) },
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = tagInput,
                        onValueChange = { value -> tagInput = value.take(24) },
                        label = { Text("输入新标签,如:五杀、排位、绝地翻盘") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = { TextButton(onClick = { addTag() }) { Text("添加新标签") } },
            dismissButton = { TextButton(onClick = { tagEditor = null; tagInput = "" }) { Text("完成") } },
        )
    }

    renamingItem?.let { item ->
        AlertDialog(
            onDismissRequest = { renamingItem = null; renameInput = "" },
            title = { Text("修改视频名称") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("原文件: ${item.name}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = renameInput,
                        onValueChange = { renameInput = it.take(64) },
                        label = { Text("新名称(不含扩展名)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = renamingItem ?: return@TextButton
                        val clean = renameInput.trim()
                        if (clean.isNotEmpty()) {
                            scope.launch {
                                val ok = repo.rename(target, clean)
                                if (ok) {
                                    refresh()
                                    Toast.makeText(context, "名称已修改", Toast.LENGTH_SHORT).show()
                                } else {
                                    Toast.makeText(context, "修改失败", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        renamingItem = null
                        renameInput = ""
                    },
                    enabled = renameInput.trim().isNotEmpty(),
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { renamingItem = null; renameInput = "" }) { Text("取消") }
            },
        )
    }

    fun play(item: VideoItem) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(repo.contentUri(item), "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { Toast.makeText(context, "没有可播放的应用", Toast.LENGTH_SHORT).show() }
    }

    fun share(items: List<VideoItem>) {
        if (items.isEmpty()) return
        val uris = items.map { repo.contentUri(it) }
        val intent = if (items.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uris.first())
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "video/mp4"
                putParcelableArrayListExtra(
                    Intent.EXTRA_STREAM,
                    ArrayList(uris),
                )
            }
        }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (items.isNotEmpty()) {
            intent.clipData = android.content.ClipData.newRawUri("highlights", uris.first()).apply {
                uris.drop(1).forEach { addItem(android.content.ClipData.Item(it)) }
            }
        }
        runCatching { context.startActivity(Intent.createChooser(intent, "分享高光")) }
            .onFailure { Toast.makeText(context, "没有可分享的应用", Toast.LENGTH_SHORT).show() }
    }

    fun exportItems(items: List<VideoItem>) {
        val materials = items.filter { it.source == VideoItem.Source.MATERIAL }
        if (materials.isEmpty() || exporting.isNotEmpty()) return
        scope.launch {
            exporting = materials.map { it.id }.toSet()
            var ok = 0
            materials.forEach { item ->
                if (runCatching { repo.exportToAlbum(item) }.getOrNull() != null) ok++
            }
            exporting = emptySet()
            refresh()
            Toast.makeText(context, "已导出到相册 $ok / ${materials.size} 个，原片仍保留", Toast.LENGTH_SHORT).show()
        }
    }

    fun trashItems(items: List<VideoItem>) {
        scope.launch {
            var ok = 0
            items.forEach { item ->
                runCatching { if (repo.moveToTrash(item)) ok++ }
            }
            Toast.makeText(context, "已移入回收站 $ok / ${items.size} 个", Toast.LENGTH_SHORT).show()
            refresh()
        }
    }

    // 删除(移入回收站)二次确认
    pendingTrash?.let { items ->
        val hasAlbumOnly = items.all { it.source == VideoItem.Source.ALBUM }
        val hasExported = items.any { it.source == VideoItem.Source.MATERIAL && it.sourceKey in exportedKeys }
        AlertDialog(
            onDismissRequest = { pendingTrash = null },
            title = { Text(if (items.size > 1) "删除 ${items.size} 个视频?" else "删除该视频?") },
            text = {
                Text(
                    when {
                        hasAlbumOnly -> "所选视频保存在系统相册中，删除将移入系统回收站。"
                        hasExported -> "将从软件素材库移入回收站，${trashDays} 天后自动彻底删除。已导出至系统相册的视频保持独立，不受任何影响。"
                        else -> "将从软件素材库移入回收站，${trashDays} 天后自动彻底删除，期间可在回收站恢复。"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingTrash = null
                    trashItems(items)
                }) { Text("移入回收站", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingTrash = null }) { Text("取消") }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (selectionMode) {
            val allVisibleSelected = visibleClips.isNotEmpty() && visibleClips.all { it.id in selected }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            "已选 ${selected.size} 项",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = {
                            selected = if (allVisibleSelected) selected - visibleIds else selected + visibleIds
                        }) {
                            Text(if (allVisibleSelected) "取消全选" else "全选")
                        }
                        TextButton(onClick = { selected = emptySet() }) {
                            Text("取消")
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { share(clips.filter { it.id in selected }) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Text("分享", style = MaterialTheme.typography.labelSmall)
                        }
                        val hasMaterials = clips.any { it.id in selected && it.source == VideoItem.Source.MATERIAL }
                        if (hasMaterials) {
                            OutlinedButton(
                                onClick = { exportItems(clips.filter { it.id in selected }) },
                                enabled = exporting.isEmpty(),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                modifier = Modifier.height(32.dp),
                            ) {
                                Text(if (exporting.isNotEmpty()) "导出中..." else "批量导出", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                        Button(
                            onClick = { pendingTrash = clips.filter { it.id in selected } },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Text("批量删除", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("视频库", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = { viewModel.updateSettings { it.copy(libraryLargeView = !it.libraryLargeView) } }) {
                    Text(if (isLargeView) "紧凑列表" else "大图网格")
                }
                TextButton(onClick = onGoTrash) { Text("回收站") }
                TextButton(onClick = { refresh() }) { Text("刷新") }
            }
        }

        // 视频搜索: 按名称 / 标签实时过滤，与标签筛选叠加
        if (!selectionMode) {
            androidx.compose.material3.OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium,
                placeholder = { Text("搜索视频名称 / 标签", style = MaterialTheme.typography.bodyMedium) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        androidx.compose.material3.IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "清空搜索",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                },
                shape = RoundedCornerShape(10.dp),
            )
        }

        if (fullGameNotice.first) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    fullGameNotice.second ?: "正在后台合并保存整局录像，请稍候…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }

        if (allTags.isNotEmpty() && !selectionMode) {
            androidx.compose.foundation.lazy.LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    FilterChip(
                        selected = selectedTag == null,
                        onClick = { selectedTag = null },
                        label = { Text("全部") },
                    )
                }
                allTags.forEach { tag ->
                    item {
                        FilterChip(
                            selected = selectedTag == tag,
                            onClick = { selectedTag = if (selectedTag == tag) null else tag },
                            label = { Text(tag) },
                        )
                    }
                }
            }
        }

        if (!loaded) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("加载中...")
            }
        } else if (clips.isEmpty()) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text("还没有高光视频,录制中点悬浮球保存一个吧")
            }
        } else if (visibleClips.isEmpty() && (selectedTag != null || searchQuery.isNotBlank())) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    when {
                        searchQuery.isNotBlank() -> "未找到匹配「$searchQuery」的视频"
                        else -> "没有带「$selectedTag」标签的视频"
                    }
                )
            }
        } else {
            LazyVerticalGrid(
                columns = if (isLargeView) GridCells.Adaptive(minSize = 420.dp) else GridCells.Adaptive(minSize = 340.dp),
                state = gridState,
                verticalArrangement = Arrangement.spacedBy(if (isLargeView) 12.dp else 8.dp),
                horizontalArrangement = Arrangement.spacedBy(if (isLargeView) 12.dp else 8.dp),
                modifier = Modifier.weight(1f),
            ) {
                items(visibleClips, key = { it.id }) { item ->
                    ClipRow(
                        item = item,
                        tags = tagsById[item.id].orEmpty(),
                        selectionMode = selectionMode,
                        checked = item.id in selected,
                        exporting = item.id in exporting,
                        exported = item.sourceKey in exportedKeys,
                        isLargeView = isLargeView,
                        onClick = {
                            if (selectionMode) {
                                selected = if (item.id in selected) selected - item.id else selected + item.id
                            } else {
                                onWatch(item, visibleClips)
                            }
                        },
                        onLongClick = {
                            if (!selectionMode) selected = setOf(item.id)
                        },
                        onShare = { share(listOf(item)) },
                        onUpload = { onUpload(item) },
                        onWatch = { onWatch(item, visibleClips) },
                        onOpenExternal = { play(item) },
                        onRename = {
                            renamingItem = item
                            renameInput = formatDisplayName(item.name)
                        },
                        onExport = {
                            if (item.id !in exporting) exportItems(listOf(item))
                        },
                        onEditTags = { tagEditor = item },
                        onDelete = { pendingTrash = listOf(item) },
                    )
                }
            }
        }

        OutlinedButton(
            onClick = {
                if (selectionMode) {
                    selected = emptySet()
                } else {
                    onBack()
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (selectionMode) "取消选择" else "返回")
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ClipRow(
    item: VideoItem,
    tags: Set<String>,
    selectionMode: Boolean,
    checked: Boolean,
    exporting: Boolean,
    exported: Boolean,
    isLargeView: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onShare: () -> Unit,
    onUpload: () -> Unit,
    onWatch: () -> Unit,
    onOpenExternal: () -> Unit,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onEditTags: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    var thumb by remember(item.id, item.sizeBytes) { mutableStateOf<Bitmap?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    val date = remember(item.dateAddedSec) {
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(item.dateAddedSec * 1000))
    }

    LaunchedEffect(item.id, item.sizeBytes) {
        thumb = com.highlightrecorder.data.VideoThumbnailLoader.loadThumbnail(context, item)
    }

    Card(
        colors = if (checked) {
            CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
        } else {
            CardDefaults.cardColors()
        },
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        if (isLargeView) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // 16:9 大视窗缩略图
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    val currentThumb = thumb
                    if (currentThumb != null && !currentThumb.isRecycled) {
                        Image(
                            bitmap = currentThumb.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.size(36.dp),
                        )
                    }
                    if (selectionMode) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { onClick() },
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(4.dp),
                        )
                    }
                    Surface(
                        color = Color.Black.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(4.dp),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp),
                    ) {
                        Text(
                            text = formatDuration(item.durationMs),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }

                // 标题与来源标签
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = formatDisplayName(item.name),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    SourceBadge(item = item, exported = exported)
                }

                // 大小、日期与标签
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "%.1f MB · %s".format(item.sizeBytes / 1_048_576f, date),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (tags.isNotEmpty()) {
                        Text(
                            text = tags.joinToString(" ") { "#$it" },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // 大图模式下的快捷操作栏: 观看/放大 + 保存相册 + 更多
                if (!selectionMode) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = onWatch,
                            modifier = Modifier.weight(1f).height(38.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) {
                            Text("观看 / 放大", style = MaterialTheme.typography.labelSmall)
                        }
                        if (item.source == VideoItem.Source.MATERIAL) {
                            Button(
                                onClick = onExport,
                                enabled = !exporting,
                                modifier = Modifier.weight(1.1f).height(38.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        imageVector = if (exported) {
                                            Icons.Default.DownloadDone
                                        } else {
                                            Icons.Default.SaveAlt
                                        },
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        when {
                                            exporting -> "保存中..."
                                            exported -> "再次保存"
                                            else -> "保存到相册"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                        Box {
                            IconButton(
                                onClick = { menuExpanded = true },
                                modifier = Modifier.size(38.dp),
                            ) {
                                Icon(Icons.Default.MoreVert, contentDescription = "更多")
                            }
                            ClipMenu(
                                expanded = menuExpanded,
                                onDismiss = { menuExpanded = false },
                                item = item,
                                exporting = exporting,
                                exported = exported,
                                onWatch = onWatch,
                                onRename = onRename,
                                onEditTags = onEditTags,
                                onShare = onShare,
                                onUpload = onUpload,
                                onExport = onExport,
                                onOpenExternal = onOpenExternal,
                                onDelete = onDelete,
                            )
                        }
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (selectionMode) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { onClick() },
                        modifier = Modifier.padding(end = 4.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(96.dp, 54.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    val currentThumb = thumb
                    if (currentThumb != null && !currentThumb.isRecycled) {
                        Image(
                            bitmap = currentThumb.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop,
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                    Surface(
                        color = Color.Black.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(3.dp),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(3.dp),
                    ) {
                        Text(
                            text = formatDuration(item.durationMs),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 10.dp, end = 4.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = formatDisplayName(item.name),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        SourceBadge(item = item, exported = exported)
                    }
                    Spacer(Modifier.height(3.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "%.1f MB · %s".format(item.sizeBytes / 1_048_576f, date),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (tags.isNotEmpty()) {
                            Text(
                                text = tags.joinToString(" ") { "#$it" },
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                if (!selectionMode) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (item.source == VideoItem.Source.MATERIAL && !exported) {
                            OutlinedButton(
                                onClick = onExport,
                                enabled = !exporting,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                modifier = Modifier.height(30.dp),
                            ) {
                                Text(if (exporting) "..." else "导出", style = MaterialTheme.typography.labelSmall)
                            }
                        } else {
                            IconButton(
                                onClick = onShare,
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Share,
                                    contentDescription = "分享",
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Box {
                            IconButton(
                                onClick = { menuExpanded = true },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = "更多",
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            ClipMenu(
                                expanded = menuExpanded,
                                onDismiss = { menuExpanded = false },
                                item = item,
                                exporting = exporting,
                                exported = exported,
                                onWatch = onWatch,
                                onRename = onRename,
                                onEditTags = onEditTags,
                                onShare = onShare,
                                onUpload = onUpload,
                                onExport = onExport,
                                onOpenExternal = onOpenExternal,
                                onDelete = onDelete,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SourceBadge(item: VideoItem, exported: Boolean) {
    if (item.source == VideoItem.Source.MATERIAL) {
        if (exported) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(4.dp),
            ) {
                Text(
                    "已入相册",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        } else {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                shape = RoundedCornerShape(4.dp),
            ) {
                Text(
                    "素材箱",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
        }
    } else {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(4.dp),
        ) {
            Text(
                "相册",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun ClipMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    item: VideoItem,
    exporting: Boolean,
    exported: Boolean,
    onWatch: () -> Unit,
    onRename: () -> Unit,
    onEditTags: () -> Unit,
    onShare: () -> Unit,
    onUpload: () -> Unit,
    onExport: () -> Unit,
    onOpenExternal: () -> Unit,
    onDelete: () -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
    ) {
        DropdownMenuItem(
            text = { Text("观看视频") },
            leadingIcon = { Icon(Icons.Default.PlayArrow, null) },
            onClick = { onDismiss(); onWatch() },
        )
        DropdownMenuItem(
            text = { Text("重命名") },
            leadingIcon = { Icon(Icons.Default.DriveFileRenameOutline, null) },
            onClick = { onDismiss(); onRename() },
        )
        DropdownMenuItem(
            text = { Text("编辑标签") },
            leadingIcon = { Icon(Icons.Default.Label, null) },
            onClick = { onDismiss(); onEditTags() },
        )
        DropdownMenuItem(
            text = { Text("分享视频") },
            leadingIcon = { Icon(Icons.Default.Share, null) },
            onClick = { onDismiss(); onShare() },
        )
        DropdownMenuItem(
            text = { Text("上传到社区") },
            leadingIcon = { Icon(Icons.Default.CloudUpload, null) },
            onClick = { onDismiss(); onUpload() },
        )
        if (item.source == VideoItem.Source.MATERIAL) {
            DropdownMenuItem(
                text = { Text(if (exporting) "正在保存..." else if (exported) "再次保存到相册" else "保存到相册") },
                leadingIcon = { Icon(Icons.Default.FileDownload, null) },
                enabled = !exporting,
                onClick = { onDismiss(); onExport() },
            )
        }
        DropdownMenuItem(
            text = { Text("用其他应用打开") },
            leadingIcon = { Icon(Icons.Default.OpenInNew, null) },
            onClick = { onDismiss(); onOpenExternal() },
        )
        HorizontalDivider()
        DropdownMenuItem(
            text = { Text("移入回收站", color = MaterialTheme.colorScheme.error) },
            leadingIcon = { Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error) },
            onClick = { onDismiss(); onDelete() },
        )
    }
}

/** 隐藏文件后缀(如 .mp4),只展示干净的视频主文件名。 */
private fun formatDisplayName(name: String): String =
    name.substringBeforeLast('.').ifBlank { name }

/** 格式化视频时长,如 30.3s 或 1:05。 */
private fun formatDuration(durationMs: Long): String {
    val totalSec = durationMs / 1000
    val minutes = totalSec / 60
    val seconds = totalSec % 60
    return if (minutes > 0) "%d:%02d".format(minutes, seconds) else "%.1fs".format(durationMs / 1000f)
}
