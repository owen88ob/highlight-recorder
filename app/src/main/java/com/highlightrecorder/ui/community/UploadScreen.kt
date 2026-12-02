package com.highlightrecorder.ui.community

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.InputChip
import androidx.compose.material3.Switch
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.highlightrecorder.network.SessionOwner
import androidx.work.WorkInfo
import com.highlightrecorder.data.VideoItem
import com.highlightrecorder.upload.SourceVideoMetadata
import com.highlightrecorder.upload.readSourceVideoMetadata
import com.highlightrecorder.upload.UploadOptions
import com.highlightrecorder.upload.UploadTaskSnapshot
import com.highlightrecorder.upload.UploadScheduler
import com.highlightrecorder.upload.UploadWorker
import com.highlightrecorder.upload.parseUploadTags
import com.highlightrecorder.upload.coverFrameTimeUs
import com.highlightrecorder.upload.lastCoverFrameTimeUs
import com.highlightrecorder.upload.coverPreviewDimensions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Stage { FORM, UPLOADING, DONE }

/**
 * 上传到社区(流程:表单 → 可选封面截选 → 后台上传(WorkManager)→ 状态与分享)。
 * 封面截选:本地拖进度条抽帧预览,coverTime 随任务提交(UploadWorker 在上传完成后 PATCH)。
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
fun UploadScreen(item: VideoItem, onBack: () -> Unit) {
    val context = LocalContext.current
    val sourceUri = remember(item) { com.highlightrecorder.data.VideoRepository(context).contentUri(item) }
    val scope = rememberCoroutineScope()
    val vm: CommunityViewModel = viewModel()
    val account by vm.account.collectAsStateWithLifecycle()
    val owner = account.userId?.takeIf { account.hydrated }?.let { SessionOwner(it, account.generation) }

    var stage by rememberSaveable(item.id) { mutableStateOf(Stage.FORM) }
    var title by rememberSaveable(item.id) { mutableStateOf(item.name.substringBeforeLast('.')) }
    var description by rememberSaveable(item.id) { mutableStateOf("") }
    var tagInput by rememberSaveable(item.id) { mutableStateOf("") }
    var tags by rememberSaveable(item.id) { mutableStateOf(arrayListOf<String>()) }
    var tagError by rememberSaveable(item.id) { mutableStateOf<String?>(null) }
    var coverTime by rememberSaveable(item.id) { mutableDoubleStateOf(1.0) }
    var coverDurationMs by rememberSaveable(item.id) { mutableLongStateOf(item.durationMs) }
    var useCustomCover by rememberSaveable(item.id) { mutableStateOf(false) }
    var formError by rememberSaveable(item.id) { mutableStateOf<String?>(null) }
    var maxShortSide by rememberSaveable(item.id) { mutableStateOf<Int?>(null) }
    var maxFps by rememberSaveable(item.id) { mutableStateOf<Int?>(null) }
    var watermark by rememberSaveable(item.id) { mutableStateOf(true) }
    var metadataJson by rememberSaveable(item.id) { mutableStateOf<String?>(null) }
    var checkingTask by remember(item.id) { mutableStateOf(true) }
    val sourceMetadata = remember(metadataJson) {
        metadataJson?.let { kotlinx.serialization.json.Json.decodeFromString<SourceVideoMetadata>(it) }
            ?: SourceVideoMetadata()
    }
    var workName by rememberSaveable(item.id) { mutableStateOf<String?>(null) }
    var stageText by rememberSaveable(item.id) { mutableStateOf("") }
    var percent by rememberSaveable(item.id) { mutableIntStateOf(0) }
    var doneMessage by rememberSaveable(item.id) { mutableStateOf<String?>(null) }
    var doneStatus by rememberSaveable(item.id) { mutableStateOf<String?>(null) }
    var videoId by rememberSaveable(item.id) { mutableIntStateOf(0) }

    LaunchedEffect(item.id, account.hydrated, owner) {
        if (!account.hydrated) return@LaunchedEffect
        checkingTask = true
        if (workName != null && (owner == null || workName != UploadScheduler.workName(item.id, owner))) {
            workName = null
            stage = Stage.FORM
            videoId = 0
            doneStatus = null
            doneMessage = null
            percent = 0
        }
        try {
            val existing = owner?.let { UploadScheduler.activeWorkName(context, item.id, it) }
            if (existing != null) {
                workName = existing
                stage = Stage.UPLOADING
                stageText = "此文件已有上传任务,沿用原任务选项"
            } else if (stage == Stage.UPLOADING && workName == null) {
                // 页面重建发生在缓存准备期间:恢复表单选项,重新提交仍会先查活动任务。
                stage = Stage.FORM
                formError = "上传准备被中断,选项已保留,请重新点击开始上传"
            }
            if (metadataJson == null) {
                val metadata = withContext(Dispatchers.IO) { readSourceVideoMetadata(context, sourceUri) }
                metadataJson = kotlinx.serialization.json.Json.encodeToString(SourceVideoMetadata.serializer(), metadata)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            formError = "读取源信息或上传任务失败,请返回后重试"
        } finally {
            checkingTask = false
        }
    }

    val coverMaxSeconds = (lastCoverFrameTimeUs(coverDurationMs) / 1_000_000.0).toFloat()
    val selectedCoverTime = coverFrameTimeUs(coverTime, coverDurationMs) / 1_000_000.0

    // 观察 Worker 进度(WorkInfo → 百分比/阶段文案/终态)
    LaunchedEffect(workName) {
        val name = workName ?: return@LaunchedEffect
        val live = UploadScheduler.observe(context, name)
        val observer = Observer<List<WorkInfo>> { infos ->
            val info = infos.firstOrNull { !it.state.isFinished } ?: infos.maxByOrNull { it.runAttemptCount } ?: return@Observer
            stageText = info.progress.getString(UploadWorker.PROGRESS_STAGE) ?: stageText
            percent = info.progress.getInt(UploadWorker.PROGRESS_PERCENT, percent)
            when (info.state) {
                WorkInfo.State.SUCCEEDED -> {
                    videoId = info.outputData.getInt(UploadWorker.OUT_VIDEO_ID, 0)
                    doneStatus = info.outputData.getString(UploadWorker.OUT_STATUS)
                    doneMessage = info.outputData.getString(UploadWorker.OUT_MESSAGE)
                    stage = Stage.DONE
                }
                WorkInfo.State.FAILED -> {
                    doneStatus = "failed"
                    doneMessage = info.outputData.getString(UploadWorker.OUT_MESSAGE) ?: "上传失败"
                    stage = Stage.DONE
                }
                WorkInfo.State.CANCELLED -> {
                    doneStatus = "failed"
                    doneMessage = "上传任务已取消,请返回视频库重新发起"
                    stage = Stage.DONE
                }
                else -> Unit
            }
        }
        live.observeForever(observer)
        // LaunchedEffect 退出(离开页面/换任务)时移除观察,防泄漏
        try {
            kotlinx.coroutines.awaitCancellation()
        } finally {
            live.removeObserver(observer)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("上传到社区", style = MaterialTheme.typography.headlineSmall)
        Text(
            "%.1f 秒 · %.1f MB · 视频直传对象存储,不经过社区服务器".format(
                item.durationMs / 1000f, item.sizeBytes / 1_048_576f,
            ),
            style = MaterialTheme.typography.bodySmall,
        )

        when (stage) {
            Stage.FORM -> {
                OutlinedTextField(
                    value = title, onValueChange = { title = it.take(60) },
                    label = { Text("标题(必填,≤60 字)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description, onValueChange = { description = it.take(500) },
                    label = { Text("描述(选填,≤500 字)") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = tagInput, onValueChange = { tagInput = it; tagError = null },
                    label = { Text("标签（选填，最多 5 个）") },
                    supportingText = { Text("每个 1–20 字，支持中文逗号、英文逗号或换行分隔") },
                    isError = tagError != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${tags.size}/5 个标签", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        try {
                            tags = ArrayList(parseUploadTags(tagInput, tags))
                            tagInput = ""
                            tagError = null
                        } catch (e: IllegalArgumentException) {
                            tagError = e.message
                        }
                    }, enabled = tagInput.isNotBlank()) { Text("添加标签") }
                }
                if (tags.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    tags.forEach { tag ->
                        InputChip(selected = false, onClick = {
                            tags = ArrayList(tags.filterNot { it == tag })
                            tagError = null
                        }, label = { Text("$tag ×") })
                    }
                }
                tagError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("上传处理选项", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (checkingTask) "正在读取源视频信息…" else buildString {
                                append(sourceMetadata.shortSide?.let { "源尺寸 ${sourceMetadata.width} × ${sourceMetadata.height}" }
                                    ?: "源尺寸未知：保留源分辨率")
                                append(" · ")
                                append(sourceMetadata.validFps?.let { "源帧率 ${"%.2f".format(it)} fps${if (sourceMetadata.fpsEstimated) "（时间戳估算）" else ""}" }
                                    ?: "源帧率未知：保留源帧率")
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text("分辨率上限（短边）")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = maxShortSide == null, onClick = { maxShortSide = null }, label = { Text("保留源") })
                            sourceMetadata.shortSideOptions.forEach { side ->
                                FilterChip(selected = maxShortSide == side, onClick = { maxShortSide = side }, label = { Text("${side}p") })
                            }
                        }
                        Text("帧率上限")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(selected = maxFps == null, onClick = { maxFps = null }, label = { Text("保留源") })
                            sourceMetadata.fpsOptions.forEach { fps ->
                                FilterChip(selected = maxFps == fps, onClick = { maxFps = fps }, label = { Text("$fps fps") })
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("添加水印", modifier = Modifier.weight(1f))
                            Switch(checked = watermark, onCheckedChange = { watermark = it })
                        }
                        Text("仅显示不超过源视频的档位。提交后选项固定；已有活动任务继续使用原选项。", style = MaterialTheme.typography.bodySmall)
                    }
                }

                // ---- 可选:封面截选 ----
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("封面", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                            TextButton(onClick = { useCustomCover = !useCustomCover }) {
                                Text(if (useCustomCover) "用默认(第 1 秒)" else "自定义封面")
                            }
                        }
                        if (useCustomCover) {
                            CoverFramePreview(item, selectedCoverTime) { coverDurationMs = it }
                            Slider(
                                value = selectedCoverTime.toFloat().coerceIn(0f, coverMaxSeconds),
                                onValueChange = { coverTime = coverFrameTimeUs(it.toDouble(), coverDurationMs) / 1_000_000.0 },
                                valueRange = 0f..coverMaxSeconds.coerceAtLeast(0.001f),
                                enabled = coverMaxSeconds > 0,
                            )
                            Text(
                                "取第 %.3f 秒的画面当封面".format(selectedCoverTime),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }

                formError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

                Button(
                    onClick = {
                        if (title.isBlank()) {
                            formError = "标题不能为空"
                            return@Button
                        }
                        val frozenTags = try {
                            parseUploadTags(tagInput, tags)
                        } catch (e: IllegalArgumentException) {
                            tagError = e.message
                            return@Button
                        }
                        tags = ArrayList(frozenTags)
                        tagInput = ""
                        tagError = null
                        formError = null
                        val frozenOwner = owner ?: run { formError = "请先登录后再上传"; return@Button }
                        val snapshot = UploadTaskSnapshot(
                            clientUploadId = java.util.UUID.randomUUID().toString(),
                            title = title.trim(), description = description.trim(), fileName = item.name,
                            sizeBytes = item.sizeBytes, source = sourceMetadata,
                            options = UploadOptions(maxShortSide, maxFps, watermark).forSource(sourceMetadata),
                            coverTimeSec = if (useCustomCover) selectedCoverTime else -1.0,
                            owner = frozenOwner,
                            tags = frozenTags,
                        )
                        stage = Stage.UPLOADING
                        stageText = "准备上传"
                        scope.launch {
                            try {
                                workName = UploadScheduler.enqueue(context, item.id, sourceUri, snapshot)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                stage = Stage.FORM
                                formError = "准备上传失败,请检查源文件后重试"
                            }
                        }
                    },
                    enabled = !checkingTask && owner != null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("开始上传") }
            }

            Stage.UPLOADING -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stageText, style = MaterialTheme.typography.titleSmall)
                        LinearProgressIndicator(
                            progress = { percent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text("$percent%", style = MaterialTheme.typography.bodySmall)
                        Text("退到后台也会继续传,系统通知里能看到进度", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            Stage.DONE -> {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            when (doneStatus) {
                                "published" -> "已发布"
                                "failed" -> "没有成功"
                                else -> "已提交"
                            },
                            style = MaterialTheme.typography.titleMedium,
                        )
                        doneMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                if (videoId > 0 && doneStatus == "published") {
                    Button(
                        onClick = {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, "https://hrec.top/videos/$videoId")
                            }
                            runCatching { context.startActivity(Intent.createChooser(send, "分享高光链接")) }
                                .onFailure { Toast.makeText(context, "没有可分享的应用", Toast.LENGTH_SHORT).show() }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("分享链接") }
                }
            }
        }

        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}

/** 同一源只开一个 retriever;抽帧串行执行,拖动时只保留最新请求。 */
@Composable
private fun CoverFramePreview(item: VideoItem, timeSec: Double, onDuration: (Long) -> Unit) {
    val context = LocalContext.current.applicationContext
    val sourceUri = remember(item) { com.highlightrecorder.data.VideoRepository(context).contentUri(item) }
    var frame by remember(sourceUri) { mutableStateOf<Bitmap?>(null) }
    var error by remember(sourceUri) { mutableStateOf<String?>(null) }
    var initializing by remember(sourceUri) { mutableStateOf(true) }
    var retry by remember(sourceUri) { mutableIntStateOf(0) }
    var durationMs by remember(sourceUri) { mutableLongStateOf(item.durationMs) }
    val latestTime by rememberUpdatedState(timeSec)
    val latestOnDuration by rememberUpdatedState(onDuration)
    // 重试或 source effect 取消时,新会话必须等旧 IO 抽帧及 release 完成。
    val sessionMutex = remember { Mutex() }

    LaunchedEffect(sourceUri, retry) {
        initializing = true
        error = null
        val requests = Channel<Long>(Channel.CONFLATED)
        try {
            coroutineScope {
                val producer = launch {
                    snapshotFlow { coverFrameTimeUs(latestTime, durationMs) }
                        .collect { requests.trySend(it) }
                }
                try {
                    withContext(Dispatchers.IO) {
                        sessionMutex.withLock {
                            val retriever = MediaMetadataRetriever()
                            try {
                                retriever.setDataSource(context, sourceUri)
                                val mediaDuration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                    ?.toLongOrNull()?.takeIf { it > 0 } ?: item.durationMs
                                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                                val (previewWidth, previewHeight) = coverPreviewDimensions(width, height)
                                withContext(Dispatchers.Main) {
                                    durationMs = mediaDuration
                                    latestOnDuration(mediaDuration)
                                    initializing = false
                                }
                                for (targetUs in requests) {
                                    currentCoroutineContext().ensureActive()
                                    var decoded: Bitmap? = null
                                    var displayed = false
                                    try {
                                        decoded = if (Build.VERSION.SDK_INT >= 27) {
                                            retriever.getScaledFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST, previewWidth, previewHeight)
                                        } else {
                                            retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST)?.let { original ->
                                                val (w, h) = coverPreviewDimensions(original.width, original.height)
                                                if (w == original.width && h == original.height) original else {
                                                    try { Bitmap.createScaledBitmap(original, w, h, true) }
                                                    finally { original.recycle() }
                                                }
                                            }
                                        }
                                        currentCoroutineContext().ensureActive()
                                        withContext(Dispatchers.Main) {
                                            // 慢抽帧回来时再次检查实时选择,旧结果不能覆盖新时间。
                                            if (targetUs == coverFrameTimeUs(latestTime, durationMs)) {
                                                if (decoded != null) {
                                                    frame = decoded
                                                    displayed = true
                                                    error = null
                                                } else error = "该时间点没有可用画面，请调整滑块或重试"
                                            }
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        withContext(Dispatchers.Main) {
                                            if (targetUs == coverFrameTimeUs(latestTime, durationMs)) {
                                                error = "读取封面画面失败，请调整滑块或重试"
                                            }
                                        }
                                    } finally {
                                        if (!displayed) decoded?.recycle()
                                    }
                                }
                            } finally {
                                // 资源在同一个 IO 作用域内创建和释放,取消不会跳过 release。
                                retriever.release()
                            }
                        }
                    }
                } finally {
                    producer.cancel()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "无法打开源视频，请确认文件仍可读取后重试"
        } finally {
            requests.close()
            initializing = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            modifier = Modifier.fillMaxWidth().height(180.dp).background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val currentFrame = frame
            if (currentFrame != null) Image(
                bitmap = currentFrame.asImageBitmap(), contentDescription = "封面预览",
                contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize(),
            ) else Text(
                if (initializing) "正在打开视频…" else if (error != null) "封面暂不可用" else "正在读取所选画面…",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { retry++ }) { Text("重试封面") }
        }
    }
}
