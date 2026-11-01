package com.highlightrecorder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.highlightrecorder.data.SettingsHolder
import com.highlightrecorder.service.RecordingService
import com.highlightrecorder.ui.community.CommunityViewModel

@Composable
fun HomeScreen(
    viewModel: MainViewModel,
    onRequestStartRecording: () -> Unit,
    onGoOnboarding: () -> Unit,
    onGoSettings: () -> Unit,
    onGoLibrary: () -> Unit,
    onGoAccount: () -> Unit,
) {
    val state by viewModel.recordingState.collectAsState()
    val buffered by viewModel.bufferedSeconds.collectAsState()
    val perms by viewModel.permissions.collectAsState()
    val recording = state == RecordingService.State.Recording ||
        state == RecordingService.State.Saving
    val rewind = SettingsHolder.current.rewindSeconds

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text("高光回录", style = MaterialTheme.typography.headlineSmall)
            Text(
                "  by owen88ob",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp, bottom = 2.dp),
            )
            Spacer(Modifier.weight(1f))
            // 右上角账号入口:已登录显示昵称,未登录点按去注册/登录
            AccountChip(onClick = onGoAccount)
        }

        if (!perms.mandatoryOk) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text("有必需权限未授予,录制不可用", color = MaterialTheme.colorScheme.onErrorContainer)
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = onGoOnboarding) { Text("重新引导") }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    when (state) {
                        is RecordingService.State.Recording -> "循环录制中"
                        is RecordingService.State.Saving -> "正在保存…"
                        is RecordingService.State.Error ->
                            "出错: ${(state as RecordingService.State.Error).message}"
                        else -> "未在录制"
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    if (recording) "已缓冲 $buffered 秒 / 最多回录 $rewind 秒"
                    else "开始后将在后台持续缓冲最近 $rewind 秒",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Button(
            onClick = {
                if (recording) viewModel.requestStop() else onRequestStartRecording()
            },
            enabled = perms.mandatoryOk,
            colors = if (recording) {
                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            } else {
                ButtonDefaults.buttonColors()
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            Text(if (recording) "停止录制" else "开始循环录制")
        }

        OutlinedButton(
            onClick = { viewModel.requestSave() },
            enabled = recording,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("立即保存最近 $rewind 秒")
        }

        val overlayOff = SettingsHolder.current.overlayDisabled
        Text(
            if (overlayOff) {
                "提示:悬浮球已隐藏,请从通知栏「保存回放 / 停止」控制录制;悬浮球不会出现在录制的视频里。"
            } else {
                "提示:录制中悬浮球会一直显示,单击悬浮球即可保存,无需回到本页;悬浮球不会出现在录制的视频里。"
            },
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "⚠ 不做这两步,录制可能 2 分钟内被系统杀掉:\n" +
                "① 在最近任务页下滑本 App 卡片锁定后台;\n" +
                "② 长按桌面图标 → 应用信息 → 省电策略 → 设为「无限制」。\n" +
                "投影授权(Android 14+)随进程死亡失效,系统杀后无法自动恢复录制。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )

        Spacer(Modifier.weight(1f))

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onGoSettings, modifier = Modifier.weight(1f)) { Text("设置") }
            OutlinedButton(onClick = onGoLibrary, modifier = Modifier.weight(1f)) { Text("视频库") }
        }
    }
}

/** 主页右上角账号胶囊:已登录显示昵称(带状态点),未登录显示"未登录",点按进入登录/注册页。 */
@Composable
private fun AccountChip(onClick: () -> Unit) {
    val vm: CommunityViewModel = viewModel()
    val account by vm.account.collectAsState()
    val loggedIn = account.loggedIn

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(
                        if (loggedIn) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.outline,
                    ),
            )
            Spacer(Modifier.padding(start = 6.dp))
            Text(
                if (loggedIn) account.username ?: "已登录" else "未登录",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
