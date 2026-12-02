package com.highlightrecorder.ui

import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.highlightrecorder.data.SettingsHolder
import com.highlightrecorder.service.RecordingService
import com.highlightrecorder.service.RecordingService.CaptureStatus
import com.highlightrecorder.service.RecordingService.FullGameStatus
import com.highlightrecorder.service.RecordingService.SaveStatus
import com.highlightrecorder.ui.MainViewModel.PermissionSnapshot
import com.highlightrecorder.ui.community.CommunityViewModel

@Composable
fun HomeScreen(
    viewModel: MainViewModel,
    onRequestStartRecording: () -> Unit,
    onRequestStartFullGameOnly: () -> Unit = {},
    onGoOnboarding: () -> Unit,
    onGoSettings: () -> Unit,
    onGoLibrary: () -> Unit,
    onGoAccount: () -> Unit,
) {
    val state by viewModel.recordingState.collectAsState()
    val save by viewModel.saveStatus.collectAsState()
    val fullGame by viewModel.fullGameStatus.collectAsState()
    val buffered by viewModel.bufferedSeconds.collectAsState()
    val capture by viewModel.captureStatus.collectAsState()
    val perms by viewModel.permissions.collectAsState()
    val recording = state == RecordingService.State.Recording ||
        state == RecordingService.State.Saving
    val rewind = SettingsHolder.current.rewindSeconds
    val overlayOff = SettingsHolder.current.overlayDisabled

    val handleFullGameToggle = {
        if (!recording) {
            onRequestStartFullGameOnly()
        } else {
            viewModel.requestFullGame(!fullGame.active)
        }
    }

    val configuration = LocalConfiguration.current
    // 宽屏模式：宽度>=600dp（如平板横屏/竖屏）或者横屏宽度>=560dp（手机横屏），采用双栏高效排版
    val isLandscapeWide = configuration.screenWidthDp >= 600 ||
        (configuration.screenWidthDp >= 560 && configuration.screenWidthDp > configuration.screenHeightDp)

    if (isLandscapeWide) {
        HomeScreenLandscape(
            state = state,
            save = save,
            fullGame = fullGame,
            buffered = buffered,
            capture = capture,
            perms = perms,
            recording = recording,
            rewind = rewind,
            overlayOff = overlayOff,
            onRequestStartRecording = onRequestStartRecording,
            onStopRecording = { viewModel.requestStop() },
            onRequestSave = { viewModel.requestSave() },
            onRequestFullGame = handleFullGameToggle,
            onGoOnboarding = onGoOnboarding,
            onGoSettings = onGoSettings,
            onGoLibrary = onGoLibrary,
            onGoAccount = onGoAccount,
        )
    } else {
        HomeScreenCompact(
            state = state,
            save = save,
            fullGame = fullGame,
            buffered = buffered,
            capture = capture,
            perms = perms,
            recording = recording,
            rewind = rewind,
            overlayOff = overlayOff,
            screenWidthDp = configuration.screenWidthDp,
            onRequestStartRecording = onRequestStartRecording,
            onStopRecording = { viewModel.requestStop() },
            onRequestSave = { viewModel.requestSave() },
            onRequestFullGame = handleFullGameToggle,
            onGoOnboarding = onGoOnboarding,
            onGoSettings = onGoSettings,
            onGoLibrary = onGoLibrary,
            onGoAccount = onGoAccount,
        )
    }
}

