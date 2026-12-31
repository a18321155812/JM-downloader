package com.jmcomic.app.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import androidx.core.net.toUri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.jmcomic.app.AppViewModel
import com.jmcomic.app.ExternalExporter
import com.jmcomic.app.api.BackendApi
import com.jmcomic.app.api.FileInfo
import com.jmcomic.app.api.FileListResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class PendingDelete(val path: String, val description: String)
private data class FolderGroup(val name: String, val pathToDelete: String?, val files: List<FileInfo>)
private data class ExportListing(val files: List<FileInfo>, val truncated: Boolean, val warnings: List<String>)

private fun parseExportListing(raw: String): ExportListing {
    val obj = JSONObject(raw)
    if (!obj.optBoolean("ok", false)) {
        throw IllegalStateException(obj.optString("error", "读取自定义保存文件夹失败"))
    }
    val arr = obj.optJSONArray("files")
    val list = ArrayList<FileInfo>(arr?.length() ?: 0)
    if (arr != null) {
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val path = item.optString("path", "")
            if (path.isBlank()) continue
            list.add(
                FileInfo(
                    path = path,
                    size = item.optLong("size", 0L),
                    time = item.optLong("time", 0L),
                    docUri = item.optString("docUri", "").ifBlank { null }
                )
            )
        }
    }
    val warningList = ArrayList<String>()
    val warningArr = obj.optJSONArray("warnings")
    if (warningArr != null) {
        for (i in 0 until warningArr.length()) warningList.add(warningArr.optString(i))
    }
    return ExportListing(
        files = list,
        truncated = obj.optBoolean("truncated", false),
        warnings = warningList
    )
}

