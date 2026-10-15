package com.highlightrecorder.ui.community

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Observer
import androidx.work.WorkInfo
import com.highlightrecorder.data.VideoItem
import com.highlightrecorder.upload.UploadScheduler
import com.highlightrecorder.upload.UploadWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Stage { FORM, UPLOADING, DONE }

/**
 * 上传到社区(流程:表单 → 可选封面截选 → 后台上传(WorkManager)→ 状态与分享)。
 * 封面截选:本地拖进度条抽帧预览,coverTime 随任务提交(UploadWorker 在上传完成后 PATCH)。
 */
@Composable
fun UploadScreen(item: VideoItem, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var stage by remember { mutableStateOf(Stage.FORM) }
    var title by remember { mutableStateOf(item.name.substringBeforeLast('.')) }
    var description by remember { mutableStateOf("") }
    var coverTime by remember { mutableDoubleStateOf(1.0) }
    var useCustomCover by remember { mutableStateOf(false) }
    var formError by remember { mutableStateOf<String?>(null) }

    var workName by remember { mutableStateOf<String?>(null) }
    var stageText by remember { mutableStateOf("") }
    var percent by remember { mutableIntStateOf(0) }
    var doneMessage by remember { mutableStateOf<String?>(null) }
    var doneStatus by remember { mutableStateOf<String?>(null) }
    var videoId by remember { mutableIntStateOf(0) }

    val durationSec = item.durationMs / 1000f

    // 观察 Worker 进度(WorkInfo → 百分比/阶段文案/终态)
    LaunchedEffect(workName) {
        val name = workName ?: return@LaunchedEffect
        val live = UploadScheduler.observe(context, name)
        val observer = Observer<List<WorkInfo>> { infos ->
            val info = infos.firstOrNull() ?: return@Observer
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
                            CoverFramePreview(item, coverTime)
                            Slider(
                                value = coverTime.toFloat().coerceIn(0f, durationSec),
                                onValueChange = { coverTime = it.toDouble() },
                                valueRange = 0f..durationSec.coerceAtLeast(0.1f),
                            )
                            Text(
                                "取第 %.1f 秒的画面当封面".format(coverTime),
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
                        formError = null
                        stage = Stage.UPLOADING
                        stageText = "准备上传"
                        // 退后台也继续:WorkManager 排队(见 UploadScheduler 头注)
                        scope.launch {
                            workName = UploadScheduler.enqueue(
                                context = context,
                                mediaStoreId = item.id,
                                source = item.uri,
                                fileName = item.name,
                                title = title.trim(),
                                description = description.trim(),
                                sizeBytes = item.sizeBytes,
                                coverTimeSec = if (useCustomCover) coverTime else -1.0,
                            )
                        }
                    },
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
                if (videoId > 0 && doneStatus != "failed") {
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

/** 本地抽帧预览(MediaMetadataRetriever,IO 线程;进度条拖动实时刷新) */
@Composable
private fun CoverFramePreview(item: VideoItem, timeSec: Double) {
    val context = LocalContext.current
    var frame by remember(item.id) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(item.id, timeSec) {
        frame = withContext(Dispatchers.IO) {
            runCatching {
                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(context, item.uri)
                val bmp = retriever.getFrameAtTime(
                    (timeSec * 1_000_000).toLong(),
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                )
                retriever.release()
                bmp
            }.getOrNull()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(16f / 9f),
        contentAlignment = Alignment.Center,
    ) {
        if (frame != null) {
            Image(
                bitmap = frame!!.asImageBitmap(),
                contentDescription = "封面预览",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Text("抽帧中…", style = MaterialTheme.typography.bodySmall)
        }
    }
}