/** 横屏双栏排版：左侧常驻核心控制台（高度紧凑无需滚动），右侧独立平滑滚动展示说明与账号信息。 */
@Composable
private fun HomeScreenLandscape(
    state: RecordingService.State,
    save: SaveStatus,
    fullGame: FullGameStatus,
    buffered: Int,
    capture: CaptureStatus,
    perms: PermissionSnapshot,
    recording: Boolean,
    rewind: Int,
    overlayOff: Boolean,
    onRequestStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onRequestSave: () -> Unit,
    onRequestFullGame: () -> Unit,
    onGoOnboarding: () -> Unit,
    onGoSettings: () -> Unit,
    onGoLibrary: () -> Unit,
    onGoAccount: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(horizontal = 20.dp, vertical = 10.dp),
    ) {
        // === 顶层全宽标题栏（左：标题+署名，右：账号胶囊，严格居中在同一水平线） ===
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("高光回录", style = MaterialTheme.typography.titleLarge)
            Text(
                "  by owen88ob",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp),
            )
            Spacer(Modifier.weight(1f))
            AccountChip(onClick = onGoAccount)
        }

        Spacer(Modifier.height(10.dp))

        // === 中部双栏主体（两栏顶端卡片严格处于同一水平线起跑） ===
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // === 左栏：控制面板（支持平滑滚动，矮屏也不遮挡） ===
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 录制状态卡片（与右侧首个卡片顶端严格对齐）
                RecordingStatusCard(
                    state = state,
                    save = save,
                    fullGame = fullGame,
                    buffered = buffered,
                    capture = capture,
                    rewind = rewind,
                    recording = recording,
                    compact = true,
                )

                // 核心主按钮
                MainRecordButton(
                    recording = recording,
                    mandatoryOk = perms.mandatoryOk,
                    fullGameOnly = fullGame.fullGameOnly,
                    onRequestStart = onRequestStartRecording,
                    onStop = onStopRecording,
                    height = 46.dp,
                )

                // 立即保存按钮
                SaveButton(
                    recording = recording,
                    fullGameOnly = fullGame.fullGameOnly,
                    save = save,
                    rewind = rewind,
                    onSave = onRequestSave,
                    height = 40.dp,
                )

                // 独立整局录制按钮
                FullGameButton(
                    recording = recording,
                    mandatoryOk = perms.mandatoryOk,
                    fullGame = fullGame,
                    onToggle = onRequestFullGame,
                    height = 40.dp,
                )

                Spacer(Modifier.height(4.dp))
            }

            // === 右栏：信息流与指引（支持独立垂直平滑滚动） ===
            Column(
                modifier = Modifier
                    .weight(1.1f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 必需权限缺失提示（如果有）
                if (!perms.mandatoryOk) {
                    PermissionWarningCard(onGoOnboarding = onGoOnboarding)
                }

                // 独立整局说明卡片
                InfoCard(
                    title = if (fullGame.active) (if (fullGame.fullGameOnly) "纯整局录制中(已省电)" else "整局录制中") else "整局复盘说明",
                    content = if (fullGame.active) {
                        if (fullGame.fullGameOnly) "已关闭30s内存环形回录缓冲，零GC压力、显著降低发热卡顿；打完后可自主选择保存或舍弃。"
                        else "独立按 60 秒关键帧安全分段，与精彩回录并行互不干扰；结束后自动合并或询问保存至素材箱。"
                    } else "支持「纯整局模式」(未开录制时直接点击下方按钮启动，不开回录更省电不卡顿)，也支持开启循环回录后按需并行整局。",
                    extra = fullGame.message,
                )

                // 保存结果消息反馈
                if (!save.saving && (!recording || save.success == false)) {
                    save.message?.let { message ->
                        InfoCard(
                            title = "保存反馈",
                            content = message,
                            isError = save.success == false,
                        )
                    }
                }

                // 悬浮球说明
                InfoCard(
                    title = "悬浮球提示",
                    content = if (overlayOff) "悬浮球已隐藏，可通过通知栏保存回放或停止。默认使用触觉和静默通知反馈，录制时不弹成功文字。"
                    else "单击悬浮球保存回放；默认使用触觉和静默通知反馈。整屏录制可能包含悬浮球及可选动画，录游戏可使用系统支持的单应用录制。",
                )

                // 后台保活核心警告
                BatteryOptimizationCard()

                Spacer(Modifier.height(4.dp))
            }
        }

        // === 底部全宽吸底常驻导航栏（两手大拇指左右开弓，完全对称） ===
        Spacer(Modifier.height(8.dp))
        NavigationBottomBar(
            onGoSettings = onGoSettings,
            onGoLibrary = onGoLibrary,
            height = 40.dp,
        )
    }
}

