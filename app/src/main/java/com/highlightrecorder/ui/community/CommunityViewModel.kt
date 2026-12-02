package com.highlightrecorder.ui.community

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.highlightrecorder.network.ApiResult
import com.highlightrecorder.network.CaptchaRes
import com.highlightrecorder.network.CommunityAccount
import com.highlightrecorder.network.CommunityRepository
import com.highlightrecorder.network.MyVideoDto
import com.highlightrecorder.network.MyVideosQuery
import com.highlightrecorder.network.VideoSearchField
import com.highlightrecorder.network.USERNAME_REGEX
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 同一个 Activity 共用账号与作者数据;网络在 IO,状态和导航回调在 Main。 */
class CommunityViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = CommunityRepository(app)
    private val _account = MutableStateFlow(CommunityAccount(null, null, null, hydrated = false))
    val account: StateFlow<CommunityAccount> = _account.asStateFlow()
    val baseUrl = MutableStateFlow("https://hrec.top")
    val captcha = MutableStateFlow<CaptchaRes?>(null)
    val submitting = MutableStateFlow(false)
    val loggingOut = MutableStateFlow(false)
    val error = MutableStateFlow<String?>(null)
    val info = MutableStateFlow<String?>(null)
    val logoutRequested = MutableStateFlow(false)

    val videos = MutableStateFlow(MyVideosUiState())
    val notifications = MutableStateFlow(NotificationsUiState())
    val preview = MutableStateFlow(VideoPreviewState())
    val videoActions = MutableStateFlow(VideoActionsState())
    private val listGate = VideoRequestGate()
    private val previewGate = VideoRequestGate()
    private var listJob: Job? = null
    private var notificationJob: Job? = null
    private var previewJob: Job? = null
    private val actionJobs = mutableMapOf<Int, Job>()
    private var afterLogout: (() -> Unit)? = null
    private var accountKey = VideoAccountKey(null, -1)

    init {
        viewModelScope.launch {
            repo.account.collect { next ->
                val key = VideoAccountKey(next.userId, next.generation)
                if (accountKey != key) {
                    accountKey = key
                    clearVideoData(key)
                    logoutRequested.value = false
                    afterLogout = null
                }
                _account.value = next
            }
        }
        viewModelScope.launch { repo.baseUrlFlow.collect { baseUrl.value = it } }
    }

    private fun clearVideoData(key: VideoAccountKey = accountKey) {
        listGate.switchOwner(key)
        listGate.invalidate()
        previewGate.switchOwner(key)
        previewGate.invalidate()
        listJob?.cancel()
        notificationJob?.cancel()
        previewJob?.cancel()
        actionJobs.values.toList().forEach { it.cancel() }
        actionJobs.clear()
        videos.value = MyVideosUiState()
        notifications.value = NotificationsUiState()
        preview.value = VideoPreviewState()
        videoActions.value = VideoActionsState()
    }

    fun refreshCaptcha() {
        viewModelScope.launch {
            try {
                when (val r = withContext(Dispatchers.IO) { repo.getCaptcha() }) {
                    is ApiResult.Ok -> captcha.value = r.value
                    is ApiResult.Err -> error.value = r.message
                }
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) { error.value = "加载验证码失败,请检查网络后重试" }
        }
    }

    fun login(email: String, password: String, onSuccess: () -> Unit) = submit {
        when (val r = withContext(Dispatchers.IO) { repo.login(email.trim(), password) }) {
            is ApiResult.Ok -> {
                // 持久化已完成,等待共享账号水合后再导航,避免列表按旧账号发请求。
                account.first { it.hydrated && it.userId == r.value.id }
                onSuccess()
            }
            is ApiResult.Err -> error.value = r.message
        }
    }

    fun register(email: String, code: String, username: String, password: String, password2: String, onSuccess: () -> Unit) {
        when {
            !USERNAME_REGEX.matches(username) -> { error.value = "用户名需为 2–16 位中文、字母、数字或下划线"; return }
            !Regex("^(?=.*[A-Za-z])(?=.*\\d).{8,}$").matches(password) -> { error.value = "密码至少 8 位,且需同时包含字母和数字"; return }
            password != password2 -> { error.value = "两次输入的密码不一致"; return }
        }
        submit {
            when (val r = withContext(Dispatchers.IO) { repo.register(email.trim(), code.trim(), username.trim(), password) }) {
                is ApiResult.Ok -> { info.value = "注册成功,请登录"; onSuccess() }
                is ApiResult.Err -> error.value = r.message
            }
        }
    }

    fun sendEmailCode(captchaId: String, captchaText: String, email: String, onSent: () -> Unit) = submit {
        when (val r = withContext(Dispatchers.IO) { repo.sendEmailCode(captchaId, captchaText.trim(), email.trim()) }) {
            is ApiResult.Ok -> { info.value = "验证码已发送,30 分钟内有效"; onSent() }
            is ApiResult.Err -> { error.value = r.message; refreshCaptcha() }
        }
    }

    fun requestLogout(onSuccess: () -> Unit) {
        if (loggingOut.value || !account.value.loggedIn) return
        error.value = null
        afterLogout = onSuccess
        logoutRequested.value = true
    }

    fun cancelLogout() {
        if (loggingOut.value) return
        logoutRequested.value = false
        afterLogout = null
    }

    fun confirmLogout() {
        if (!logoutRequested.value || loggingOut.value) return
        val owner = accountKey
        val callback = afterLogout
        loggingOut.value = true
        error.value = null
        viewModelScope.launch {
            try {
                when (val r = withContext(Dispatchers.IO) { repo.logout() }) {
                    is ApiResult.Ok -> {
                        clearVideoData()
                        logoutRequested.value = false
                        afterLogout = null
                        account.first { it.hydrated && !it.loggedIn }
                        callback?.invoke()
                    }
                    is ApiResult.Err -> if (owner == accountKey) error.value = r.message
                }
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) { if (owner == accountKey) error.value = "退出登录失败,请稍后重试"
            } finally { loggingOut.value = false }
        }
    }

    fun setBaseUrl(url: String) {
        viewModelScope.launch { withContext(Dispatchers.IO) { repo.setBaseUrl(url) } }
    }

    fun searchMyVideos(q: String, searchField: VideoSearchField) {
        if (!account.value.hydrated || !account.value.loggedIn || loggingOut.value) return
        listJob?.cancel()
        listGate.invalidate()
        videos.value = videos.value.forQuery(MyVideosQuery(q, searchField))
        loadMyVideos()
    }

    fun loadMyVideos(refresh: Boolean = true) {
        if (!account.value.hydrated || !account.value.loggedIn || loggingOut.value) return
        val state = videos.value
        if (!refresh && (state.loading || state.data == null)) return
        val old = state.data
        if (!refresh && old != null && old.items.size >= old.total) return
        listJob?.cancel()
        val stamp = listGate.next()
        val page = if (refresh) 1 else (old?.page ?: 0) + 1
        videos.value = state.copy(loading = true, error = null, failedPage = null)
        listJob = viewModelScope.launch {
            try {
                when (val r = withContext(Dispatchers.IO) {
                    repo.myVideos(page, q = state.query.q, searchField = state.query.searchField)
                }) {
                    is ApiResult.Ok -> if (listGate.accepts(stamp)) {
                        videos.value = state.loaded(r.value, refresh)
                    }
                    is ApiResult.Err -> if (listGate.accepts(stamp)) videos.value = videos.value.copy(loading = false, error = r.message, failedPage = page)
                }
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) {
                if (listGate.accepts(stamp)) videos.value = videos.value.copy(loading = false, error = "加载失败,请检查网络后重试", failedPage = page)
            }
        }
    }

    /** 站内消息分页；互动通知与审核结果共用同一接口。 */
    fun loadNotifications(refresh: Boolean = true) {
        if (!account.value.hydrated || !account.value.loggedIn || loggingOut.value) return
        val state = notifications.value
        if (!refresh && (state.loading || state.items.size >= state.total)) return
        notificationJob?.cancel()
        val owner = accountKey
        val page = if (refresh) 1 else state.page + 1
        notifications.value = state.copy(loading = true, error = null)
        notificationJob = viewModelScope.launch {
            try {
                when (val r = withContext(Dispatchers.IO) { repo.notifications(page) }) {
                    is ApiResult.Ok -> if (owner == accountKey) {
                        val merged = if (page == 1) r.value.items.distinctBy { it.id }
                            else (notifications.value.items + r.value.items).distinctBy { it.id }
                        notifications.value = NotificationsUiState(
                            items = merged, total = r.value.total, unreadCount = r.value.unreadCount,
                            loading = false, page = page,
                        )
                    }
                    is ApiResult.Err -> if (owner == accountKey) {
                        notifications.value = notifications.value.copy(loading = false, error = r.message)
                    }
                }
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) {
                if (owner == accountKey) {
                    notifications.value = notifications.value.copy(loading = false, error = "加载消息失败,请检查网络后重试")
                }
            }
        }
    }

    /** 点开消息即本地标已读并静默同步；未读数不回退到下一条消息。 */
    fun markNotificationRead(id: Int) {
        val state = notifications.value
        val target = state.items.firstOrNull { it.id == id } ?: return
        if (target.read) return
        notifications.value = state.copy(
            items = state.items.map { if (it.id == id) it.copy(read = true) else it },
            unreadCount = (state.unreadCount - 1).coerceAtLeast(0),
        )
        viewModelScope.launch {
            withContext(Dispatchers.IO) { repo.markNotificationRead(id) }
        }
    }

    fun deleteVideo(video: MyVideoDto, onSuccess: () -> Unit) = videoAction(video.id) {
        when (val r = withContext(Dispatchers.IO) { repo.deleteVideo(video.id) }) {
            is ApiResult.Ok -> {
                if (!r.value.deleted || r.value.videoId != video.id) return@videoAction "删除响应异常,请刷新后确认"
                // 删除改变分页边界,总是回到第 1 页;禁止继续追加旧页。
                listJob?.cancel()
                listGate.invalidate()
                videos.value = MyVideosUiState(query = videos.value.query)
                if (preview.value.videoId == video.id) closePreview()
                videoActions.value = videoActions.value.copy(message = "已删除《${video.title}》")
                onSuccess()
                loadMyVideos()
                null
            }
            is ApiResult.Err -> r.message
        }
    }

    fun appealVideo(videoId: Int, onSuccess: () -> Unit) = videoAction(videoId) {
        when (val r = withContext(Dispatchers.IO) { repo.appealVideo(videoId) }) {
            is ApiResult.Ok -> {
                val data = videos.value.data
                if (data != null) videos.value = videos.value.copy(data = data.copy(items = data.items.map {
                    if (it.id == videoId) it.copy(status = r.value.status, rejectReason = null) else it
                }))
                val current = preview.value
                if (current.videoId == videoId) preview.value = current.copy(info = current.info?.copy(status = r.value.status))
                videoActions.value = videoActions.value.copy(message = "申诉已受理,视频已重新送审")
                onSuccess()
                loadMyVideos()
                null
            }
            is ApiResult.Err -> r.message
        }
    }

    private fun videoAction(videoId: Int, block: suspend () -> String?) {
        if (!account.value.loggedIn || loggingOut.value || videoId in videoActions.value.busyIds) return
        val owner = accountKey
        videoActions.value = videoActions.value.copy(busyIds = videoActions.value.busyIds + videoId, error = null, message = null)
        actionJobs[videoId] = viewModelScope.launch {
            try {
                val message = block()
                if (owner == accountKey && message != null) videoActions.value = videoActions.value.copy(error = message)
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) { if (owner == accountKey) videoActions.value = videoActions.value.copy(error = "操作失败,请检查网络后重试")
            } finally {
                if (owner == accountKey) {
                    videoActions.value = videoActions.value.copy(busyIds = videoActions.value.busyIds - videoId)
                    actionJobs.remove(videoId)
                }
            }
        }
    }

    fun loadPreview(videoId: Int) {
        if (!account.value.loggedIn) return
        previewJob?.cancel()
        val stamp = previewGate.next()
        val previous = preview.value.takeIf { it.videoId == videoId }?.info
        preview.value = VideoPreviewState(videoId, previous, loading = true)
        previewJob = viewModelScope.launch {
            try {
                when (val r = withContext(Dispatchers.IO) { repo.playInfo(videoId) }) {
                    is ApiResult.Ok -> if (previewGate.accepts(stamp)) preview.value = VideoPreviewState(videoId, r.value)
                    is ApiResult.Err -> if (previewGate.accepts(stamp)) preview.value = VideoPreviewState(videoId, previous, error = r.message)
                }
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) {
                if (previewGate.accepts(stamp)) preview.value = VideoPreviewState(videoId, previous, error = "播放信息加载失败,请重试")
            }
        }
    }

    fun closePreview() { previewJob?.cancel(); previewGate.invalidate(); preview.value = VideoPreviewState() }

    private fun submit(block: suspend () -> Unit) {
        if (submitting.value || loggingOut.value) return
        submitting.value = true
        error.value = null
        info.value = null
        viewModelScope.launch {
            try { block()
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) { error.value = "操作失败,请重试"
            } finally { submitting.value = false }
        }
    }
}
