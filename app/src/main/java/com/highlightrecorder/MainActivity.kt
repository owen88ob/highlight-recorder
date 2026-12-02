package com.highlightrecorder

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.highlightrecorder.service.RecordingService
import com.highlightrecorder.data.VideoItem
import com.highlightrecorder.ui.HomeScreen
import com.highlightrecorder.ui.LibraryScreen
import com.highlightrecorder.ui.MainViewModel
import com.highlightrecorder.ui.OnboardingScreen
import com.highlightrecorder.ui.SettingsScreen
import com.highlightrecorder.ui.TrashScreen
import com.highlightrecorder.ui.VideoPlayerScreen
import com.highlightrecorder.ui.community.AccountScreen
import com.highlightrecorder.ui.community.MyVideosScreen
import com.highlightrecorder.ui.community.NotificationsScreen
import com.highlightrecorder.ui.community.UploadScreen
import android.net.Uri
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.Saver
import com.highlightrecorder.ui.community.CommunityViewModel
import com.highlightrecorder.ui.community.CommunityVideoScreen
import com.highlightrecorder.ui.community.LogoutConfirmation
import com.highlightrecorder.ui.theme.HighlightRecorderTheme

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_ROUTE = "extra_route"
        @Volatile
        var isResumed: Boolean = false
            private set
    }

    private var pendingRoute by mutableStateOf<String?>(null)
    private var pendingAuthorizationNotice by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleRouteIntent(intent)
        mountContent()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleRouteIntent(intent)
    }

    private fun handleRouteIntent(intent: Intent?) {
        if (intent == null || (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val target = intent.getStringExtra(EXTRA_ROUTE)
        if (target in setOf("home", "library", "settings")) {
            pendingRoute = target
            intent.removeExtra(EXTRA_ROUTE)
        }
    }

    /**
     * 部分 ROM(HyperOS 等)在外部 Activity(录屏授权弹窗/浏览器/播放器)往返后,
     * ComposeView 可能丢失,整页只剩窗口底色(深色灰屏/浅色白屏)。
     * onResume 时发现内容为空则重新挂载。
     */
    override fun onResume() {
        super.onResume()
        isResumed = true
        RecordingService.consumeAuthorizationNotice()?.let { pendingAuthorizationNotice = it }
        val content = findViewById<android.view.ViewGroup>(android.R.id.content)
        if (content.childCount == 0) {
            com.highlightrecorder.data.FileLogger.log("MainActivity", "content view lost, remounting")
            mountContent()
        }
    }

    override fun onPause() {
        isResumed = false
        super.onPause()
    }

    private fun mountContent() {
        setContent {
            val vm: MainViewModel = viewModel()
            val community: CommunityViewModel = viewModel()
            val account by community.account.collectAsStateWithLifecycle()
            val settings by vm.settings.collectAsStateWithLifecycle()
            HighlightRecorderTheme(
                accentName = settings.themeColor,
                themeMode = settings.themeMode,
            ) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    // 不用 navigation-compose:其预测式返回转场在 Android 15(强制开启,
                    // manifest 无法关闭)慢手势下会把导航栈掏空,整页只剩窗口底色。
                    // 本应用只有 5 个页面,状态机式导航足够且返回行为完全可控。
                    var route by rememberSaveable {
                        mutableStateOf(if (vm.onboarded.value) "home" else "onboarding")
                    }
                    // 待上传的本地视频(视频库点「上传到社区」带过来)
                    var uploadItem by rememberSaveable(stateSaver = LocalVideoSaver) { mutableStateOf<VideoItem?>(null) }
                    var watchItem by rememberSaveable(stateSaver = LocalVideoSaver) { mutableStateOf<VideoItem?>(null) }
                    var watchPlaylist by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
                    var communityOrigin by rememberSaveable { mutableStateOf("home") }
                    var accountOrigin by rememberSaveable { mutableStateOf("home") }
                    var previewId by rememberSaveable { mutableStateOf<Int?>(null) }
                    var previewTitle by rememberSaveable { mutableStateOf("") }
                    var confirmExit by rememberSaveable { mutableStateOf(false) }

                    val goBack: () -> Unit = {
                        route = when (route) {
                            "trash" -> "library"
                            "account" -> accountOrigin
                            "notifications" -> "account"
                            "myvideos" -> communityOrigin
                            "communitywatch" -> { community.closePreview(); "myvideos" }
                            "upload", "watch" -> "library"
                            else -> "home"
                        }
                    }
                    BackHandler {
                        if (route == "home" || route == "onboarding") confirmExit = true else goBack()
                    }
                    if (confirmExit) {
                        AlertDialog(
                            onDismissRequest = { confirmExit = false },
                            title = { Text("退出应用？") },
                            text = { Text("确认关闭当前应用界面？正在进行的后台录制和上传会按原状态继续。") },
                            confirmButton = { TextButton(onClick = { confirmExit = false; finish() }) { Text("确认退出") } },
                            dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("取消") } },
                        )
                    }
                    LogoutConfirmation(community)

                    LaunchedEffect(pendingRoute, vm.onboarded.value) {
                        val target = pendingRoute ?: return@LaunchedEffect
                        pendingRoute = null
                        if (!vm.onboarded.value || route == "onboarding") return@LaunchedEffect
                        confirmExit = false
                        uploadItem = null
                        watchItem = null
                        watchPlaylist = emptyList()
                        if (route == "communitywatch") community.closePreview()
                        route = target
                    }

                    LaunchedEffect(account.hydrated, account.loggedIn, route) {
                        if (account.hydrated && !account.loggedIn && route in setOf("myvideos", "communitywatch")) {
                            community.closePreview()
                            accountOrigin = communityOrigin
                            route = "account"
                        }
                    }

                    // 前后台切换时刷新权限状态(从系统设置返回后自动检测)
                    val lifecycleOwner = LocalLifecycleOwner.current
                    DisposableEffect(lifecycleOwner) {
                        val observer = LifecycleEventObserver { _, event ->
                            if (event == Lifecycle.Event.ON_RESUME) vm.refreshPermissions()
                        }
                        lifecycleOwner.lifecycle.addObserver(observer)
                        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                    }

                    // MediaProjection 系统同意弹窗(每次开始录制都需确认,Android 14+ 强制)
                    val projectionLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.StartActivityForResult(),
                    ) { result ->
                        val fullGameOnly = vm.consumePendingFullGameOnly()
                        if (com.highlightrecorder.BuildConfig.DEBUG) {
                            val data = result.data
                            val extras = data?.extras?.keySet()?.sorted()?.joinToString(",") ?: "none"
                            com.highlightrecorder.data.FileLogger.log(
                                "MainActivity",
                                "projection consent result=${result.resultCode} fullGameOnly=$fullGameOnly requestedSingleApp=${vm.settings.value.captureSingleApp} keys=$extras",
                            )
                        }
                        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                            ContextCompat.startForegroundService(
                                this,
                                RecordingService.startIntent(
                                    this, result.resultCode, result.data!!, fullGameOnly,
                                ),
                            )
                        }
                    }
                    val requestProjection: (Boolean) -> Unit = { fullGameOnly ->
                        vm.pendingFullGameOnly = fullGameOnly
                        val mpm = getSystemService(MediaProjectionManager::class.java)
                        val intent = if (Build.VERSION.SDK_INT >= 34) {
                            // Android 14+ 支持录制单个应用:在系统弹窗里选,不弹全屏授权
                            // 这样录出的视频只包含目标应用,切到桌面/通知栏等内容不会入镜
                            val config = if (vm.settings.value.captureSingleApp) {
                                MediaProjectionConfig.createConfigForUserChoice()
                            } else {
                                MediaProjectionConfig.createConfigForDefaultDisplay()
                            }
                            mpm.createScreenCaptureIntent(config)
                        } else {
                            @Suppress("DEPRECATION")
                            mpm.createScreenCaptureIntent()
                        }
                        projectionLauncher.launch(intent)
                    }

                    pendingAuthorizationNotice?.let { message ->
                        AlertDialog(
                            onDismissRequest = { pendingAuthorizationNotice = null },
                            title = { Text("需要重新授权") },
                            text = { Text(message) },
                            confirmButton = {
                                TextButton(onClick = {
                                    pendingAuthorizationNotice = null
                                    requestProjection(false)
                                }) { Text("重新授权") }
                            },
                            dismissButton = {
                                TextButton(onClick = { pendingAuthorizationNotice = null }) { Text("暂不录制") }
                            },
                        )
                    }

                    when (route) {
                        "onboarding" -> OnboardingScreen(
                            viewModel = vm,
                            onFinished = { route = "home" },
                        )

                        "settings" -> SettingsScreen(
                            viewModel = vm,
                            onBack = { route = "home" },
                            onGoAccount = { communityOrigin = "settings"; accountOrigin = "settings"; route = "account" },
                            onGoMyVideos = { communityOrigin = "settings"; route = "myvideos" },
                        )

                        "library" -> LibraryScreen(
                            viewModel = vm,
                            onBack = { route = "home" },
                            onGoTrash = { route = "trash" },
                            onUpload = { item ->
                                uploadItem = item
                                route = "upload"
                            },
                            onWatch = { item, playlist ->
                                watchItem = item
                                watchPlaylist = playlist
                                route = "watch"
                            },
                        )

                        "account" -> key(account.generation) { AccountScreen(
                            onBack = goBack,
                            onDone = { route = "myvideos" },
                            onLoggedOut = { accountOrigin = communityOrigin; route = "account" },
                            onMessages = { route = "notifications" },
                        ) }

                        "notifications" -> key(account.generation) {
                            NotificationsScreen(onBack = goBack)
                        }

                        "myvideos" -> key(account.generation) { MyVideosScreen(
                            onBack = goBack,
                            onAccount = { accountOrigin = "myvideos"; route = "account" },
                            onWatch = { video ->
                                previewId = video.id
                                previewTitle = video.title
                                route = "communitywatch"
                            },
                        ) }

                        "communitywatch" -> previewId?.let { id ->
                            CommunityVideoScreen(id, previewTitle, onBack = goBack)
                        } ?: LaunchedEffect(Unit) { route = "myvideos" }

                        "upload" -> uploadItem?.let { item ->
                            UploadScreen(
                                item = item,
                                onBack = {
                                    uploadItem = null
                                    route = "library"
                                },
                            )
                        } ?: run { route = "library" }

                        "watch" -> watchItem?.let { item ->
                            VideoPlayerScreen(
                                item = item,
                                playlist = watchPlaylist,
                                onSwitchItem = { nextItem -> watchItem = nextItem },
                                onBack = {
                                    watchItem = null
                                    watchPlaylist = emptyList()
                                    route = "library"
                                },
                            )
                        } ?: run { route = "library" }

                        "trash" -> TrashScreen(onBack = { route = "library" })

                        else -> HomeScreen(
                            viewModel = vm,
                            onRequestStartRecording = { requestProjection(false) },
                            onRequestStartFullGameOnly = { requestProjection(true) },
                            onGoOnboarding = { route = "onboarding" },
                            onGoSettings = { route = "settings" },
                            onGoLibrary = { route = "library" },
                            onGoAccount = {
                                if (account.hydrated) {
                                    communityOrigin = "home"
                                    accountOrigin = "home"
                                    route = if (account.loggedIn) "myvideos" else "account"
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

/** 本地上传/观看路由恢复只保存 MediaStore 标识和元数据。 */
private val LocalVideoSaver = Saver<VideoItem?, List<String>>(
    save = { item ->
        item?.let { listOf(it.id.toString(), it.uri.toString(), it.name, it.durationMs.toString(),
            it.sizeBytes.toString(), it.dateAddedSec.toString(), it.trashedAtMs.toString(), it.filePath.orEmpty(),
            it.sourceKey, it.source.name) }
            ?: emptyList()
    },
    restore = { fields ->
        if (fields.isEmpty()) null else VideoItem(
            id = fields[0].toLong(), uri = Uri.parse(fields[1]), name = fields[2],
            durationMs = fields[3].toLong(), sizeBytes = fields[4].toLong(), dateAddedSec = fields[5].toLong(),
            trashedAtMs = fields[6].toLong(), filePath = fields[7].ifEmpty { null },
            sourceKey = fields.getOrElse(8) { fields[0] },
            source = fields.getOrElse(9) { VideoItem.Source.ALBUM.name }.let {
                runCatching { VideoItem.Source.valueOf(it) }.getOrDefault(VideoItem.Source.ALBUM)
            },
        )
    },
)
