package com.highlightrecorder.ui.community

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * 设置页「社区账号」区块:未登录→去登录;已登录→用户名+我的社区视频+登出。
 * 独立成 composable,设置页直接嵌入(见 SettingsScreen)。
 */
@Composable
fun CommunityAccountSection(onGoAccount: () -> Unit, onGoMyVideos: () -> Unit) {
    val vm: CommunityViewModel = viewModel()
    val account by vm.account.collectAsState()

    if (account.loggedIn) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(account.username ?: "", fontWeight = FontWeight.Bold)
                Text("已登录社区", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onGoMyVideos) { Text("我的社区视频") }
            TextButton(onClick = { vm.logout() }) { Text("登出") }
        }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("未登录", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onGoAccount) { Text("去登录 / 注册") }
        }
    }
}
