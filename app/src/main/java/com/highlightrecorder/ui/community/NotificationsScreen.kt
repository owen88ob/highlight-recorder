package com.highlightrecorder.ui.community

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

/** 站内消息：点赞/评分/评论/回复与审核结果统一展示，点开即标记已读。 */
@Composable
fun NotificationsScreen(onBack: () -> Unit) {
    val vm: CommunityViewModel = viewModel()
    val account by vm.account.collectAsState()
    val state by vm.notifications.collectAsState()

    LaunchedEffect(account.hydrated, account.userId, account.generation) {
        if (account.loggedIn && state.items.isEmpty()) vm.loadNotifications(refresh = true)
    }

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("站内消息", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            if (state.unreadCount > 0) {
                Text("${state.unreadCount} 条未读", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            TextButton(onClick = { vm.loadNotifications(refresh = true) }, enabled = !state.loading) { Text("刷新") }
        }

        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

        if (state.loading && state.items.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else if (state.items.isEmpty() && state.error == null) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                Text("还没有消息。视频被点赞、评分、评论或回复时会显示在这里。", style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(state.items, key = { it.id }) { n ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { vm.markNotificationRead(n.id) },
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (!n.read) {
                                    Box(Modifier.size(7.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                                }
                                Text(
                                    notificationTypeLabel(n.type),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(n.title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f), maxLines = 1)
                            }
                            Text(n.body, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            n.createdAt?.let {
                                Text(it.replace('T', ' ').take(16), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                            }
                        }
                    }
                }
                if (state.items.size < state.total) {
                    item {
                        TextButton(
                            onClick = { vm.loadNotifications(refresh = false) },
                            enabled = !state.loading,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(if (state.loading) "加载中…" else "加载更多") }
                    }
                }
            }
        }

        TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("返回") }
    }
}