/** 竖屏与悬浮小窗排版：上方内容区域支持垂直平滑滚动，底部导航按钮吸底常驻（彻底解决滑不动、点不到问题）。 */
@Composable
private fun HomeScreenCompact(
    state: RecordingService.State,
    save: SaveStatus,
    fullGame: FullGameStatus,
    buffered: Int,
    capture: CaptureStatus,
    perms: PermissionSnapshot,
    recording: Boolean,
    rewind: Int,
    overlayOff: Boolean,
    screenWidthDp: Int,
    onRequestStartRecording: () -> Unit,
    onStopRecording: () -> Unit,
    onRequestSave: () -> Unit,
    onRequestFullGame: () -> Unit,
    onGoOnboarding: () -> Unit,
    onGoSettings: () -> Unit,
    onGoLibrary: () -> Unit,
    onGoAccount: () -> Unit,
) {
    // 针对极窄悬浮小窗（例如宽<380dp）自适应微调边距，增大内容显示面积
    val isVeryNarrow = screenWidthDp < 380
    val hPadding = if (isVeryNarrow) 12.dp else 20.dp
    val vSpacing = if (isVeryNarrow) 10.dp else 14.dp

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(horizontal = hPadding, vertical = 10.dp),
    ) {
        // === 上方可滚动内容区（彻底解决滑不动） ===
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(vSpacing),
        ) {
            // 顶部标题与账号入口
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "高光回录",
                    style = if (isVeryNarrow) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
                )
                Text(
                    "  by owen88ob",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, bottom = 1.dp),
                )
                Spacer(Modifier.weight(1f))
                AccountChip(onClick = onGoAccount)
            }

            // 权限警示
            if (!perms.mandatoryOk) {
                PermissionWarningCard(onGoOnboarding = onGoOnboarding)
            }

            // 录制状态卡片
            RecordingStatusCard(
                state = state,
                save = save,
                fullGame = fullGame,
                buffered = buffered,
                capture = capture,
                rewind = rewind,
                recording = recording,
                compact = isVeryNarrow,
            )

            // 开始/停止主按钮
            MainRecordButton(
                recording = recording,
                mandatoryOk = perms.mandatoryOk,
                fullGameOnly = fullGame.fullGameOnly,
                onRequestStart = onRequestStartRecording,
                onStop = onStopRecording,
                height = if (isVeryNarrow) 48.dp else 54.dp,
            )

            // 立即保存按钮
            SaveButton(
                recording = recording,
                fullGameOnly = fullGame.fullGameOnly,
                save = save,
                rewind = rewind,
                onSave = onRequestSave,
                height = if (isVeryNarrow) 40.dp else 46.dp,
            )

            // 独立整局录制按钮
            FullGameButton(
                recording = recording,
                mandatoryOk = perms.mandatoryOk,
                fullGame = fullGame,
                onToggle = onRequestFullGame,
                height = if (isVeryNarrow) 40.dp else 46.dp,
            )

            // 整局说明
            Text(
                if (fullGame.active) {
                    if (fullGame.fullGameOnly) "纯整局录制中：已关闭30s内存环形回录缓冲，零GC压力、显著降发热卡顿；打完后可自主选择保存或舍弃。"
                    else "整局录制中：独立按 60 秒关键帧安全分段，与精彩回录并行互不干扰；结束后自动合并或询问保存至素材箱。"
                } else "支持「纯整局模式」(未开录制时直接点击上方整局按钮启动，不开回录更省电不卡顿)，也支持循环回录与整局并行。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            fullGame.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

            // 保存消息
            if (!save.saving && (!recording || save.success == false)) {
                save.message?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (save.success == false) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 悬浮球说明
            Text(
                if (overlayOff) "提示:悬浮球已隐藏，可通过通知栏保存回放或停止。默认使用触觉和静默通知反馈，录制时不弹成功文字。"
                else "提示:单击悬浮球保存回放；默认使用触觉和静默通知反馈。整屏录制可能包含悬浮球及可选动画，录游戏可使用系统支持的单应用录制。",
                style = MaterialTheme.typography.bodySmall,
            )

            // 后台保活核心警告
            BatteryOptimizationCard()

            // 底部预留安全微小间隙，防止内容滑动到底部时贴住吸底导航栏
            Spacer(Modifier.height(6.dp))
        }

        // === 底部常驻导航条（无论小窗多矮永远可见、可点击！） ===
        Spacer(Modifier.height(8.dp))
        NavigationBottomBar(
            onGoSettings = onGoSettings,
            onGoLibrary = onGoLibrary,
            height = if (isVeryNarrow) 40.dp else 46.dp,
        )
    }
}

// --------------------- 细粒度共用 UI 构件 ---------------------

