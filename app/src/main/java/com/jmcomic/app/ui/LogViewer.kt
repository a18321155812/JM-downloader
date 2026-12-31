package com.jmcomic.app.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile

private const val LOG_TAIL_BYTES = 64 * 1024

/** 在 IO 线程读取日志尾部，避免大日志阻塞主线程 */
suspend fun readLogTail(context: Context, maxBytes: Int = LOG_TAIL_BYTES): String = withContext(Dispatchers.IO) {
    try {
        val f = File(context.filesDir, "logs/error.log")
        if (!f.exists() || f.length() == 0L) {
            return@withContext "暂无日志（应用本次运行还没有产生日志）"
        }
        val len = f.length()
        val start = maxOf(0L, len - maxBytes)
        val size = (len - start).toInt()
        RandomAccessFile(f, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(size)
            raf.readFully(buf)
            var text = String(buf, Charsets.UTF_8)
            if (start > 0) {
                val nl = text.indexOf('\n')
                if (nl >= 0) text = text.substring(nl + 1)
            }
            val clean = maskSecrets(text)
            if (clean.isBlank()) "（日志为空）" else clean
        }
    } catch (e: Exception) {
        "读取日志失败：${e.message}"
    }
}

/** 展示前对日志中可能出现的访问令牌、代理凭据与口令做脱敏 */
fun maskSecrets(text: String): String {
    var out = text.replace(Regex("(https?://)([^/@\\s:]+):([^/@\\s]+)@"), "$1***:***@")
    out = out.replace(Regex("(?i)(\"(?:password|pdf_password|zip_password|token)\"\\s*:\\s*\")[^\"]*"), "$1***")
    // Flask/Werkzeug 访问日志里的查询参数：?token=... / &token=...
    out = out.replace(Regex("(?i)([?&](?:token|access_token)=)[^&\\s\"']+"), "$1***")
    // 文本/配置形式：token=...、X-JM-Token: ...
    out = out.replace(Regex("(?i)(\\b(?:x-jm-token|token)\\b\\s*[:=]\\s*)[^\\s,;\"'&]+"), "$1***")
    // 认证头
    out = out.replace(Regex("(?i)(authorization\\s*[:=]\\s*(?:bearer\\s+)?)[^\\s,;\"']+"), "$1***")
    return out
}

@Composable
fun LogViewerDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var content by remember { mutableStateOf("正在读取日志…") }
    var refresh by remember { mutableIntStateOf(0) }
    val scroll = rememberScrollState()
    LaunchedEffect(refresh) {
        content = "正在读取日志…"
        content = readLogTail(context)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("运行日志（末尾 64KB）") },
        text = {
            Box(Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 420.dp), contentAlignment = Alignment.Center) {
                if (content == "正在读取日志…") {
                    CircularProgressIndicator()
                } else {
                    Text(
                        content,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth().verticalScroll(scroll)
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { refresh++ }) { Text("刷新") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } }
    )
}
