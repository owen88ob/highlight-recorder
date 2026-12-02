package com.highlightrecorder.ui.community

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** 所有退出登录入口只打开此弹窗;取消不调用网络层。 */
@Composable
fun LogoutConfirmation(vm: CommunityViewModel) {
    val requested by vm.logoutRequested.collectAsStateWithLifecycle()
    val busy by vm.loggingOut.collectAsStateWithLifecycle()
    val account by vm.account.collectAsStateWithLifecycle()
    val error by vm.error.collectAsStateWithLifecycle()
    if (!requested) return
    AlertDialog(
        onDismissRequest = { vm.cancelLogout() },
        title = { Text("退出登录？") },
        text = {
            Text(buildString {
                append("确认退出 ${account.username ?: "当前账号"}？退出后需重新登录才能管理和上传视频。")
                error?.let { append("\n\n$it") }
            })
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = { vm.confirmLogout() }) {
                Text(if (busy) "退出中…" else "确认退出")
            }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { vm.cancelLogout() }) { Text("取消") } },
    )
}
