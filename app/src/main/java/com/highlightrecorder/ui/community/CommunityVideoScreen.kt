package com.highlightrecorder.ui.community

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

/** 先带 JWT 请求作者 play-info,Media3 只使用返回的签名媒体地址,不附带账号 token。 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
fun CommunityVideoScreen(videoId: Int, title: String, onBack: () -> Unit) {
    val vm: CommunityViewModel = viewModel()
    val account by vm.account.collectAsStateWithLifecycle()
    val state by vm.preview.collectAsStateWithLifecycle()
    val actions by vm.videoActions.collectAsStateWithLifecycle()
    val baseUrl by vm.baseUrl.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var quality by rememberSaveable(videoId, account.generation) { mutableStateOf<String?>(null) }
    var position by rememberSaveable(videoId, account.generation) { mutableLongStateOf(0) }
    var playing by rememberSaveable(videoId, account.generation) { mutableStateOf(true) }
    var playerError by remember(videoId, account.generation) { mutableStateOf<String?>(null) }
    var renewing by remember(videoId, account.generation) { mutableStateOf(false) }
    var replayVersion by remember(videoId, account.generation) { mutableLongStateOf(0) }
    var appeal by rememberSaveable(videoId, account.generation) { mutableStateOf(false) }
    val player = remember(videoId, account.generation) { ExoPlayer.Builder(context).build() }
    val info = state.info.takeIf { state.videoId == videoId }
    val qualities = info?.playableQualities().orEmpty()
    val selected = qualities.firstOrNull { it.label == quality }

    LaunchedEffect(videoId, account.userId, account.generation) {
        if (account.loggedIn) vm.loadPreview(videoId)
    }
    LaunchedEffect(info) {
        if (info != null) quality = info.preferredQuality(quality)
    }
    LaunchedEffect(selected?.url, replayVersion) {
        selected?.url?.let { url ->
            val resumeAt = if (player.mediaItemCount > 0) player.currentPosition else position
            val resumePlay = if (player.mediaItemCount > 0) player.playWhenReady else playing
            player.setMediaItem(MediaItem.fromUri(url), resumeAt.coerceAtLeast(0))
            player.prepare()
            player.playWhenReady = resumePlay
            playerError = null
        }
    }
    LaunchedEffect(state.loading, state.error) {
        if (!state.loading && state.error != null) renewing = false
        if (!state.loading && state.info != null && playerError != null && renewing) replayVersion++
    }
    DisposableEffect(player, lifecycleOwner) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                playerError = "播放失败，可刷新播放信息后重试"
                if (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && !renewing) {
                    // 签名过期重取 play-info,选中的档位及播放位置继续保留。
                    renewing = true
                    vm.loadPreview(videoId)
                }
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) { renewing = false; playerError = null }
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                position = player.currentPosition
                playing = player.playWhenReady
                player.pause()
            }
        }
        player.addListener(listener)
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            position = player.currentPosition
            playing = player.playWhenReady
            player.removeListener(listener)
            lifecycleOwner.lifecycle.removeObserver(observer)
            player.release()
        }
    }

    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("作者预览", style = MaterialTheme.typography.headlineSmall)
        Text(title, style = MaterialTheme.typography.titleMedium)
        if (state.loading) CircularProgressIndicator()
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        info?.let {
            Text(videoStatusLabel(it.status), color = MaterialTheme.colorScheme.primary)
            if (qualities.isEmpty()) Text("暂无就绪档位，视频可能仍在处理中，请稍后刷新。")
        }
        if (qualities.isNotEmpty()) {
            AndroidView(
                factory = { ctx -> PlayerView(ctx).apply { this.player = player } },
                update = { it.player = player },
                modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f),
            )
            Text("清晰度", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                qualities.forEach { rendition ->
                    FilterChip(
                        selected = quality == rendition.label,
                        onClick = { position = player.currentPosition; playing = player.playWhenReady; quality = rendition.label },
                        label = { Text(rendition.label) },
                    )
                }
            }
        }
        playerError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        TextButton(onClick = { renewing = true; vm.loadPreview(videoId) }, enabled = !state.loading) { Text("刷新播放信息 / 重试") }
        if (info?.status == "published") {
            OutlinedButton(onClick = { sharePublishedVideo(context, baseUrl, videoId) }, modifier = Modifier.fillMaxWidth()) { Text("分享公开链接") }
        }
        if (info?.status == "rejected") {
            OutlinedButton(onClick = { appeal = true }, enabled = videoId !in actions.busyIds, modifier = Modifier.fillMaxWidth()) { Text("申诉重新送审") }
        }
        if (!appeal) actions.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        actions.message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("返回我的视频") }
    }
    if (appeal) AppealConfirmation(
        title, videoId in actions.busyIds, actions.error,
        onDismiss = { appeal = false }, onConfirm = { vm.appealVideo(videoId) { appeal = false } },
    )
}
