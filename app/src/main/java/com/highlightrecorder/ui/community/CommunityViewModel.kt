package com.highlightrecorder.ui.community

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.highlightrecorder.network.ApiResult
import com.highlightrecorder.network.CaptchaRes
import com.highlightrecorder.network.CommunityAccount
import com.highlightrecorder.network.CommunityRepository
import com.highlightrecorder.network.MyVideosRes
import com.highlightrecorder.network.USERNAME_REGEX
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** 账号页状态机:form 输入在各 Screen 自己管,这里管"提交中/错误/成功"与账号会话。 */
class CommunityViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = CommunityRepository(app)

    val account: StateFlow<CommunityAccount> = repo.account
        .stateIn(viewModelScope, SharingStarted.Eagerly, CommunityAccount(null, null, null))

    val baseUrl: StateFlow<String> = repo.baseUrlFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, "https://hrec.top")

    var captcha = MutableStateFlow<CaptchaRes?>(null)
    var submitting = MutableStateFlow(false)
    var error = MutableStateFlow<String?>(null)
    var info = MutableStateFlow<String?>(null)

    var myVideos = MutableStateFlow<MyVideosRes?>(null)
    var myVideosLoading = MutableStateFlow(false)

    fun refreshCaptcha() {
        // 网络请求统一走 IO 调度器并兜住异常:进入账号页立即刷新图形码,
        // 在主线程做同步网络调用会直接 NetworkOnMainThreadException 闪退
        viewModelScope.launch(Dispatchers.IO) {
            try {
                when (val r = repo.getCaptcha()) {
                    is ApiResult.Ok -> captcha.value = r.value
                    is ApiResult.Err -> error.value = r.message
                }
            } catch (t: Throwable) {
                error.value = "加载验证码失败,请检查网络后重试"
            }
        }
    }

    fun login(email: String, password: String, onSuccess: () -> Unit) {
        submit {
            when (val r = repo.login(email.trim(), password)) {
                is ApiResult.Ok -> onSuccess()
                is ApiResult.Err -> error.value = r.message
            }
        }
    }

    fun register(
        email: String, code: String, username: String, password: String, password2: String,
        onSuccess: () -> Unit,
    ) {
        // 本地先按服务端同口径校验(用户名正则与后端一致,见 network/CommunityRepository.kt)
        when {
            !USERNAME_REGEX.matches(username) -> {
                error.value = "用户名需为 2–16 位中文、字母、数字或下划线"; return
            }
            !Regex("^(?=.*[A-Za-z])(?=.*\\d).{8,}$").matches(password) -> {
                error.value = "密码至少 8 位,且需同时包含字母和数字"; return
            }
            password != password2 -> {
                error.value = "两次输入的密码不一致"; return
            }
        }
        submit {
            when (val r = repo.register(email.trim(), code.trim(), username.trim(), password)) {
                is ApiResult.Ok -> {
                    info.value = "注册成功,请登录"
                    onSuccess()
                }
                is ApiResult.Err -> error.value = r.message
            }
        }
    }

    fun sendEmailCode(captchaId: String, captchaText: String, email: String, onSent: () -> Unit) {
        submit {
            when (val r = repo.sendEmailCode(captchaId, captchaText.trim(), email.trim())) {
                is ApiResult.Ok -> {
                    info.value = "验证码已发送,30 分钟内有效"
                    onSent()
                }
                is ApiResult.Err -> {
                    error.value = r.message
                    refreshCaptcha() // 图形码一次性,失败必须换新的(docs/02)
                }
            }
        }
    }

    fun logout() {
        viewModelScope.launch(Dispatchers.IO) { runCatching { repo.logout() } }
    }

    fun setBaseUrl(url: String) {
        viewModelScope.launch(Dispatchers.IO) { runCatching { repo.setBaseUrl(url) } }
    }

    fun loadMyVideos(page: Int = 1) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                myVideosLoading.value = true
                when (val r = repo.myVideos(page)) {
                    is ApiResult.Ok -> {
                        val old = if (page == 1) emptyList() else myVideos.value?.items.orEmpty()
                        myVideos.value = r.value.copy(items = old + r.value.items)
                    }
                    is ApiResult.Err -> error.value = r.message
                }
            } catch (t: Throwable) {
                error.value = "加载失败,请检查网络后重试"
            } finally {
                myVideosLoading.value = false
            }
        }
    }

    private fun submit(block: suspend () -> Unit) {
        if (submitting.value) return
        viewModelScope.launch(Dispatchers.IO) {
            submitting.value = true
            error.value = null
            info.value = null
            runCatching { block() }.onFailure { error.value = "操作失败,请重试" }
            submitting.value = false
        }
    }
}
