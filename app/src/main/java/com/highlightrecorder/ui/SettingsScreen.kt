package com.highlightrecorder.ui

import android.media.MediaCodecList
import android.media.MediaFormat
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.highlightrecorder.capture.EncodingCaps
import com.highlightrecorder.data.AudioSource
import com.highlightrecorder.data.QualityPreset
import com.highlightrecorder.data.SaveDestination
import com.highlightrecorder.data.ThemeMode
import com.highlightrecorder.data.needsMic
import com.highlightrecorder.ui.community.CommunityAccountSection
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onGoAccount: () -> Unit,
    onGoMyVideos: () -> Unit,
) {
    val settings by viewModel.settings.collectAsState()
    val perms by viewModel.permissions.collectAsState()
    val context = LocalContext.current
    var storageText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        viewModel.refreshPermissions()
    }

    LaunchedEffect(settings.saveDestination) {
        if (settings.saveDestination == SaveDestination.MATERIAL_BOX) {
            storageText = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val (used, free) = com.highlightrecorder.data.MaterialStore.get(context).storageBytes()
                "素材原片占用 %.1f MB · 当前可用 %.1f GB".format(used / 1_048_576.0, free / 1_073_741_824.0)
            }
        }
    }

    val hevcSupported = remember {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any {
                it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
            }
        }
    }

    // 实际下发码率:高码率档(≥16M)按分辨率×有效帧率补足清晰所需(只升不降),低/中档保持用户选择。
    // 与管线 EncodingCaps.effectiveVideoBitrate 同源,设置页显示与内存预估和实际录制一致。
    val effectiveBitrateBps = remember(
        settings.resolutionShortEdge, settings.videoMime, settings.frameRate,
        settings.videoBitrateBps,
    ) { EncodingCaps.effectiveVideoBitrate(context, settings) }

    // 记住用户原本想选的音源,授权回调里恢复,而不是固定切成纯麦克风
    val pendingAudioSource = remember { mutableStateOf<AudioSource?>(null) }
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val wanted = pendingAudioSource.value
        pendingAudioSource.value = null
        if (granted && wanted != null) {
            viewModel.updateSettings { it.copy(audioSource = wanted) }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("设置", style = MaterialTheme.typography.headlineSmall)

        // ---- 画质预设 ----
        val currentPreset = remember(settings.resolutionShortEdge, settings.frameRate, settings.videoBitrateBps) {
            QualityPreset.match(settings.resolutionShortEdge, settings.frameRate, settings.videoBitrateBps)
        }
        Section("画质预设") {
            ChipRow(
                options = QualityPreset.entries.map { it to it.label },
                selected = currentPreset,
            ) { preset ->
                if (preset != QualityPreset.CUSTOM) {
                    viewModel.updateSettings {
                        it.copy(
                            resolutionShortEdge = preset.resolution,
                            frameRate = preset.fps,
                            videoBitrateBps = preset.bitrateBps,
                        )
                    }
                }
            }
            Text(
                when (currentPreset) {
                    QualityPreset.FLUENT -> "【流畅档】跟随屏幕 30fps 4M，低功耗防发热，适合长时间游玩。"
                    QualityPreset.BALANCED -> "【均衡档】跟随屏幕 60fps 8M，1:1 画面直通无GPU缩放，推荐多数游戏日常使用。"
                    QualityPreset.HIGH -> "【高清档】跟随屏幕 60fps 12M，高码率画面细腻清晰。"
                    QualityPreset.EXTREME -> "【极致档】跟随屏幕 60fps 16M，极致画质细节无损。"
                    QualityPreset.CUSTOM -> "【自定义档】当前使用自定义分辨率、帧率或码率组合。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // ---- 回退时长 ----
        var localRewind by remember(settings.rewindSeconds) { mutableIntStateOf(settings.rewindSeconds) }
        Section("回退时长: ${localRewind} 秒") {
            Slider(
                value = localRewind.toFloat(),
                onValueChange = { v ->
                    localRewind = ((v / 15).roundToInt() * 15).coerceIn(15, 300)
                },
                onValueChangeFinished = {
                    viewModel.updateSettings { it.copy(rewindSeconds = localRewind) }
                },
                valueRange = 15f..300f,
                steps = 18,
            )
            val memMb = effectiveBitrateBps / 8L * (localRewind + 2) / 1_000_000
            val valveMb = minOf(768, maxOf(300, memMb * 3 / 2))
            Text("缓冲约 ${memMb} MB（超出上限会自动缩短回录时长）", style = MaterialTheme.typography.bodySmall)
        }

        // ---- 分辨率 ----
        Section("分辨率") {
            ChipRow(
                options = listOf(
                    0 to "跟随屏幕 (最清晰)", 720 to "720p", 1080 to "1080p",
                    1440 to "2K", 2160 to "4K",
                ),
                selected = settings.resolutionShortEdge,
            ) { v -> viewModel.updateSettings { it.copy(resolutionShortEdge = v) } }
            Text(
                "跟随屏幕最清晰，但最耗电发热；想省电凉快选 720p 或 1080p。",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // ---- 帧率 ----
        // 上限 = 屏幕刷新率与编码器声明上限取较小值;高帧率交给用户自选,
        // 仅在说明文案里以中性轻量的一句话提示影响,不设单独开关、不做警告。
        val fpsCap = remember(settings.resolutionShortEdge, settings.videoMime) {
            EncodingCaps.frameRateCap(context, settings)
        }
        val maxFps = EncodingCaps.FRAME_RATE_OPTIONS.lastOrNull { it <= fpsCap } ?: 30
        // 旧版本存过超出当前上限的档位:自动收敛,避免"没有任何档位被选中"。
        LaunchedEffect(maxFps, settings.frameRate) {
            if (settings.frameRate > maxFps) {
                viewModel.updateSettings { it.copy(frameRate = maxFps) }
            }
        }
        Section("帧率(本机最高 $maxFps fps)") {
            ChipRow(
                options = EncodingCaps.FRAME_RATE_OPTIONS.map { it to "$it fps" },
                selected = settings.frameRate,
                isEnabled = { it <= fpsCap },
            ) { v -> viewModel.updateSettings { it.copy(frameRate = v) } }
            Text(
                EncodingCaps.capExplanation(context, settings),
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // ---- 码率 ----
        // 标题显示实际下发码率(高码率档按分辨率补足后),与管线一致,避免"显示 16M 实际录 28M"。
        Section("码率: %.1f Mbps".format(effectiveBitrateBps / 1_000_000f)) {
            ChipRow(
                options = listOf(4_000_000 to "低", 8_000_000 to "中", 16_000_000 to "高", -1 to "自定义"),
                selected = if (settings.videoBitrateBps in listOf(4_000_000, 8_000_000, 16_000_000)) {
                    settings.videoBitrateBps
                } else {
                    -1
                },
            ) { v ->
                if (v > 0) {
                    viewModel.updateSettings { it.copy(videoBitrateBps = v) }
                } else {
                    val restored = settings.customVideoBitrateBps.takeIf { it !in listOf(4_000_000, 8_000_000, 16_000_000) } ?: 12_000_000
                    viewModel.updateSettings { it.copy(videoBitrateBps = restored) }
                }
            }
            if (effectiveBitrateBps > settings.videoBitrateBps) {
                Text(
                    "原画/高分辨率下高码率档已按分辨率自动补足至 %.1f Mbps(每像素码率达标、画面更清晰);低/中档保持你的选择。".format(effectiveBitrateBps / 1_000_000f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (settings.videoBitrateBps !in listOf(4_000_000, 8_000_000, 16_000_000)) {
                val currentMbps = settings.videoBitrateBps / 1_000_000f
                var localBitrateMb by remember(settings.videoBitrateBps) {
                    mutableFloatStateOf(currentMbps)
                }
                var textInput by remember(settings.videoBitrateBps) {
                    mutableStateOf(if (currentMbps % 1f == 0f) currentMbps.toInt().toString() else "%.1f".format(currentMbps))
                }
                val keyboardController = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                var showSuccessBadge by remember { mutableStateOf(false) }

                fun applyBitrate(mbps: Float, showFeedback: Boolean = false) {
                    val clamped = mbps.coerceIn(1f, 100f)
                    val bps = (clamped * 1_000_000).roundToInt()
                    viewModel.updateSettings { it.copy(videoBitrateBps = bps, customVideoBitrateBps = bps) }
                    keyboardController?.hide()
                    if (showFeedback) {
                        val displayVal = if (clamped % 1f == 0f) clamped.toInt().toString() else "%.1f".format(clamped)
                        Toast.makeText(context, "已设置码率为 ${displayVal} Mbps", Toast.LENGTH_SHORT).show()
                        showSuccessBadge = true
                        scope.launch {
                            kotlinx.coroutines.delay(1800)
                            showSuccessBadge = false
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = textInput,
                        onValueChange = { str ->
                            if (str.isEmpty() || str.matches(Regex("""^\d{0,3}(\.\d{0,1})?$"""))) {
                                textInput = str
                            }
                        },
                        label = { Text("自定义码率") },
                        suffix = { Text("Mbps") },
                        singleLine = true,
                        isError = textInput.toFloatOrNull()?.let { it !in 1f..100f } ?: textInput.isNotEmpty(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Decimal,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = { textInput.toFloatOrNull()?.let { applyBitrate(it, showFeedback = true) } },
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { textInput.toFloatOrNull()?.let { applyBitrate(it, showFeedback = true) } },
                        enabled = textInput.toFloatOrNull()?.let { it in 1f..100f } == true,
                    ) {
                        Text(if (showSuccessBadge) "✓ 已设置" else "确定")
                    }
                }

                Slider(
                    value = localBitrateMb,
                    onValueChange = { v ->
                        localBitrateMb = (v * 2).roundToInt() / 2f
                        textInput = if (localBitrateMb % 1f == 0f) localBitrateMb.toInt().toString() else "%.1f".format(localBitrateMb)
                    },
                    onValueChangeFinished = {
                        applyBitrate(localBitrateMb)
                    },
                    valueRange = 1f..100f,
                )
                Text("支持 1 - 100 Mbps 自由设定，可直接输入或滑动微调(实际仍按编码器码率上限钳制)", style = MaterialTheme.typography.bodySmall)
            }
            val perHourMb = effectiveBitrateBps / 8L * 3600 / 1_000_000
            Text("每小时素材约 ${perHourMb} MB(仅缓冲最近片段落盘)", style = MaterialTheme.typography.bodySmall)
        }

        // ---- 编码器 ----
        Section("编码器") {
            ChipRow(
                options = buildList {
                    add("video/avc" to "H.264")
                    if (hevcSupported) add("video/hevc" to "H.265 (HEVC)")
                },
                selected = settings.videoMime,
            ) { v -> viewModel.updateSettings { it.copy(videoMime = v) } }
            if (!hevcSupported) {
                Text("本机不支持 H.265 编码", style = MaterialTheme.typography.bodySmall)
            }
        }

        // ---- 素材存储 ----
        Section("保存位置") {
            ChipRow(
                options = listOf(SaveDestination.MATERIAL_BOX to "素材箱", SaveDestination.ALBUM to "直接保存到相册"),
                selected = settings.saveDestination,
            ) { v -> viewModel.updateSettings { it.copy(saveDestination = v) } }
            Text(
                if (settings.saveDestination == SaveDestination.MATERIAL_BOX) {
                    "素材箱保存在应用私有目录，导出后才进入相册；卸载或清除数据会删除原片。" +
                        (storageText?.let { "\n$it" } ?: "")
                } else "直接保存到系统相册，保存成功即可在相册看到。",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // ---- 整局录制 ----
        Section("整局录制") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("结束整局时弹窗询问保存")
                    Text(
                        "开启后结束时询问是否保存；关闭则自动保存。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.confirmSaveFullGame,
                    onCheckedChange = { on -> viewModel.updateSettings { it.copy(confirmSaveFullGame = on) } },
                )
            }
            if (perms.backgroundStartSupported) {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        Text("后台弹出界面权限(小米/澎湃OS)")
                        Text(
                            "开启后在游戏弹窗点「保存并回软件」可直接自动跳回视频库（位于「其他权限 → 后台弹出界面」）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (perms.backgroundStart) {
                        Text(
                            "已开启",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(PermissionHelper.backgroundStartSettingsIntent(context))
                                }.onFailure {
                                    context.startActivity(PermissionHelper.appSettingsIntent(context))
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        ) { Text("去开启") }
                    }
                }
            }
        }

        // ---- 音频来源 ----
        Section("音频来源") {
            ChipRow(
                options = listOf(
                    AudioSource.INTERNAL to "内录",
                    AudioSource.MIC to "麦克风",
                    AudioSource.INTERNAL_AND_MIC to "内录+麦克风",
                    AudioSource.MUTE to "静音",
                ),
                selected = settings.audioSource,
            ) { v ->
                when {
                    v.needsMic() && !viewModel.permissions.value.mic -> {
                        pendingAudioSource.value = v  // 记住目标音源,授权成功后恢复
                        micLauncher.launch(android.Manifest.permission.RECORD_AUDIO)
                    }
                    else -> viewModel.updateSettings { it.copy(audioSource = v) }
                }
            }
            Text("内录需 Android 10+；不可用时自动改用麦克风。", style = MaterialTheme.typography.bodySmall)
            if (android.os.Build.VERSION.SDK_INT < 29 &&
                (settings.audioSource == AudioSource.INTERNAL || settings.audioSource == AudioSource.INTERNAL_AND_MIC)
            ) {
                Text(
                    "⚠ 本机系统低于 Android 10,不支持内录,录制将无声;请改用「麦克风」",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        // ---- 录制范围 ----
        Section("录制范围") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("只录制单个应用")
                    Text(
                        if (android.os.Build.VERSION.SDK_INT >= 34) {
                            "选择要录的应用；离开该应用时自动暂停。"
                        } else {
                            "需要 Android 14 及以上系统,当前设备仅支持录制整个屏幕"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.captureSingleApp,
                    onCheckedChange = { on -> viewModel.updateSettings { it.copy(captureSingleApp = on) } },
                    enabled = android.os.Build.VERSION.SDK_INT >= 34,
                )
            }
        }

        // ---- 音画同步 ----
        Section("音画同步") {
            var localOffset by remember(settings.audioOffsetMs) { mutableIntStateOf(settings.audioOffsetMs) }
            Text("偏移 ${localOffset} ms(正数延后声音,负数提前声音)", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = localOffset.toFloat(),
                onValueChange = { v ->
                    val raw = (v / 5f).roundToInt() * 5
                    localOffset = if (abs(raw) < 5) 0 else raw.coerceIn(-500, 500)
                },
                onValueChangeFinished = {
                    viewModel.updateSettings { it.copy(audioOffsetMs = localOffset) }
                },
                valueRange = -500f..500f,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedButton(
                    onClick = {
                        val next = (localOffset - 50).coerceIn(-500, 500)
                        localOffset = next
                        viewModel.updateSettings { it.copy(audioOffsetMs = next) }
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f).height(36.dp),
                ) { Text("-50ms", style = MaterialTheme.typography.labelSmall, maxLines = 1) }

                OutlinedButton(
                    onClick = {
                        val next = (localOffset - 5).coerceIn(-500, 500)
                        localOffset = next
                        viewModel.updateSettings { it.copy(audioOffsetMs = next) }
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f).height(36.dp),
                ) { Text("-5ms", style = MaterialTheme.typography.labelSmall, maxLines = 1) }

                OutlinedButton(
                    onClick = {
                        val next = (localOffset + 5).coerceIn(-500, 500)
                        localOffset = next
                        viewModel.updateSettings { it.copy(audioOffsetMs = next) }
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f).height(36.dp),
                ) { Text("+5ms", style = MaterialTheme.typography.labelSmall, maxLines = 1) }

                OutlinedButton(
                    onClick = {
                        val next = (localOffset + 50).coerceIn(-500, 500)
                        localOffset = next
                        viewModel.updateSettings { it.copy(audioOffsetMs = next) }
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.weight(1f).height(36.dp),
                ) { Text("+50ms", style = MaterialTheme.typography.labelSmall, maxLines = 1) }
            }

            Spacer(Modifier.height(6.dp))

            OutlinedButton(
                onClick = {
                    localOffset = 0
                    viewModel.updateSettings { it.copy(audioOffsetMs = 0) }
                },
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp),
                modifier = Modifier.fillMaxWidth().height(36.dp),
            ) {
                Text(
                    if (localOffset == 0) "已对齐归零 (0ms)" else "一键归零 (恢复 0ms)",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            Text("下次录制生效。", style = MaterialTheme.typography.bodySmall)
        }

        // ---- 主题 ----
        // 深浅色与强调色是两件独立的事:前者决定背景/文字,后者只影响强调元素。
        // 合成一组会让用户以为选"深色"就等于换配色。
        Section("主题") {
            Text("深浅外观", style = MaterialTheme.typography.bodySmall)
            ChipRow(
                options = ThemeMode.entries.map { it.value to it.label },
                selected = ThemeMode.from(settings.themeMode).value,
            ) { v -> viewModel.updateSettings { it.copy(themeMode = v) } }

            Spacer(Modifier.height(6.dp))
            Text("配色", style = MaterialTheme.typography.bodySmall)
            ChipRow(
                options = listOf(
                    "highlight_red" to "高光红",
                    "ocean_blue" to "深海蓝",
                    "forest_green" to "森林绿",
                    "violet" to "紫罗兰",
                    "amber" to "琥珀金",
                ),
                selected = settings.themeColor,
            ) { v -> viewModel.updateSettings { it.copy(themeColor = v) } }
        }

        // ---- 悬浮窗手势 ----
        Section("悬浮窗手势") {
            GestureSetting(
                title = "单击",
                value = settings.overlayClickAction,
                onChange = { action -> viewModel.updateSettings { it.copy(overlayClickAction = action) } },
            )
            GestureSetting(
                title = "双击",
                value = settings.overlayDoubleClickAction,
                onChange = { action -> viewModel.updateSettings { it.copy(overlayDoubleClickAction = action) } },
            )
            GestureSetting(
                title = "三击",
                value = settings.overlayTripleClickAction,
                onChange = { action -> viewModel.updateSettings { it.copy(overlayTripleClickAction = action) } },
            )
            GestureSetting(
                title = "长按",
                value = settings.overlayLongPressAction,
                onChange = { action -> viewModel.updateSettings { it.copy(overlayLongPressAction = action) } },
            )
        }

        // ---- 悬浮窗 ----
        Section("悬浮窗外观") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("无悬浮窗模式")
                    Text(
                        "完全不显示悬浮球,用通知栏「保存回放 / 停止」按钮控制录制。需允许 Android 原生通知栏显示本应用通知,否则无法使用此模式",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = settings.overlayDisabled,
                    onCheckedChange = { on -> viewModel.updateSettings { it.copy(overlayDisabled = on) } },
                )
            }
            if (!settings.overlayDisabled) {
                var localAlpha by remember(settings.overlayAlpha) { mutableFloatStateOf(settings.overlayAlpha) }
                Text("透明度 %.0f%%".format(localAlpha * 100), style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = localAlpha,
                    onValueChange = { v ->
                        localAlpha = (v * 100).roundToInt() / 100f
                    },
                    onValueChangeFinished = {
                        viewModel.updateSettings { it.copy(overlayAlpha = localAlpha) }
                    },
                    valueRange = 0f..1f,
                )
                if (localAlpha < 0.05f) {
                    Text(
                        "完全透明时悬浮球仍在原位可点,建议提高透明度或改用无悬浮窗模式",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                var localScale by remember(settings.overlayScale) { mutableFloatStateOf(settings.overlayScale) }
                Text("大小 %.2fx".format(localScale), style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = localScale,
                    onValueChange = { v ->
                        localScale = ((v * 20).roundToInt() / 20f).coerceIn(0.75f, 1.50f)
                    },
                    onValueChangeFinished = {
                        viewModel.updateSettings { it.copy(overlayScale = localScale) }
                    },
                    valueRange = 0.75f..1.5f,
                    steps = 14,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("自动吸边")
                        Text(
                            "松手后吸附到最近的左右边缘；关闭后保留拖动位置",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.overlayAutoSnap,
                        onCheckedChange = { on -> viewModel.updateSettings { it.copy(overlayAutoSnap = on) } },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("保存触觉反馈", modifier = Modifier.weight(1f))
                    Switch(
                        checked = settings.saveHaptics,
                        onCheckedChange = { on -> viewModel.updateSettings { it.copy(saveHaptics = on) } },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("保存视觉反馈")
                        Text(
                            "保存时显示旋转环，成功时短暂显示勾号",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.saveVisualFeedback,
                        onCheckedChange = { on -> viewModel.updateSettings { it.copy(saveVisualFeedback = on) } },
                    )
                }
                Text(
                    "全屏录制时，视觉反馈可能录入视频；干净画面优先，默认关闭。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("图标模式")
                        Text(
                            "开启后显示白色摄像机图标，关闭后可自定义文字",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = settings.overlayIconMode,
                        onCheckedChange = { on -> viewModel.updateSettings { it.copy(overlayIconMode = on) } },
                    )
                }
                if (!settings.overlayIconMode) {
                    Text("悬浮球文字(最多 4 个字,默认“存”)", style = MaterialTheme.typography.bodySmall)
                    androidx.compose.material3.OutlinedTextField(
                        value = settings.overlayLabel,
                        onValueChange = { value ->
                            viewModel.updateSettings { it.copy(overlayLabel = value.take(4).ifBlank { "存" }) }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        // ---- 素材箱自动清理 ----
        Section("素材箱清理: ${if (settings.materialAutoDeleteDays <= 0) "不自动清理" else "${settings.materialAutoDeleteDays} 天后自动清除未导出素材"}") {
            ChipRow(
                options = listOf(
                    15 to "15天",
                    30 to "30天",
                    60 to "60天",
                    0 to "永不",
                ),
                selected = settings.materialAutoDeleteDays,
            ) { days ->
                viewModel.updateSettings { it.copy(materialAutoDeleteDays = days) }
            }
            Text(
                "打完游戏在素材箱中挑选精彩片段点击「导出相册」即可永久保留；超期且未导出的私有素材将自动清理，防止吃满手机存储空间。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // ---- 回收站 ----
        var localTrashDays by remember(settings.trashAutoDeleteDays) { mutableIntStateOf(settings.trashAutoDeleteDays) }
        Section("回收站: ${localTrashDays} 天后自动彻底删除") {
            Slider(
                value = localTrashDays.toFloat(),
                onValueChange = { v ->
                    localTrashDays = v.roundToInt().coerceIn(1, 90)
                },
                onValueChangeFinished = {
                    viewModel.updateSettings { it.copy(trashAutoDeleteDays = localTrashDays) }
                },
                valueRange = 1f..90f,
            )
            Text("视频库删除的视频会先进入回收站,到期自动清理", style = MaterialTheme.typography.bodySmall)
        }

        // ---- 赞助 ----
        SponsorSection()

        // ---- 社区账号(P7:上传/我的社区视频)----
        Section("社区账号") {
            CommunityAccountSection(onGoAccount = onGoAccount, onGoMyVideos = onGoMyVideos)
        }

        Spacer(Modifier.height(4.dp))
        androidx.compose.material3.OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text("返回")
        }

        // 版本号
        val context = LocalContext.current
        val versionName = remember {
            runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull() ?: "unknown"
        }
        Text(
            "高光回录 v$versionName · by owen88ob",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

/** 爱发电赞助档位,点击跳转对应下单页。 */
private data class SponsorTier(
    val emoji: String,
    val name: String,
    val price: String,
    val desc: String,
    val url: String,
)

private val sponsorTiers = listOf(
    SponsorTier(
        "☕", "请杯咖啡", "￥5.00 /月", "感谢您的支持!",
        "https://ifdian.net/order/create?plan_id=46e7342a93ba11f1ab6b5254001e7c00&product_type=0&remark=&affiliate_code=",
    ),
    SponsorTier(
        "🍔", "吃顿好的", "￥15.00 /月", "!!!感谢您的支持~~~",
        "https://ifdian.net/order/create?plan_id=78c5003a93ba11f1bb9f52540025c377&product_type=0&remark=&affiliate_code=",
    ),
    SponsorTier(
        "🚀", "强力发电", "￥50.00 /月", "感谢支持!有任何问题请联系 18022867417@163.com",
        "https://ifdian.net/order/create?plan_id=963e89b093ba11f19e7952540025c377&product_type=0&remark=&affiliate_code=",
    ),
)

@Composable
private fun SponsorSection() {
    val context = LocalContext.current
    Section("赞助作者 owen88ob") {
        Text(
            "高光回录是 GPL-3.0 开源软件,完全免费。如果它帮你留下了精彩瞬间,欢迎请作者喝杯咖啡 ☕",
            style = MaterialTheme.typography.bodySmall,
        )
        sponsorTiers.forEach { tier ->
            Card(
                onClick = {
                    runCatching {
                        context.startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse(tier.url),
                            ),
                        )
                    }
                },
                colors = androidx.compose.material3.CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tier.emoji, style = MaterialTheme.typography.titleLarge)
                    Column(modifier = Modifier
                        .weight(1f)
                        .padding(start = 10.dp)) {
                        Text(tier.name, fontWeight = FontWeight.Bold)
                        Text(tier.desc, style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        tier.price,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun GestureSetting(
    title: String,
    value: com.highlightrecorder.data.OverlayAction,
    onChange: (com.highlightrecorder.data.OverlayAction) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("$title:${value.label}", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { expanded = true }) { Text("更改") }
    }
    if (expanded) {
        AlertDialog(
            onDismissRequest = { expanded = false },
            title = { Text("选择${title}动作") },
            text = {
                Column {
                    com.highlightrecorder.data.OverlayAction.entries.forEach { action ->
                        TextButton(onClick = { onChange(action); expanded = false }) { Text(action.label) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { expanded = false }) { Text("取消") } },
        )
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun <T> ChipRow(
    options: List<Pair<T, String>>,
    selected: T,
    isEnabled: (T) -> Boolean = { true },
    onSelect: (T) -> Unit,
) {
    // 用 FlowRow 而不是 Row:帧率从 4 档增到 7 档后,手机窄屏一行放不下,
    // Row 会把后面的档位挤出屏幕(用户点不到,还以为是没选项)。
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { (value, label) ->
            FilterChip(
                selected = value == selected,
                onClick = { onSelect(value) },
                enabled = isEnabled(value),
                label = { Text(label) },
            )
        }
    }
}
