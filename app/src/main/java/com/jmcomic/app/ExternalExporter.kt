package com.jmcomic.app

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * 把下载目录中的文件同步到用户在系统文件选择器里授权的文件夹（SAF 目录树）。
 *
 * 应用私有目录仍是下载/合并工作区（「文件」页可打开、删除），
 * 每一份导出都直接通过 ContentResolver 写入用户选定的文件夹，可位于内部存储或 SD 卡。
 * Python 侧在任务完成后调用 [exportFiles]；选中的目录 URI 与显示名保存在 SharedPreferences。
 */
object ExternalExporter {
    private const val PREFS = "jmcomic"
    private const val KEY_URI = "save_tree_uri"
    private const val KEY_NAME = "save_tree_name"
    private const val BUFFER_SIZE = 128 * 1024
    private const val LIST_MAX_FILES = 3000
    private const val LIST_MAX_DEPTH = 16
    private const val TAG = "JMComicSAF"

    @Volatile
    private var appContext: Context? = null

    private data class DocEntry(val id: String, val isDir: Boolean)
    private data class ListedChild(val id: String, val name: String, val isDir: Boolean)

    /** 在启动 Python 前由 BackendService 调用。 */
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 是否已选择自定义文件夹且仍然持有写入授权。 */
    @JvmStatic
    fun hasCustomFolder(): Boolean {
        val context = appContext ?: return false
        val uriText = prefs(context).getString(KEY_URI, null)
        if (uriText.isNullOrBlank()) return false
        return try {
            val uri = uriText.toUri()
            context.contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isWritePermission
            }
        } catch (_: Exception) {
            false
        }
    }

    /** 用户是否在设置里配置过自定义文件夹（用于区分“未启用”和“授权已失效”）。 */
    @JvmStatic
    fun hasConfiguredFolder(): Boolean {
        val context = appContext ?: return false
        return !prefs(context).getString(KEY_URI, null).isNullOrBlank()
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        "7z" -> "application/x-7z-compressed"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "txt", "log" -> "text/plain"
        else -> "application/octet-stream"
    }

    private fun failedResult(message: String): String = JSONObject()
        .put("ok", false)
        .put("exported", 0)
        .put("folder", "")
        .put("error", message)
        .toString()

    private fun failedList(message: String): String = JSONObject()
        .put("ok", false)
        .put("folder", "")
        .put("files", JSONArray())
        .put("truncated", false)
        .put("warnings", JSONArray())
        .put("error", message)
        .toString()

    /**
     * 读取用户在设置里授权的 SAF 文件夹，递归列出其中的文件（应用内「文件」页的“保存文件夹”视图使用）。
     * 返回 JSON：{ok, folder, files:[{path, size, time, docUri}], truncated, warnings, error}。
     * path 是相对于所选文件夹的相对路径；docUri 用于直接 ACTION_VIEW 打开该文件。
     * 不修改任何文件，读取错误写入 error。界面可通过 checkActive 取消正在进行的扫描。
     */
    @JvmStatic
    @JvmOverloads
    fun listCustomFolder(checkActive: () -> Unit = {}): String {
        try {
            val context = appContext ?: return failedList("外部保存服务尚未初始化")
            val uriText = prefs(context).getString(KEY_URI, null)
            if (uriText.isNullOrBlank()) return failedList("尚未选择自定义保存文件夹，请到「设置 → 保存位置」选择")
            if (!hasCustomFolder()) return failedList("自定义保存文件夹未授权或授权已失效，请到「设置 → 保存位置」重新选择")
            val treeUri = uriText.toUri()
            val folderName = prefs(context).getString(KEY_NAME, null)?.takeIf { it.isNotBlank() } ?: "自定义文件夹"
            val resolver = context.contentResolver
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val files = JSONArray()
            val warnings = JSONArray()
            var truncated = false
            val visited = HashSet<String>()
            visited.add(rootDocId)
            val queue = ArrayDeque<Pair<String, String>>()
            queue.add(rootDocId to "")
            val meta = arrayOf(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)

            scan@ while (queue.isNotEmpty()) {
                checkActive()
                val (parentDocId, prefix) = queue.removeFirst()
                val depth = if (prefix.isEmpty()) 0 else prefix.count { it == '/' } + 1
                val children = ArrayList<ListedChild>()
                val parentLabel = if (prefix.isEmpty()) folderName else prefix
                try {
                    val queryUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
                    val projection = arrayOf(
                        Document.COLUMN_DOCUMENT_ID,
                        Document.COLUMN_DISPLAY_NAME,
                        Document.COLUMN_MIME_TYPE,
                    )
                    resolver.query(queryUri, projection, null, null, null)?.use { cursor ->
                        // 按投影顺序读取列（与 exportFiles 里已验证的 listChildren 一致）；
                        // 某些文件提供方给列的别名与常量名不完全一致，按名字查列可能拿到 -1。
                        val columnCount = cursor.columnCount
                        if (columnCount < 3) {
                            warnings.put("$parentLabel：文件提供方返回的列不足（$columnCount）")
                        } else {
                            while (cursor.moveToNext()) {
                                checkActive()
                                val id = cursor.getString(0) ?: continue
                                val name = cursor.getString(1) ?: continue
                                val mime = cursor.getString(2) ?: ""
                                children.add(ListedChild(id, name, mime == Document.MIME_TYPE_DIR))
                            }
                        }
                    } ?: run {
                        warnings.put("$parentLabel：无法读取（文件提供方没有返回结果）")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    warnings.put("$parentLabel：${e.message ?: e.javaClass.simpleName}")
                    continue
                }

                children.sortWith { a, b -> a.name.compareTo(b.name, ignoreCase = true) }
                for ((id, name, isDir) in children) {
                    checkActive()
                    if (files.length() >= LIST_MAX_FILES) {
                        truncated = true
                        break@scan
                    }
                    if (name.isBlank() || name == "." || name == ".." || name.contains('/')) {
                        warnings.put("$parentLabel：跳过名称无效的项目")
                        continue
                    }
                    val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (isDir) {
                        if (depth + 1 > LIST_MAX_DEPTH) {
                            truncated = true
                            warnings.put("$rel：目录层级过深，未展开")
                        } else if (!visited.add(id)) {
                            warnings.put("$rel：跳过重复的目录")
                        } else {
                            queue.add(id to rel)
                        }
                    } else if (visited.add(id)) {
                        val docUri = try {
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        } catch (e: Exception) {
                            warnings.put("$rel：无法生成打开链接（${e.message ?: e.javaClass.simpleName}）")
                            continue
                        }
                        // 保留三列目录投影。仅为实际展示的文件查询元数据，且不占用目录游标。
                        var size = 0L
                        var modifiedSeconds = 0L
                        try {
                            resolver.query(docUri, meta, null, null, null)?.use { mc ->
                                if (mc.moveToFirst() && mc.columnCount >= 2) {
                                    if (!mc.isNull(0)) size = mc.getLong(0)
                                    if (!mc.isNull(1)) modifiedSeconds = mc.getLong(1) / 1000L
                                }
                            }
                        } catch (_: Exception) {
                            // 个别提供方不支持元数据查询，仍然允许浏览和打开。
                        }
                        files.put(
                            JSONObject()
                                .put("path", rel)
                                .put("size", size)
                                .put("time", modifiedSeconds)
                                .put("docUri", docUri.toString())
                        )
                    }
                }
            }
            return JSONObject()
                .put("ok", true)
                .put("folder", folderName)
                .put("files", files)
                .put("truncated", truncated)
                .put("warnings", warnings)
                .put("error", "")
                .toString()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "listCustomFolder failed", e)
            return failedList(e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * 把相对于 App 私有 downloads 目录的一组文件写入用户选定的目录树，保留相对目录结构。
     * @param filesJson JSON 字符串数组，如 ["a/b.jpg", "123_标题.pdf"]
     * @return JSON：{ok, exported, folder, error, failed:[...]}（永不抛出，错误写入 error）
     */
    @JvmStatic
    fun exportFiles(filesJson: String): String {
        val result = JSONObject()
        try {
            val context = appContext ?: return failedResult("外部保存服务尚未初始化")
            val uriText = prefs(context).getString(KEY_URI, null)
            if (uriText.isNullOrBlank()) return failedResult("尚未选择自定义保存文件夹")
            if (!hasCustomFolder()) return failedResult("自定义保存文件夹未授权或授权已失效，请到「设置 → 保存位置」重新选择")
            val treeUri = uriText.toUri()
            val folderName = prefs(context).getString(KEY_NAME, null)?.takeIf { it.isNotBlank() } ?: "自定义文件夹"
            val resolver = context.contentResolver
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val input = JSONArray(filesJson)
            if (input.length() == 0) {
                return result.put("ok", true).put("exported", 0).put("folder", folderName)
                    .put("error", "").put("failed", JSONArray()).toString()
            }

            val downloadRoot = File(context.filesDir, "downloads").canonicalFile
            val childrenCache = HashMap<String, MutableMap<String, DocEntry>>()

            fun documentUri(docId: String): Uri =
                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

            fun listChildren(parentDocId: String): MutableMap<String, DocEntry> {
                childrenCache[parentDocId]?.let { return it }
                val children = HashMap<String, DocEntry>()
                val queryUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
                val projection = arrayOf(
                    Document.COLUMN_DOCUMENT_ID,
                    Document.COLUMN_DISPLAY_NAME,
                    Document.COLUMN_MIME_TYPE
                )
                resolver.query(queryUri, projection, null, null, null)?.use { cursor ->
                    if (cursor.columnCount < 3) throw IOException("目标目录返回的列不足，无法确认同名文件")
                    while (cursor.moveToNext()) {
                        val id = cursor.getString(0) ?: continue
                        val name = cursor.getString(1) ?: continue
                        val mime = cursor.getString(2) ?: ""
                        children[name] = DocEntry(id, mime == Document.MIME_TYPE_DIR)
                    }
                } ?: throw IOException("无法读取目标目录，无法确认同名文件")
                childrenCache[parentDocId] = children
                return children
            }

            fun ensureDirectory(parentDocId: String, name: String): String {
                val children = listChildren(parentDocId)
                val existing = children[name]
                if (existing != null) {
                    if (existing.isDir) return existing.id
                    throw IOException("目标位置已有同名文件，无法创建文件夹：$name")
                }
                val created = DocumentsContract.createDocument(
                    resolver, documentUri(parentDocId), Document.MIME_TYPE_DIR, name
                ) ?: throw IOException("无法创建文件夹：$name")
                val newId = DocumentsContract.getDocumentId(created)
                children[name] = DocEntry(newId, true)
                return newId
            }

            fun ensureFile(parentDocId: String, name: String, mime: String): String {
                val children = listChildren(parentDocId)
                val existing = children[name]
                if (existing != null) {
                    if (existing.isDir) throw IOException("目标位置已有同名文件夹：$name")
                    return existing.id
                }
                val created = DocumentsContract.createDocument(
                    resolver, documentUri(parentDocId), mime, name
                ) ?: throw IOException("无法创建文件：$name")
                val newId = DocumentsContract.getDocumentId(created)
                children[name] = DocEntry(newId, false)
                return newId
            }

            var exported = 0
            val failures = JSONArray()
            var firstError = ""
            for (i in 0 until input.length()) {
                val rel = input.optString(i, "")
                try {
                    val parts = rel.split('/').filter { it.isNotEmpty() }
                    if (parts.isEmpty() || parts.any { it == "." || it == ".." }) {
                        throw IOException("非法相对路径")
                    }
                    val src = File(downloadRoot, rel).canonicalFile
                    val rootPath = downloadRoot.path
                    if (src == downloadRoot || !src.path.startsWith(rootPath + File.separator)) {
                        throw IOException("路径越界")
                    }
                    if (!src.isFile) throw IOException("源文件不存在")

                    var parentDocId = rootDocId
                    for (iDir in 0 until parts.size - 1) {
                        parentDocId = ensureDirectory(parentDocId, parts[iDir])
                    }
                    val name = parts.last()
                    // 先打开并检查源文件，避免源文件丢失或为空时清空同名的外部副本。
                    FileInputStream(src).use { source ->
                        val expected = source.channel.size()
                        if (expected <= 0L) throw IOException("源文件为空")
                        val docId = ensureFile(parentDocId, name, mimeOf(name))
                        val out = resolver.openOutputStream(documentUri(docId), "wt")
                            ?: throw IOException("无法打开目标文件进行写入")
                        val copied = out.use { source.copyTo(it, BUFFER_SIZE) }
                        if (copied != expected) {
                            throw IOException("写入大小不一致（期望 $expected 字节，实际 $copied 字节）")
                        }
                    }
                    exported++
                } catch (e: Exception) {
                    val detail = "$rel：${e.message ?: e.javaClass.simpleName}"
                    if (failures.length() < 20) failures.put(detail)
                    if (firstError.isEmpty()) firstError = detail
                }
            }

            val failureCount = input.length() - exported
            val errorText = if (failureCount == 0) "" else {
                val first = firstError.take(240)
                if (failureCount == 1) first else "$failureCount 个文件保存失败，首个：$first"
            }
            return result
                .put("ok", failureCount == 0)
                .put("exported", exported)
                .put("folder", folderName)
                .put("error", errorText)
                .put("failed", failures)
                .toString()
        } catch (e: Exception) {
            return failedResult(e.message ?: e.javaClass.simpleName)
        }
    }
}
