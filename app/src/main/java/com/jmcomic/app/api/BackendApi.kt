package com.jmcomic.app.api

import android.content.Context
import coil.request.CachePolicy
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit

/** 业务/网络错误：message 始终是可直接展示给用户的中文原因 */
class ApiException(message: String) : Exception(message)

data class AlbumDetail(
    val id: String,
    val title: String,
    val author: String,
    val tags: List<String>,
    val description: String,
    val photoCount: Int,
    val photos: List<PhotoItem>,
)

data class PhotoItem(val id: String, val title: String)

data class TaskInfo(
    val id: String,
    val type: String,
    val status: String,
    val progress: Int,
    val message: String,
    val done: Int = 0,
    val total: Int = 0,
    val active: Boolean = false,
)

data class FileInfo(val path: String, val size: Long, val time: Long = 0L, val docUri: String? = null)

data class FileListResult(val base: String, val files: List<FileInfo>)

/**
 * 本地内嵌服务的 HTTP 客户端（127.0.0.1，系统分配端口）。
 * 每个请求都携带进程级随机令牌；所有方法失败时抛出带原因的 ApiException，不再静默返回空值。
 */
class BackendApi(private val baseUrl: String, private val token: String) {

    private val client = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun errorMessage(resp: Response, raw: String): String {
        val serverMsg = runCatching { JSONObject(raw).optString("error") }.getOrNull()
            ?.takeIf { it.isNotBlank() }
        if (serverMsg != null) return serverMsg
        if (resp.code == 401) return "未授权（请重启应用以刷新令牌）"
        val detail = if (raw.isNotBlank()) "：${raw.trim().take(160)}" else ""
        return "服务返回错误 HTTP ${resp.code}$detail"
    }

    // OkHttp 在自己的线程池读取响应。界面离开或取消查询时同步取消本地 HTTP 调用。
    private suspend fun request(path: String, body: String? = null): String =
        suspendCancellableCoroutine { continuation ->
            val builder = Request.Builder().url(baseUrl + path).header("X-JM-Token", token)
            if (body != null) builder.post(body.toRequestBody(jsonMedia))
            val call = client.newCall(builder.build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWith(Result.failure(ApiException("无法连接本地服务：${e.message ?: e.javaClass.simpleName}")))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            val raw = it.body?.string().orEmpty()
                            if (!it.isSuccessful) throw ApiException(errorMessage(it, raw))
                            raw
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
        }

    /** 本子详情 */
    suspend fun getAlbum(id: String): AlbumDetail = withContext(Dispatchers.Default) {
        val json = JSONObject(request("/api/album/$id"))
        val photosArr = json.getJSONArray("photos")
        val photos = buildList {
            for (i in 0 until photosArr.length()) {
                val p = photosArr.getJSONObject(i)
                add(PhotoItem(p.getString("id"), p.optString("title", "")))
            }
        }
        val tags = buildList {
            val arr = json.optJSONArray("tags") ?: JSONArray()
            for (i in 0 until arr.length()) add(arr.optString(i))
        }
        AlbumDetail(
            id = json.getString("id"),
            title = json.optString("title", ""),
            author = json.optString("author", ""),
            tags = tags,
            description = json.optString("description", ""),
            photoCount = json.optInt("photo_count", photos.size),
            photos = photos,
        )
    }

    /** 章节图片总数（失败抛异常，不再伪装成 0） */
    suspend fun getPhotoImageCount(photoId: String): Int {
        return JSONObject(request("/api/photo/$photoId")).optInt("image_count", 0)
    }

    /** 提交下载任务；成功返回任务 ID，失败抛出带原因的 ApiException */
    suspend fun submitDownload(id: String, type: String, settings: DownloadSettings): String {
        val body = settings.toJson().put("id", id).put("type", type).toString()
        val json = JSONObject(request("/api/download", body))
        if (!json.optBoolean("ok", false)) {
            throw ApiException(json.optString("error", "提交下载失败"))
        }
        return json.optString("id", id)
    }

    /** 通知本地服务更新代理 */
    suspend fun updateProxy(proxy: String) {
        val json = JSONObject(request("/api/proxy", JSONObject().put("proxy", proxy).toString()))
        if (!json.optBoolean("ok", false)) throw ApiException(json.optString("error", "更新代理失败"))
    }

    /** 取消任务 */
    suspend fun cancelTask(taskId: String) {
        val json = JSONObject(request("/api/cancel/$taskId", "{}"))
        if (!json.optBoolean("ok", false)) throw ApiException(json.optString("error", "取消失败"))
    }

    /** 任务列表 */
    suspend fun getTasks(): List<TaskInfo> = withContext(Dispatchers.Default) {
        val arr = JSONArray(request("/api/tasks"))
        buildList {
            for (i in 0 until arr.length()) {
                val t = arr.getJSONObject(i)
                add(
                    TaskInfo(
                        id = t.optString("id", ""),
                        type = t.optString("type", ""),
                        status = t.optString("status", ""),
                        progress = t.optInt("progress", 0),
                        message = t.optString("message", ""),
                        done = t.optInt("done", 0),
                        total = t.optInt("total", 0),
                        active = t.optBoolean("active", false),
                    )
                )
            }
        }
    }

    /** 已下载文件列表（含实际下载目录路径） */
    suspend fun getFiles(): FileListResult = withContext(Dispatchers.Default) {
        val json = JSONObject(request("/api/files"))
        val arr = json.getJSONArray("files")
        val list = buildList {
            for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                add(FileInfo(f.getString("path"), f.optLong("size", 0), f.optLong("time", 0L)))
            }
        }
        FileListResult(json.optString("base", ""), list)
    }

    /** 删除文件或文件夹；失败抛出异常 */
    suspend fun deletePath(path: String) {
        val json = JSONObject(request("/api/delete", JSONObject().put("path", path).toString()))
        if (!json.optBoolean("ok", false)) throw ApiException(json.optString("error", "删除失败"))
    }

    // 预览已有 Python 临时缓存。只保留 Coil 的内存缓存，不在磁盘缓存或 URL 中记录凭据。
    private fun image(context: Context, path: String) = ImageRequest.Builder(context)
        .data(baseUrl + path)
        .setHeader("X-JM-Token", token)
        .diskCachePolicy(CachePolicy.DISABLED)
        .build()

    fun cover(context: Context, albumId: String) = image(context, "/api/cover/$albumId")

    fun preview(context: Context, photoId: String, index: Int, thumb: Boolean = false, retry: Int = 0): ImageRequest {
        val query = if (thumb) "size=thumb" else "retry=$retry"
        return image(context, "/api/preview/$photoId/$index?$query")
    }
}
