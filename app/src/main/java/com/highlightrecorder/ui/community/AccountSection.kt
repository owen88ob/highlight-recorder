package com.highlightrecorder.ui.community

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.unit.dp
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
@OptIn(ExperimentalLayoutApi::class)
fun CommunityAccountSection(onGoAccount: () -> Unit, onGoMyVideos: () -> Unit) {
    val vm: CommunityViewModel = viewModel()
    val account by vm.account.collectAsState()
    val busy by vm.loggingOut.collectAsState()

    if (!account.hydrated) {
        Text("正在读取账号…", style = MaterialTheme.typography.bodySmall)
    } else if (account.loggedIn) {
        Column {
            Text(account.username ?: "", fontWeight = FontWeight.Bold)
            Text("已登录社区", style = MaterialTheme.typography.bodySmall)
            FlowRow(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onGoAccount, enabled = !busy) { Text("账号信息") }
                TextButton(onClick = onGoMyVideos, enabled = !busy) { Text("我的视频") }
                TextButton(onClick = { vm.requestLogout(onGoAccount) }, enabled = !busy) { Text("退出登录") }
            }
        }
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("未登录", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = onGoAccount) { Text("去登录 / 注册") }
        }
    }
}
