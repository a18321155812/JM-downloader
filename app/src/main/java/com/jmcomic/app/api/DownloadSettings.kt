package com.jmcomic.app.api

import org.json.JSONObject

/**
 * 下载配置（与内嵌后端 main.py 的配置字段一一对应）
 */
data class DownloadSettings(
    // 基本下载
    val imageThreads: Int = 4,
    val photoThreads: Int = 2,
    val decode: Boolean = true,
    val cache: Boolean = true,
    val rule: String = "Bd_Aauthoroname_Pname",
    val clientType: String = "api",
    val retryTimes: Int = 5,
    val proxy: String = "",
    // PDF：4.4.0 起每次下载都固定生成，不再提供开关。
    val pdfPassword: String = "",
    val pdfRule: String = "{Aid}_{Pname}",
    // ZIP
    val zip: Boolean = false,
    val zipFormat: String = "标准ZIP",
    val zipPassword: String = "",
    val zipLevel: String = "photo",
    // 封面
    val cover: Boolean = false,
    // 登录
    val login: Boolean = false,
    val username: String = "",
    val password: String = "",
) {
    /** 转成后端 API 需要的 JSON（包含密码，仅用于本地回环请求） */
    fun toJson(): JSONObject = JSONObject().apply {
        put("image_threads", imageThreads)
        put("photo_threads", photoThreads)
        put("decode", decode)
        put("cache", cache)
        put("rule", rule)
        put("client_type", clientType)
        put("retry_times", retryTimes)
        put("proxy", proxy)
        // 4.4.0 起 PDF 是固定交付物：始终发送 true，旧版本保存的 false 或旧客户端的请求都会被后端忽略。
        put("pdf", true)
        put("pdf_password", pdfPassword)
        put("pdf_delete", true)
        put("pdf_rule", pdfRule)
        put("zip", zip)
        put("zip_format", zipFormat)
        put("zip_password", zipPassword)
        put("zip_level", zipLevel)
        put("cover", cover)
        put("login", login)
        put("username", username)
        put("password", password)
    }

    /** 写入 SharedPreferences 的 JSON：密码类字段绝不落盘 */
    fun toStorageJson(): JSONObject = toJson().apply {
        put("password", "")
        put("pdf_password", "")
        put("zip_password", "")
    }

    companion object {
        fun fromJson(j: JSONObject): DownloadSettings = DownloadSettings(
            imageThreads = j.optInt("image_threads", 4).coerceIn(1, 8),
            photoThreads = j.optInt("photo_threads", 2).coerceIn(1, 4),
            decode = j.optBoolean("decode", true),
            cache = j.optBoolean("cache", true),
            rule = j.optString("rule", "Bd_Aauthoroname_Pname"),
            clientType = j.optString("client_type", "api"),
            retryTimes = j.optInt("retry_times", 5).coerceIn(0, 20),
            proxy = j.optString("proxy", ""),
            pdfPassword = "", // 密码仅保存在内存中
            pdfRule = j.optString("pdf_rule", "{Aid}_{Pname}"),
            zip = j.optBoolean("zip", false),
            zipFormat = j.optString("zip_format", "标准ZIP"),
            zipPassword = "", // 密码仅保存在内存中
            zipLevel = j.optString("zip_level", "photo"),
            cover = j.optBoolean("cover", false),
            login = j.optBoolean("login", false),
            username = j.optString("username", ""),
            password = "", // 密码仅保存在内存中
        )

        val RULES = listOf(
            "Bd_Aauthoroname_Pname",
            "Bd_Aidoname_Pname",
        )
        val RULES_LABEL = mapOf(
            "Bd_Aauthoroname_Pname" to "[作者名]/章节名",
            "Bd_Aidoname_Pname" to "[ID名]/章节名",
        )

        // 安卓版不支持 7z（需要 C 扩展/额外运行时），只提供标准 ZIP 和加密 ZIP
        val ZIP_FORMATS = listOf("标准ZIP", "加密ZIP(AES)")
        val ZIP_LEVELS = listOf("photo", "album")
        val ZIP_LEVEL_LABELS = mapOf("photo" to "每章打包", "album" to "整本打包")
        val CLIENT_TYPES = listOf("api", "html")
        val CLIENT_TYPE_LABELS = mapOf("api" to "API（推荐）", "html" to "HTML 网页模式")
    }
}