@Composable
fun FilesScreen(
    vm: AppViewModel,
    api: BackendApi,
    onMessage: (String) -> Unit,
    onOpenSettings: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val hasCustomFolder = !vm.saveFolderUri.isNullOrBlank()

    // "private" = 应用私有目录（可删除）；"export" = 用户授权的自定义保存文件夹（只读查看）
    var source by rememberSaveable { mutableStateOf(if (hasCustomFolder) "export" else "private") }
    var fileResult by remember { mutableStateOf<FileListResult?>(null) }
    var privateLoaded by remember { mutableStateOf(false) }
    var privateError by remember { mutableStateOf<String?>(null) }
    var exportFiles by remember { mutableStateOf<List<FileInfo>>(emptyList()) }
    var exportLoaded by remember { mutableStateOf(false) }
    var exportError by remember { mutableStateOf<String?>(null) }
    var exportTruncated by remember { mutableStateOf(false) }
    var exportWarnings by remember { mutableStateOf<List<String>>(emptyList()) }
    var refreshKey by remember { mutableIntStateOf(0) }
    var sortMode by rememberSaveable { mutableStateOf("name") }
    var ascending by rememberSaveable { mutableStateOf(true) }
    var expandedFolders by remember { mutableStateOf(setOf<String>()) }
    var pendingDelete by remember { mutableStateOf<PendingDelete?>(null) }
    var openTarget by remember { mutableStateOf<FileInfo?>(null) }
    var openApps by remember { mutableStateOf<List<ResolveInfo>?>(null) }

    // 设置里的保存文件夹变化后，切到对应的视图并丢弃旧目录的列表
    LaunchedEffect(vm.saveFolderUri) {
        source = if (!vm.saveFolderUri.isNullOrBlank()) "export" else "private"
        exportFiles = emptyList()
        exportLoaded = false
        exportError = null
        exportTruncated = false
        exportWarnings = emptyList()
        expandedFolders = emptySet()
        pendingDelete = null
    }

    // 仅在前台时每 5 秒刷新当前视图，退到后台自动停止
    LaunchedEffect(api, refreshKey, lifecycleOwner, source, vm.saveFolderUri) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                if (source == "export") {
                    if (vm.saveFolderUri.isNullOrBlank()) {
                        exportFiles = emptyList()
                        exportError = null
                        exportTruncated = false
                        exportWarnings = emptyList()
                        exportLoaded = true
                    } else {
                        try {
                            val listing = withContext(Dispatchers.IO) {
                                parseExportListing(ExternalExporter.listCustomFolder { ensureActive() })
                            }
                            exportFiles = listing.files
                            exportTruncated = listing.truncated
                            exportWarnings = listing.warnings
                            exportError = null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            exportError = e.message ?: "读取自定义保存文件夹失败"
                        }
                        exportLoaded = true
                    }
                } else {
                    try {
                        fileResult = withContext(Dispatchers.IO) { api.getFiles() }
                        privateError = null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        privateError = e.message ?: "加载文件列表失败"
                    }
                    privateLoaded = true
                }
                delay(5000)
            }
        }
    }

    val isExport = source == "export" && hasCustomFolder
    val files = if (isExport) exportFiles else (fileResult?.files ?: emptyList())
    val loaded = if (isExport) exportLoaded else privateLoaded
    val error = if (isExport) exportError else privateError

    val groups: List<FolderGroup> = remember(files, sortMode, ascending) {
        val sorted = when (sortMode) {
            "size" -> files.sortedBy { it.size }
            "time" -> files.sortedBy { it.time }
            else -> files.sortedWith { a, b -> a.path.compareTo(b.path, ignoreCase = true) }
        }
        val ordered = if (ascending) sorted else sorted.reversed()
        val map = LinkedHashMap<String, MutableList<FileInfo>>()
        ordered.forEach { f ->
            val key = if (f.path.contains('/')) f.path.substringBefore('/') else ""
            map.getOrPut(key) { mutableListOf() }.add(f)
        }
        // 根目录文件放最后
        map.entries.map { (key, list) ->
            FolderGroup(
                name = if (key.isEmpty()) "根目录" else key,
                pathToDelete = if (key.isEmpty()) null else key,
                files = list
            )
        }.sortedBy { it.pathToDelete == null }
    }

    val mimeOf: (String) -> String = { path ->
        val lower = path.lowercase()
        when {
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".zip") -> "application/zip"
            lower.endsWith(".7z") -> "application/x-7z-compressed"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            else -> "*/*"
        }
    }

    // 仅转交当前文件的只读 content URI。文件被移除时，不把带本地服务令牌的 URL 发给外部应用。
    val fileUri: (FileInfo) -> Uri = { f ->
        val docUri = f.docUri
        if (!docUri.isNullOrBlank()) {
            docUri.toUri()
        } else {
            val localFile = File(context.filesDir, "downloads/${f.path}")
            check(localFile.isFile) { "文件不存在，请刷新列表" }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", localFile)
        }
    }

    val openFile: (FileInfo) -> Unit = { f ->
        try {
            val uri = fileUri(f)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, mimeOf(f.path))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val infos = context.packageManager.queryIntentActivities(intent, 0)
            if (infos.isEmpty()) {
                try {
                    context.startActivity(intent)
                } catch (e: Exception) {
                    onMessage("没有可打开此文件的应用：${f.path.substringAfterLast('/')}")
                }
            } else {
                openTarget = f
                openApps = infos
            }
        } catch (e: Exception) {
            onMessage("打开失败：${e.message ?: "没有可用的应用"}")
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("已下载文件", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            TextButton(onClick = { refreshKey++ }) { Text("刷新") }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "查看：",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SourceTab(
                label = "应用目录",
                selected = !isExport,
                onClick = {
                    source = "private"
                    expandedFolders = emptySet()
                    pendingDelete = null
                }
            )
            SourceTab(
                label = "保存文件夹",
                selected = isExport,
                onClick = {
                    if (hasCustomFolder) {
                        source = "export"
                        expandedFolders = emptySet()
                        pendingDelete = null
                    } else {
                        onOpenSettings()
                    }
                }
            )
        }
        if (isExport) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "自定义保存文件夹：${vm.saveFolderName ?: "已选择"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        "此处直接显示导出副本（只读），点击文件即可打开",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(
                    onClick = onOpenSettings,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                ) { Text("更改") }
            }
        } else {
            val base = fileResult?.base
            if (!base.isNullOrBlank()) {
                Text(
                    "应用私有目录：$base",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            } else {
                Text(
                    "应用私有目录（不可被其他应用直接访问）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (error != null) {
            Spacer(Modifier.height(4.dp))
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        error,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f).padding(10.dp)
                    )
                    TextButton(onClick = { refreshKey++ }) { Text("重试") }
                }
            }
        }
        if (isExport && exportTruncated) {
            Text(
                "仅显示部分内容（最多 3000 个文件、16 层子目录）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        if (isExport && exportWarnings.isNotEmpty()) {
            Text(
                "部分项目无法读取：" + exportWarnings.take(2).joinToString("；").take(300),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("排序：", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            SortButton("名称", "name", sortMode, ascending) {
                if (sortMode == "name") ascending = !ascending else { sortMode = "name"; ascending = true }
            }
            SortButton("大小", "size", sortMode, ascending) {
                if (sortMode == "size") ascending = !ascending else { sortMode = "size"; ascending = true }
            }
            SortButton("时间", "time", sortMode, ascending) {
                if (sortMode == "time") ascending = !ascending else { sortMode = "time"; ascending = true }
            }
        }
        if (!loaded && files.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else if (files.isEmpty() && error == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isExport) {
                        Text("保存文件夹里还没有文件", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "下载任务完成并导出后，会直接显示在这里",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = onOpenSettings) { Text("更改保存文件夹") }
                    } else {
                        Text("还没有已下载的文件", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "下载完成的漫画、PDF、ZIP 会出现在这里，可直接打开或删除",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = onOpenSettings) { Text("前往设置") }
                    }
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f)) {
                groups.forEach { group ->
                    // 根目录散文件使用空路径，避免和用户命名为「根目录」的文件夹共用列表键。
                    val folderKey = group.pathToDelete.orEmpty()
                    val expanded = folderKey in expandedFolders
                    item(key = "folder_$folderKey") {
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    expandedFolders = if (expanded) expandedFolders - folderKey
                                    else expandedFolders + folderKey
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(if (expanded) "▾ " else "▸ ", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "📂 ${group.name}（${group.files.size} 个文件）",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f)
                            )
                            if (!isExport) {
                                val toDelete = group.pathToDelete
                                if (toDelete != null) {
                                    IconButton(onClick = {
                                        pendingDelete = PendingDelete(
                                            toDelete,
                                            "文件夹「${group.name}」（${group.files.size} 个文件）"
                                        )
                                    }) {
                                        Icon(Icons.Default.Delete, contentDescription = "删除文件夹 ${group.name}", tint = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                        }
                    }
                    if (expanded) {
                        items(group.files, key = { "file_${it.docUri ?: it.path}" }) { f ->
                            val displayName = if (f.path.contains('/')) f.path.substringAfter('/') else f.path
                            Row(
                                Modifier.fillMaxWidth().clickable { openFile(f) }.padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(displayName, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        formatSize(f.size) + " · " + formatTime(f.time),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                if (!isExport) {
                                    IconButton(onClick = {
                                        pendingDelete = PendingDelete(f.path, "文件「$displayName」")
                                    }) {
                                        Icon(Icons.Default.Delete, contentDescription = "删除 $displayName", tint = MaterialTheme.colorScheme.error)
                                    }
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
                item(key = "files_bottom") { Spacer(Modifier.height(24.dp)) }
            }
        }
    }

    val pd = pendingDelete
    if (pd != null) {
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("确认删除") },
            text = { Text("确定要删除${pd.description}吗？此操作不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    val path = pd.path
                    val desc = pd.description
                    pendingDelete = null
                    scope.launch {
                        try {
                            api.deletePath(path)
                            onMessage("已删除：$desc")
                            refreshKey++
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            onMessage("删除失败：${e.message ?: "未知错误"}")
                        }
                    }
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } }
        )
    }

    val target = openTarget
    val apps = openApps
    if (target != null && apps != null) {
        val pm: PackageManager = context.packageManager
        AlertDialog(
            onDismissRequest = { openTarget = null; openApps = null },
            title = { Text("选择打开方式") },
            text = {
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(apps, key = { "${it.activityInfo.packageName}/${it.activityInfo.name}" }) { info ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable {
                                    try {
                                        val uri = fileUri(target)
                                        val intent = Intent(Intent.ACTION_VIEW)
                                            .setDataAndType(uri, mimeOf(target.path))
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            .setClassName(info.activityInfo.packageName, info.activityInfo.name)
                                        context.startActivity(intent)
                                    } catch (e: Exception) {
                                        onMessage("打开失败：${e.message ?: "没有可用的应用"}")
                                    }
                                    openTarget = null
                                    openApps = null
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val icon: ImageBitmap? = remember(info) {
                                runCatching {
                                    info.loadIcon(pm).toBitmap(72, 72).asImageBitmap()
                                }.getOrNull()
                            }
                            if (icon != null) {
                                androidx.compose.foundation.Image(
                                    bitmap = icon,
                                    contentDescription = null,
                                    modifier = Modifier.size(32.dp).padding(end = 8.dp)
                                )
                            }
                            Text(info.loadLabel(pm).toString())
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { openTarget = null; openApps = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun SourceTab(label: String, selected: Boolean, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(
            label,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

@Composable
private fun SortButton(label: String, mode: String, currentMode: String, ascending: Boolean, onClick: () -> Unit) {
    val selected = mode == currentMode
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            label + if (selected) (if (ascending) " ↑" else " ↓") else "",
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

private fun formatSize(size: Long): String {
    if (size <= 0) return "-"
    if (size < 1024) return "$size B"
    if (size < 1024 * 1024) return String.format(Locale.CHINA, "%.1f KB", size / 1024.0)
    if (size < 1024L * 1024 * 1024) return String.format(Locale.CHINA, "%.1f MB", size / 1024.0 / 1024.0)
    return String.format(Locale.CHINA, "%.2f GB", size / 1024.0 / 1024.0 / 1024.0)
}

private fun formatTime(time: Long): String {
    if (time <= 0) return ""
    return SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(time * 1000))
}
