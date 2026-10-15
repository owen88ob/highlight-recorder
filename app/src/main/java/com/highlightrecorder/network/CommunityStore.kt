package com.highlightrecorder.network

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.communityStore by preferencesDataStore(name = "community")

/** 社区账号快照(未登录时 userId 为 null)。 */
data class CommunityAccount(
    val userId: Int?,
    val username: String?,
    val email: String?,
) {
    val loggedIn: Boolean get() = userId != null
}

/**
 * 社区相关的本地持久化(DataStore,独立于录制设置):
 * 服务器地址(调试用)、JWT 双 token、账号快照。
 * access 2h / refresh 30d(轮换制),本地只留最新一对(docs/03 §0)。
 */
class CommunityStore(private val context: Context) {

    private object Keys {
        val BASE_URL = stringPreferencesKey("server_base_url")
        val ACCESS = stringPreferencesKey("access_token")
        val REFRESH = stringPreferencesKey("refresh_token")
        val USER_ID = intPreferencesKey("user_id")
        val USERNAME = stringPreferencesKey("username")
        val EMAIL = stringPreferencesKey("email")
    }

    companion object {
        /** 正式服务器;备案前联调在设置页(debug 构建)改成局域网地址 */
        const val DEFAULT_BASE_URL = "https://hrec.top"
    }

    val account: Flow<CommunityAccount> = context.communityStore.data.map { p ->
        val uid = p[Keys.USER_ID]
        CommunityAccount(
            userId = if (uid != null && uid > 0) uid else null,
            username = p[Keys.USERNAME],
            email = p[Keys.EMAIL],
        )
    }

    suspend fun baseUrl(): String =
        context.communityStore.data.first()[Keys.BASE_URL]?.trim()?.ifEmpty { null }
            ?: DEFAULT_BASE_URL

    val baseUrlFlow: Flow<String> = context.communityStore.data.map {
        it[Keys.BASE_URL]?.trim()?.ifEmpty { null } ?: DEFAULT_BASE_URL
    }

    suspend fun setBaseUrl(url: String) {
        context.communityStore.edit { it[Keys.BASE_URL] = url.trim().trimEnd('/') }
    }

    suspend fun accessToken(): String? = context.communityStore.data.first()[Keys.ACCESS]
    suspend fun refreshToken(): String? = context.communityStore.data.first()[Keys.REFRESH]

    /** 登录/刷新成功后保存新 token 对与账号快照 */
    suspend fun saveSession(token: TokenRes) {
        context.communityStore.edit { p ->
            p[Keys.ACCESS] = token.accessToken
            p[Keys.REFRESH] = token.refreshToken
            p[Keys.USER_ID] = token.user.id
            p[Keys.USERNAME] = token.user.username
            token.user.email?.let { p[Keys.EMAIL] = it }
        }
    }

    suspend fun clearSession() {
        context.communityStore.edit { p ->
            p.remove(Keys.ACCESS)
            p.remove(Keys.REFRESH)
            p.remove(Keys.USER_ID)
            p.remove(Keys.USERNAME)
            p.remove(Keys.EMAIL)
        }
    }
}
