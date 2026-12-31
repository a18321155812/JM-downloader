package com.jmcomic.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.net.toUri
import android.provider.DocumentsContract
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jmcomic.app.api.AlbumDetail
import com.jmcomic.app.api.BackendApi
import com.jmcomic.app.api.DownloadSettings
import com.jmcomic.app.api.PhotoItem
import com.jmcomic.app.api.parseIds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 应用级状态：设置、主题、Tab、搜索/预览状态全部放入 ViewModel，
 * 切换标签页、旋转屏幕不会丢失；输入框内容另外写入 SavedStateHandle 以应对进程重建。
 */
class AppViewModel(application: Application, private val saved: SavedStateHandle) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("jmcomic", Context.MODE_PRIVATE)

    // ---------- 外观 & Tab ----------
    var tab by mutableIntStateOf(saved.get<Int>("tab") ?: 0)
        private set

    fun selectTab(index: Int) {
        tab = index
        saved["tab"] = index
    }

    var themeMode by mutableStateOf(prefs.getString("theme", "system") ?: "system")
        private set

    fun setTheme(mode: String) {
        themeMode = mode
        prefs.edit { putString("theme", mode) }
    }

    // ---------- 设置 ----------
    var settings by mutableStateOf(loadSettings())
        private set

    fun updateSettings(s: DownloadSettings) {
        settings = s
    }

    /** 去抖后由界面调用，把当前设置写入磁盘（密码字段已被清空） */
    fun persistSettings() {
        prefs.edit { putString("settings", settings.toStorageJson().toString()) }
    }

    private fun loadSettings(): DownloadSettings {
        val raw = prefs.getString("settings", null)
        val parsed = raw?.let {
            runCatching { DownloadSettings.fromJson(JSONObject(it)) }.getOrNull()
        } ?: DownloadSettings()
        if (raw != null) {
            // 旧版本可能保存过明文密码：立即用脱敏后的内容覆盖清理
            val cleaned = parsed.toStorageJson().toString()
            if (cleaned != raw) prefs.edit { putString("settings", cleaned) }
        }
        return parsed
    }

    // ---------- 自定义保存位置（SAF 文件夹） ----------
    /** 用户通过系统文件夹选择器授权的目录树 URI；null 表示仅保存到应用私有目录。 */
    var saveFolderUri by mutableStateOf(prefs.getString("save_tree_uri", null))
        private set
    var saveFolderName by mutableStateOf(prefs.getString("save_tree_name", null))
        private set

    /**
     * 持久化系统文件夹选择器返回的目录树授权。
     * 失败（如系统/Provider 不允许持久授权）时抛出异常，由设置页显示原因。
     */
    fun setSaveFolder(uri: Uri) {
        val app = getApplication<Application>()
        app.contentResolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        val label = runCatching {
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val volume = docId.substringBefore(':', "")
            val path = docId.substringAfter(':', "")
            val volumeLabel = if (volume == "primary" || volume.isEmpty()) "内部存储" else volume
            if (path.isBlank()) volumeLabel else "$volumeLabel/$path"
        }.getOrNull() ?: "自定义文件夹"
        val previous = saveFolderUri
        prefs.edit {
            putString("save_tree_uri", uri.toString())
            putString("save_tree_name", label)
        }
        saveFolderUri = uri.toString()
        saveFolderName = label
        if (previous != saveFolderUri) releaseSaveFolder(previous)
    }

    private fun releaseSaveFolder(uriText: String?) {
        if (uriText != null) {
            runCatching {
                getApplication<Application>().contentResolver.releasePersistableUriPermission(
                    uriText.toUri(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
    }

    fun clearSaveFolder() {
        releaseSaveFolder(saveFolderUri)
        prefs.edit {
            remove("save_tree_uri")
            remove("save_tree_name")
        }
        saveFolderUri = null
        saveFolderName = null
    }

    // ---------- 搜索/查询状态 ----------
    var idInput by mutableStateOf(saved.get<String>("idInput") ?: "")
        private set

    private var queryJob: Job? = null

    fun updateIdInput(text: String) {
        if (idInput == text) return
        clearQuery()
        idInput = text
        saved["idInput"] = text
    }

    var albumList by mutableStateOf<List<AlbumDetail>>(emptyList())
        private set
    var photoList by mutableStateOf<List<PhotoItem>>(emptyList())
        private set
    var queryLoading by mutableStateOf(false)
        private set
    var queryError by mutableStateOf<String?>(null)
        private set
    var submittingKeys by mutableStateOf<Set<String>>(emptySet())
        private set

    var batchSubmitting by mutableStateOf(false)
        private set

    var previewPhoto by mutableStateOf<PhotoItem?>(null)
        private set
    var previewIndex by mutableIntStateOf(0)
        private set

    fun openPreview(p: PhotoItem) {
        previewPhoto = p
        previewIndex = 0
    }

    fun updatePreviewIndex(i: Int) {
        previewIndex = i
    }

    fun closePreview() {
        previewPhoto = null
    }

    fun query(api: BackendApi) {
        if (queryLoading) return
        val (albums, photos) = parseIds(idInput)
        if (albums.isEmpty() && photos.isEmpty()) {
            albumList = emptyList()
            photoList = emptyList()
            queryError = "请输入本子 ID（纯数字）或章节 ID（p+数字）"
            return
        }
        queryLoading = true
        queryError = null
        queryJob = viewModelScope.launch {
            val results = mutableListOf<AlbumDetail>()
            val photoResults = mutableListOf<PhotoItem>()
            val failed = mutableListOf<String>()
            try {
                for (aid in albums) {
                    try {
                        results.add(api.getAlbum(aid))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed.add("$aid（${e.message ?: "查询失败"}）")
                    }
                }
                for (pid in photos) {
                    try {
                        val count = api.getPhotoImageCount(pid)
                        photoResults.add(PhotoItem(pid, "章节 $pid · $count 张"))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed.add("p$pid（${e.message ?: "查询失败"}）")
                    }
                }
                albumList = results.distinctBy { it.id }
                photoList = photoResults
                queryError = if (failed.isNotEmpty()) "以下 ID 查询失败：\n" + failed.joinToString("\n") else null
            } finally {
                if (isActive) queryLoading = false
            }
        }
    }

    fun clearQuery() {
        queryJob?.cancel()
        queryJob = null
        queryLoading = false
        albumList = emptyList()
        photoList = emptyList()
        queryError = null
    }

    // ---------- 提交下载 ----------
    fun submit(api: BackendApi, id: String, type: String, label: String, onMessage: (String) -> Unit) {
        val key = "$type:$id"
        if (key in submittingKeys) return
        submittingKeys = submittingKeys + key
        viewModelScope.launch {
            try {
                val taskId = api.submitDownload(id, type, settings)
                onMessage("已提交：$label（任务 $taskId）")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onMessage("提交失败（$label）：${e.message ?: "未知错误"}")
            } finally {
                submittingKeys = submittingKeys - key
            }
        }
    }

    fun submitBatch(api: BackendApi, onMessage: (String) -> Unit) {
        if (batchSubmitting) return
        val (albums, photos) = parseIds(idInput)
        val items = albums.map { Triple(it, "album", it) } +
            photos.map { Triple(it, "photo", "p$it") }
        if (items.isEmpty()) {
            onMessage("没有可下载的 ID")
            return
        }
        val pending = items.filter { "${it.second}:${it.first}" !in submittingKeys }
        if (pending.isEmpty()) {
            onMessage("这些任务正在提交中，请稍候")
            return
        }
        val keys = pending.map { "${it.second}:${it.first}" }.toSet()
        submittingKeys = submittingKeys + keys
        batchSubmitting = true
        val snapshot = settings
        viewModelScope.launch {
            var ok = 0
            var firstError: String? = null
            try {
                for ((id, type, label) in pending) {
                    try {
                        api.submitDownload(id, type, snapshot)
                        ok++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (firstError == null) firstError = "$label：${e.message ?: "失败"}"
                    }
                }
            } finally {
                submittingKeys = submittingKeys - keys
                batchSubmitting = false
            }
            val failCount = pending.size - ok
            val msg = when {
                failCount == 0 -> "已提交 $ok 个下载任务，可在「任务」查看进度"
                ok == 0 -> "提交失败：$firstError"
                else -> "已提交 $ok 个；失败 $failCount 个（$firstError）"
            }
            onMessage(msg)
        }
    }

    fun retryBackend() {
        BackendState.error.value = null
        BackendState.status.value = "正在重新启动本地服务…"
        try {
            BackendService.start(getApplication())
        } catch (e: RuntimeException) {
            BackendState.error.value = "无法启动后台服务：${e.message ?: e.javaClass.simpleName}"
        }
    }
}
