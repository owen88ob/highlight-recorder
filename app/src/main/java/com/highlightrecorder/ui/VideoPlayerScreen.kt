package com.highlightrecorder.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.highlightrecorder.data.MaterialStore
import com.highlightrecorder.data.VideoItem
import com.highlightrecorder.data.VideoRepository
import kotlinx.coroutines.launch

/**
 * 应用内视频观看页:
 * - 放大铺满 = 沉浸全屏播放: 隐藏系统栏与界面元素，视频铺满整屏（参考手机自带素材库），
 *   双击或右上角按钮退出全屏，系统返回手势优先退出全屏;
 * - 切下一个: 左右滑动手势及「上一个 / 下一个」按钮无缝切片（全屏下同样可用）;
 * - 点保存: 统一红色矢量图标的「保存到相册」，导出后与软件内视频完全独立。
 */
@Composable
fun VideoPlayerScreen(
    item: VideoItem,
    playlist: List<VideoItem> = emptyList(),
    onSwitchItem: ((VideoItem) -> Unit)? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val repo = remember { VideoRepository(context) }
    val store = remember { MaterialStore.get(context) }
    val scope = rememberCoroutineScope()

    val isMaterial = item.source == VideoItem.Source.MATERIAL
    var isExported by remember(item.sourceKey) {
        mutableStateOf(if (isMaterial) store.exportedUri(item.sourceKey) != null else true)
    }
    var exporting by remember { mutableStateOf(false) }

    val currentIndex = remember(item.id, playlist) {
        playlist.indexOfFirst { it.id == item.id }
    }
    val hasPrevious = currentIndex > 0
    val hasNext = currentIndex in 0 until playlist.size - 1

    // zoomToFill 现在代表「沉浸全屏 + 铺满」
    var zoomToFill by rememberSaveable { mutableStateOf(false) }
    var dragDistanceTotal by remember { mutableFloatStateOf(0f) }
    // 视频本身是否横屏: 横屏视频全屏时自动旋转为横屏, 一键放大横屏看细节
    var videoLandscape by remember { mutableStateOf(false) }

    // 全屏时隐藏系统状态栏/导航栏，退出时恢复
    DisposableEffect(zoomToFill) {
        val window = (context as? Activity)?.window
        if (window != null) {
            val controller = WindowInsetsControllerCompat(window, view)
            if (zoomToFill) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                controller.hide(WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
                WindowCompat.setDecorFitsSystemWindows(window, true)
            }
        }
        onDispose {
            if (window != null) {
                WindowInsetsControllerCompat(window, view).show(WindowInsetsCompat.Type.systemBars())
                WindowCompat.setDecorFitsSystemWindows(window, true)
            }
        }
    }

    // 全屏时系统返回优先退出全屏，而不是离开播放页
    BackHandler(enabled = zoomToFill) { zoomToFill = false }

    fun exportCurrent() {
        if (!isMaterial || exporting) return
        scope.launch {
            exporting = true
            val res = runCatching { repo.exportToAlbum(item) }.getOrNull()
            exporting = false
            if (res != null) {
                isExported = true
                Toast.makeText(context, "已成功保存到系统相册，软件内原片独立保留", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "保存失败，请重试", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val playbackUri = remember(item) { repo.contentUri(item) }
    val player = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(player) {
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoLandscape = videoSize.width >= videoSize.height
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }

    // 全屏时: 横屏视频自动横屏、竖屏视频保持竖屏; 退出全屏恢复跟随系统
    DisposableEffect(zoomToFill, videoLandscape) {
        val activity = context as? Activity
        if (activity != null) {
            activity.requestedOrientation = if (zoomToFill) {
                if (videoLandscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        onDispose {
            (context as? Activity)?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    LaunchedEffect(playbackUri) {
        player.setMediaItem(MediaItem.fromUri(playbackUri))
        player.prepare()
        player.playWhenReady = true
    }

    val displayName = remember(item.name) {
        if (item.name.endsWith(".mp4", ignoreCase = true)) item.name.dropLast(4) else item.name
    }

    // 左右滑动切视频 + 双击切换全屏 的共享手势
    val gestureModifier = Modifier
        .pointerInput(item.id, hasPrevious, hasNext) {
            detectHorizontalDragGestures(
                onHorizontalDrag = { _, dragAmount -> dragDistanceTotal += dragAmount },
                onDragEnd = {
                    if (dragDistanceTotal < -100f && hasNext) {
                        onSwitchItem?.invoke(playlist[currentIndex + 1])
                    } else if (dragDistanceTotal > 100f && hasPrevious) {
                        onSwitchItem?.invoke(playlist[currentIndex - 1])
                    }
                    dragDistanceTotal = 0f
                },
                onDragCancel = { dragDistanceTotal = 0f },
            )
        }
        .pointerInput(item.id) {
            detectTapGestures(onDoubleTap = { zoomToFill = !zoomToFill })
        }

    if (zoomToFill) {
        // 沉浸全屏: 视频铺满整屏，仅保留半透明退出/切片悬浮控件
        Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            Box(modifier = Modifier.fillMaxSize().clipToBounds().then(gestureModifier)) {
                VideoViewport(player = player, zoomToFill = true, modifier = Modifier.fillMaxSize())
            }

            OutlinedButton(
                onClick = { zoomToFill = false },
                modifier = Modifier.align(Alignment.TopEnd).padding(12.dp),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.4f)),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = Color.Black.copy(alpha = 0.4f),
                    contentColor = Color.White,
                ),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.Default.FullscreenExit, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                    Text("退出全屏", style = MaterialTheme.typography.labelSmall, color = Color.White)
                }
            }

            Row(
                modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (playlist.size > 1) {
                    FullscreenSwitchButton(text = "← 上一个", enabled = hasPrevious) {
                        if (hasPrevious) onSwitchItem?.invoke(playlist[currentIndex - 1])
                    }
                }
                // 全屏内直接保存: 已保存则显示提醒, 与列表/普通页状态一致
                if (isMaterial) {
                    OutlinedButton(
                        onClick = { exportCurrent() },
                        enabled = !exporting,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = Color.Black.copy(alpha = 0.4f),
                            contentColor = MaterialTheme.colorScheme.primary,
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.height(38.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(
                                imageVector = if (isExported) Icons.Default.DownloadDone else Icons.Default.SaveAlt,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                when {
                                    exporting -> "保存中..."
                                    isExported -> "已存相册"
                                    else -> "保存到相册"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (playlist.size > 1) {
                    FullscreenSwitchButton(text = "下一个 →", enabled = hasNext) {
                        if (hasNext) onSwitchItem?.invoke(playlist[currentIndex + 1])
                    }
                }
            }
        }
    } else {
        Column(
            modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("观看视频", style = MaterialTheme.typography.headlineSmall)
                    if (playlist.size > 1 && currentIndex >= 0) {
                        Text("${currentIndex + 1} / ${playlist.size}", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }

                OutlinedButton(
                    onClick = { zoomToFill = true },
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.primary),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier.height(34.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(Icons.Default.Fullscreen, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                        Text("放大铺满", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }

            Text(displayName, style = MaterialTheme.typography.bodySmall, maxLines = 1)

            Box(modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds().then(gestureModifier)) {
                VideoViewport(player = player, zoomToFill = false, modifier = Modifier.fillMaxSize())
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("%.1f 秒 · %.1f MB".format(item.durationMs / 1000f, item.sizeBytes / 1_048_576f), style = MaterialTheme.typography.bodySmall)
                Text(
                    when {
                        !isMaterial -> "系统相册已收纳 · 独立文件"
                        exporting -> "正在保存至系统相册..."
                        isExported -> "已保存在系统相册 · 独立副本"
                        else -> "软件素材库私有 (尚未导出相册)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isExported || !isMaterial) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (playlist.size > 1) {
                    OutlinedButton(
                        onClick = { if (hasPrevious) onSwitchItem?.invoke(playlist[currentIndex - 1]) },
                        enabled = hasPrevious,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1f).height(42.dp),
                    ) { Text("← 上一个", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                }

                OutlinedButton(
                    onClick = onBack,
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.weight(0.9f).height(42.dp),
                ) { Text("返回", style = MaterialTheme.typography.labelSmall, maxLines = 1) }

                if (isMaterial) {
                    val saved = isExported
                    Button(
                        onClick = { exportCurrent() },
                        enabled = !exporting,
                        colors = if (saved) ButtonDefaults.outlinedButtonColors() else ButtonDefaults.buttonColors(),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1.3f).height(42.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(
                                imageVector = if (saved) Icons.Default.DownloadDone else Icons.Default.SaveAlt,
                                contentDescription = null,
                                tint = if (saved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                when {
                                    exporting -> "保存中..."
                                    saved -> "已存相册 (再次保存)"
                                    else -> "保存到相册"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 1,
                            )
                        }
                    }
                } else {
                    OutlinedButton(
                        onClick = { Toast.makeText(context, "该视频已位于系统相册中，保持完全独立", Toast.LENGTH_SHORT).show() },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1.3f).height(42.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                            Text("已在系统相册", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                        }
                    }
                }

                if (playlist.size > 1) {
                    OutlinedButton(
                        onClick = { if (hasNext) onSwitchItem?.invoke(playlist[currentIndex + 1]) },
                        enabled = hasNext,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1f).height(42.dp),
                    ) { Text("下一个 →", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
                }
            }
        }
    }
}

@Composable
private fun FullscreenSwitchButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.4f)),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = Color.Black.copy(alpha = 0.4f),
            contentColor = Color.White,
            disabledContentColor = Color.White.copy(alpha = 0.3f),
        ),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
        modifier = Modifier.height(38.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = Color.White, maxLines = 1)
    }
}

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
@Composable
private fun VideoViewport(
    player: ExoPlayer,
    zoomToFill: Boolean,
    modifier: Modifier = Modifier,
) {
    val resizeMode = if (zoomToFill) {
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM
    } else {
        AspectRatioFrameLayout.RESIZE_MODE_FIT
    }
    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply {
                this.player = player
                this.resizeMode = resizeMode
                useController = true
            }
        },
        update = { v ->
            if (v.player !== player) v.player = player
            if (v.resizeMode != resizeMode) v.resizeMode = resizeMode
        },
        modifier = modifier,
    )
}
