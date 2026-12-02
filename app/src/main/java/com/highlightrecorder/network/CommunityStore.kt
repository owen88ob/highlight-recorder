package com.highlightrecorder.network

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.communityStore by preferencesDataStore(name = "community")

/** hydrated=false 只用于首次水合前,避免已登录用户被误送登录页。 */
data class CommunityAccount(
    val userId: Int?,
    val username: String?,
    val email: String?,
    val hydrated: Boolean = true,
    val generation: Long = 0,
) {
    val loggedIn: Boolean get() = userId != null
}

internal data class CommunitySession(
    val generation: Long,
    val userId: Int?,
    val accessToken: String?,
    val refreshToken: String?,
)

class CommunityStore(private val context: Context) {
    private object Keys {
        val BASE_URL = stringPreferencesKey("server_base_url")
        val ACCESS = stringPreferencesKey("access_token")
        val REFRESH = stringPreferencesKey("refresh_token")
        val USER_ID = intPreferencesKey("user_id")
        val USERNAME = stringPreferencesKey("username")
        val EMAIL = stringPreferencesKey("email")
        val GENERATION = longPreferencesKey("session_generation")
    }

    companion object { const val DEFAULT_BASE_URL = "https://hrec.top" }

    val account: Flow<CommunityAccount> = context.communityStore.data.map { p ->
        CommunityAccount(
            userId = p[Keys.USER_ID]?.takeIf { it > 0 }, username = p[Keys.USERNAME], email = p[Keys.EMAIL],
            generation = p[Keys.GENERATION] ?: 0,
        )
    }

    suspend fun baseUrl(): String = context.communityStore.data.first()[Keys.BASE_URL]
        ?.trim()?.ifEmpty { null } ?: DEFAULT_BASE_URL

    val baseUrlFlow: Flow<String> = context.communityStore.data.map {
        it[Keys.BASE_URL]?.trim()?.ifEmpty { null } ?: DEFAULT_BASE_URL
    }

    suspend fun setBaseUrl(url: String) {
        context.communityStore.edit { it[Keys.BASE_URL] = url.trim().trimEnd('/') }
    }

    internal suspend fun session(): CommunitySession = context.communityStore.data.first().asSession()
    suspend fun accessToken(): String? = session().accessToken
    suspend fun refreshToken(): String? = session().refreshToken

    /** 比较后保存:过期的登录/refresh 响应不能复活旧账号或覆盖新账号。 */
    internal suspend fun saveSession(token: TokenRes, expected: CommunitySession, refreshing: Boolean = false): Boolean {
        var saved = false
        context.communityStore.edit { p ->
            val current = p.asSession()
            if (current.generation != expected.generation || current.userId != expected.userId ||
                (refreshing && current.refreshToken != expected.refreshToken)) return@edit
            p[Keys.ACCESS] = token.accessToken
            p[Keys.REFRESH] = token.refreshToken
            p[Keys.USER_ID] = token.user.id
            p[Keys.USERNAME] = token.user.username
            if (token.user.email == null) p.remove(Keys.EMAIL) else p[Keys.EMAIL] = token.user.email
            p[Keys.GENERATION] = if (refreshing) expected.generation else expected.generation + 1
            saved = true
        }
        return saved
    }

    internal suspend fun clearSession(expectedGeneration: Long): Boolean {
        var cleared = false
        context.communityStore.edit { p ->
            if ((p[Keys.GENERATION] ?: 0) != expectedGeneration) return@edit
            p.remove(Keys.ACCESS)
            p.remove(Keys.REFRESH)
            p.remove(Keys.USER_ID)
            p.remove(Keys.USERNAME)
            p.remove(Keys.EMAIL)
            p[Keys.GENERATION] = expectedGeneration + 1
            cleared = true
        }
        return cleared
    }

    private fun Preferences.asSession() = CommunitySession(
        generation = this[Keys.GENERATION] ?: 0,
        userId = this[Keys.USER_ID]?.takeIf { it > 0 },
        accessToken = this[Keys.ACCESS], refreshToken = this[Keys.REFRESH],
    )
}