@Composable
private fun RecordingStatusCard(
    state: RecordingService.State,
    save: SaveStatus,
    fullGame: FullGameStatus,
    buffered: Int,
    capture: CaptureStatus,
    rewind: Int,
    recording: Boolean,
    compact: Boolean = false,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = if (compact) 10.dp else 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                when (state) {
                    is RecordingService.State.Recording -> when {
                        capture.awaitingTarget -> "等待返回目标应用"
                        fullGame.fullGameOnly -> "纯整局录制中"
                        save.blocked -> "循环录制中 · 正在取消保存"
                        save.saving -> "循环录制中 · 正在保存"
                        else -> "循环录制中"
                    }
                    is RecordingService.State.Saving -> "正在保存…"
                    is RecordingService.State.Error -> "出错: ${(state as RecordingService.State.Error).message}"
                    else -> "未在录制"
                },
                style = if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                when {
                    recording && capture.awaitingTarget -> "录制会话仍在运行，返回所选应用后继续；系统界面不会入镜"
                    recording && fullGame.fullGameOnly -> "已关闭回录缓冲 · 省电防卡顿 · 已录 ${fullGame.seconds} 秒"
                    recording -> "已缓冲 $buffered 秒 / 最多回录 $rewind 秒"
                    else -> "开启循环回录缓冲最近 $rewind 秒，或下方直接开启纯整局录制"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MainRecordButton(
    recording: Boolean,
    mandatoryOk: Boolean,
    fullGameOnly: Boolean,
    onRequestStart: () -> Unit,
    onStop: () -> Unit,
    height: Dp,
) {
    Button(
        onClick = { if (recording) onStop() else onRequestStart() },
        enabled = if (recording) !fullGameOnly else mandatoryOk,
        colors = if (recording) {
            ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
        } else {
            ButtonDefaults.buttonColors()
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(height),
    ) {
        Text(
            when {
                recording && fullGameOnly -> "正在进行纯整局录制"
                recording -> "停止录制"
                else -> "开始循环录制"
            },
        )
    }
}

@Composable
private fun SaveButton(
    recording: Boolean,
    fullGameOnly: Boolean,
    save: SaveStatus,
    rewind: Int,
    onSave: () -> Unit,
    height: Dp,
) {
    OutlinedButton(
        onClick = onSave,
        enabled = recording && !fullGameOnly && !save.saving && !save.blocked,
        modifier = Modifier
            .fillMaxWidth()
            .height(height),
    ) {
        Text(
            when {
                recording && fullGameOnly -> "纯整局模式未开启回录"
                save.blocked -> "保存任务正在退出，请稍候"
                save.saving -> "正在保存${save.phase?.let { " · $it" }.orEmpty()}"
                else -> "立即保存最近 $rewind 秒"
            },
        )
    }
}

@Composable
private fun FullGameButton(
    recording: Boolean,
    mandatoryOk: Boolean,
    fullGame: FullGameStatus,
    onToggle: () -> Unit,
    height: Dp,
) {
    OutlinedButton(
        onClick = onToggle,
        enabled = if (recording) !fullGame.stopping else (mandatoryOk && !fullGame.stopping),
        modifier = Modifier
            .fillMaxWidth()
            .height(height),
    ) {
        Text(
            when {
                fullGame.stopping -> "正在处理整局录像..."
                fullGame.active -> "结束整局 · ${fullGame.seconds} 秒"
                !recording -> "开始纯整局录制"
                else -> "并行开启整局录制(对局复盘)"
            },
        )
    }
}

@Composable
private fun NavigationBottomBar(
    onGoSettings: () -> Unit,
    onGoLibrary: () -> Unit,
    height: Dp,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(
            onClick = onGoSettings,
            modifier = Modifier
                .weight(1f)
                .height(height),
        ) {
            Text("设置")
        }
        OutlinedButton(
            onClick = onGoLibrary,
            modifier = Modifier
                .weight(1f)
                .height(height),
        ) {
            Text("视频库")
        }
    }
}

@Composable
private fun PermissionWarningCard(onGoOnboarding: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text("有必需权限未授予,录制不可用", color = MaterialTheme.colorScheme.onErrorContainer)
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = onGoOnboarding) { Text("重新引导") }
        }
    }
}

@Composable
private fun InfoCard(
    title: String,
    content: String,
    extra: String? = null,
    isError: Boolean = false,
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isError) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.surfaceVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.labelMedium,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                content,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) MaterialTheme.colorScheme.onErrorContainer
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            extra?.let {
                Spacer(Modifier.height(2.dp))
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isError) MaterialTheme.colorScheme.onErrorContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun BatteryOptimizationCard() {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(
                "⚠ 不做这两步,录制可能 2 分钟内被系统杀掉:",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "① 在最近任务页下滑本 App 卡片锁定后台;\n" +
                    "② 长按桌面图标 → 应用信息 → 省电策略 → 设为「无限制」。\n" +
                    "投影授权(Android 14+)随进程死亡失效,系统杀后无法自动恢复录制。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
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
        onClick = { if (account.hydrated) onClick() },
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
                when {
                    !account.hydrated -> "读取账号…"
                    loggedIn -> account.username ?: "已登录"
                    else -> "未登录"
                },
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 120.dp),
            )
        }
    }
}
