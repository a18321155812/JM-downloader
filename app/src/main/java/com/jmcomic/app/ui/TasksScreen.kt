package com.jmcomic.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jmcomic.app.api.BackendApi
import com.jmcomic.app.api.TaskInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun TasksScreen(api: BackendApi, onMessage: (String) -> Unit) {
    var tasks by remember { mutableStateOf<List<TaskInfo>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var canceling by remember { mutableStateOf<Set<String>>(emptySet()) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    // 仅在界面处于前台(STARTED)时轮询，退到后台/熄屏自动暂停
    LaunchedEffect(api, refreshKey, lifecycleOwner) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                try {
                    tasks = api.getTasks()
                    error = null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.message ?: "加载任务失败"
                } finally {
                    loaded = true
                }
                delay(3000)
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("下载任务", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { refreshKey++ }) { Text("刷新") }
        }
        if (error != null) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        error ?: "",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f).padding(10.dp)
                    )
                    TextButton(onClick = { refreshKey++ }) { Text("重试") }
                }
            }
        }
        when {
            !loaded -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            tasks.isEmpty() && error != null -> Unit
            tasks.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("暂无任务", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "在「搜索」页提交下载后，这里会显示真实进度",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            else -> LazyColumn(Modifier.weight(1f)) {
                items(tasks, key = { it.id }) { task ->
                    val key = task.id
                    TaskRow(
                        task = task,
                        canceling = key in canceling,
                        onCancel = {
                            if (key !in canceling) {
                                canceling = canceling + key
                                scope.launch {
                                    try {
                                        api.cancelTask(key)
                                        onMessage("已提交取消请求：$key")
                                        refreshKey++
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        onMessage("取消失败（$key）：${e.message ?: "未知错误"}")
                                    } finally {
                                        canceling = canceling - key
                                    }
                                }
                            }
                        }
                    )
                    HorizontalDivider()
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }
}

@Composable
private fun TaskRow(task: TaskInfo, canceling: Boolean, onCancel: () -> Unit) {
    val statusLabel: String
    val statusColor: Color
    when (task.status) {
        "done" -> {
            statusLabel = "✅ 完成"
            statusColor = Color(0xFF2E7D32)
        }
        "failed" -> {
            statusLabel = "❌ 失败"
            statusColor = MaterialTheme.colorScheme.error
        }
        "cancelled" -> {
            statusLabel = if (task.active) "正在取消…" else "⏹ 已取消"
            statusColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        "running" -> {
            statusLabel = "⏳ 下载中"
            statusColor = Color(0xFFEF6C00)
        }
        "pending" -> {
            statusLabel = "⏸ 排队中"
            statusColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
        else -> {
            statusLabel = task.status
            statusColor = MaterialTheme.colorScheme.onSurfaceVariant
        }
    }
    val canCancel = task.status == "running" || task.status == "pending"
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                task.id,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            Text(statusLabel, color = statusColor, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            if (canCancel) {
                Spacer(Modifier.height(4.dp))
                TextButton(onClick = onCancel, enabled = !canceling) {
                    Text(if (canceling) "取消中…" else "取消")
                }
            }
        }
        if (task.status == "running") {
            LinearProgressIndicator(
                progress = { (task.progress / 100f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(6.dp)
            )
            Spacer(Modifier.height(4.dp))
        } else if (task.status == "pending") {
            LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp))
            Spacer(Modifier.height(4.dp))
        }
        Text(
            task.message.ifBlank { if (task.status == "running") "下载中 ${task.done}/${task.total} 张" else "" },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
