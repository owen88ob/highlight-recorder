package com.highlightrecorder.ui

import android.media.MediaCodecList
import android.media.MediaFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.highlightrecorder.data.AudioSource
import com.highlightrecorder.data.needsMic
import com.highlightrecorder.ui.community.CommunityAccountSection
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onGoAccount: () -> Unit,
    onGoMyVideos: () -> Unit,
) {
    val settings by viewModel.settings.collectAsState()

    val hevcSupported = remember {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any {
                it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
            }
        }
    }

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

        // ---- 回退时长 ----
        Section("回退时长: ${settings.rewindSeconds} 秒") {
            Slider(
                value = settings.rewindSeconds.toFloat(),
                onValueChange = { v ->
                    viewModel.updateSettings { it.copy(rewindSeconds = (v / 15).roundToInt() * 15) }
                },
                valueRange = 15f..300f,
            )
            val memMb = settings.videoBitrateBps / 8L * (settings.rewindSeconds + 2) / 1_000_000
            val valveMb = minOf(768, maxOf(300, memMb * 3 / 2))
            Text("缓冲内存预估: 约 ${memMb} MB(码率 × 时长;激烈场景码率冲高,超过 ${valveMb}MB 安全阀将自动缩短实际缓冲时长)", style = MaterialTheme.typography.bodySmall)
        }

        // ---- 分辨率 ----
        Section("分辨率") {
            ChipRow(
                options = listOf(
                    0 to "跟随屏幕", 720 to "720p", 1080 to "1080p",
                    1440 to "2K", 2160 to "4K",
                ),
                selected = settings.resolutionShortEdge,
            ) { v -> viewModel.updateSettings { it.copy(resolutionShortEdge = v) } }
            Text(
                "游戏场景建议 720p/1080p;2K/4K 与「跟随屏幕」开销大,需配合高码率," +
                    "设备不支持时会自动降到编码器上限",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // ---- 帧率 ----
        Section("帧率") {
            ChipRow(
                options = listOf(
                    30 to "30 fps", 60 to "60 fps", 90 to "90 fps", 120 to "120 fps",
                ),
                selected = settings.frameRate,
            ) { v -> viewModel.updateSettings { it.copy(frameRate = v) } }
            Text(
                "90/120 fps 需要屏幕高刷与编码器性能支持,实际帧率以设备能力为准;" +
                    "高帧率建议同步提高码率",
                style = MaterialTheme.typography.bodySmall,
            )
        }

        // ---- 码率 ----
        Section("码率: %.1f Mbps".format(settings.videoBitrateBps / 1_000_000f)) {
            ChipRow(
                options = listOf(4_000_000 to "低", 8_000_000 to "中", 16_000_000 to "高", -1 to "自定义"),
                selected = if (settings.videoBitrateBps in listOf(4_000_000, 8_000_000, 16_000_000)) {
                    settings.videoBitrateBps
                } else {
                    -1
                },
            ) { v ->
                if (v > 0) viewModel.updateSettings { it.copy(videoBitrateBps = v) }
                else viewModel.updateSettings { it.copy(videoBitrateBps = 12_000_000) }
            }
            if (settings.videoBitrateBps !in listOf(4_000_000, 8_000_000, 16_000_000)) {
                Slider(
                    value = settings.videoBitrateBps / 1_000_000f,
                    onValueChange = { v ->
                        viewModel.updateSettings { it.copy(videoBitrateBps = (v * 1_000_000).toInt()) }
                    },
                    valueRange = 1f..60f,
                )
            }
            val perHourMb = settings.videoBitrateBps / 8L * 3600 / 1_000_000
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
            Text("内录仅 Android 10+ 且目标 App 允许时有效;混音时内录不可用则自动退化为纯麦克风", style = MaterialTheme.typography.bodySmall)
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
                            "开始录制时在系统弹窗里选择要录的应用;切出该应用的画面不会入镜"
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
            Text("偏移 ${settings.audioOffsetMs} ms(正数延后声音,负数提前声音)", style = MaterialTheme.typography.bodySmall)
            Slider(
                value = settings.audioOffsetMs.toFloat(),
                onValueChange = { v -> viewModel.updateSettings { it.copy(audioOffsetMs = v.roundToInt()) } },
                valueRange = -500f..500f,
            )
            Text("仅微调音频时间戳,不改变原始音源;下次开始录制时生效", style = MaterialTheme.typography.bodySmall)
        }

        // ---- 主题配色 ----
        Section("主题配色") {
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
                Text("透明度 %.0f%%".format(settings.overlayAlpha * 100), style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = settings.overlayAlpha,
                    onValueChange = { v -> viewModel.updateSettings { it.copy(overlayAlpha = v) } },
                    valueRange = 0f..1f,
                )
                if (settings.overlayAlpha < 0.05f) {
                    Text(
                        "完全透明时悬浮球仍在原位可点,建议提高透明度或改用无悬浮窗模式",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text("大小 %.2fx".format(settings.overlayScale), style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = settings.overlayScale,
                    onValueChange = { v -> viewModel.updateSettings { it.copy(overlayScale = v) } },
                    valueRange = 0.75f..1.5f,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("贴边时半隐藏", modifier = Modifier.weight(1f))
                    Switch(
                        checked = settings.overlayEdgeHide,
                        onCheckedChange = { on -> viewModel.updateSettings { it.copy(overlayEdgeHide = on) } },
                    )
                }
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

        // ---- 回收站 ----
        Section("回收站: ${settings.trashAutoDeleteDays} 天后自动彻底删除") {
            Slider(
                value = settings.trashAutoDeleteDays.toFloat(),
                onValueChange = { v ->
                    viewModel.updateSettings { it.copy(trashAutoDeleteDays = v.roundToInt().coerceIn(1, 90)) }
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
private fun <T> ChipRow(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            FilterChip(
                selected = value == selected,
                onClick = { onSelect(value) },
                label = { Text(label) },
            )
        }
    }
}
