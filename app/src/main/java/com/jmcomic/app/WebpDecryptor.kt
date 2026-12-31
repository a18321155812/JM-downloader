package com.jmcomic.app

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * WebP 图片解密器
 * =================
 * 手机上 Chaquopy 的 Pillow 不支持 WebP（缺 libwebp），因此用 Android 原生解码：
 *   1. BitmapFactory 解码 webp 数据（Android 系统原生支持）
 *   2. 移植 jmcomic 的 scramble 分段重排解密算法
 *   3. 按用途重新编码：
 *        - 下载图片 -> JPEG（后缀 .jpg，与内容一致，体积远小于 PNG，img2pdf 可读）
 *        - 预览图片 -> PNG（无损，供界面直接显示和生成缩略图）
 *
 * 资源管理：无论成功失败都会 recycle 位图；compress 的返回值会被检查；失败时不留下半成品。
 */
object WebpDecryptor {

    private const val SCRAMBLE_268850 = 268850
    private const val SCRAMBLE_421926 = 421926
    private const val JPEG_QUALITY = 95

    /**
     * 解码 → 解密 → 保存为 PNG（预览用）
     */
    @JvmStatic
    fun decryptAndSave(
        webpData: ByteArray,
        scrambleId: Int,
        aid: String,
        filename: String,
        savePath: String,
    ): Boolean = decodeAndSave(webpData, scrambleId, aid, filename, savePath, jpeg = false)

    /**
     * 解码 → 解密 → 保存为 JPEG（下载用；文件后缀必须为 .jpg/.jpeg）
     */
    @JvmStatic
    fun decryptAndSaveJpeg(
        webpData: ByteArray,
        scrambleId: Int,
        aid: String,
        filename: String,
        savePath: String,
    ): Boolean = decodeAndSave(webpData, scrambleId, aid, filename, savePath, jpeg = true)

    private fun decodeAndSave(
        webpData: ByteArray,
        scrambleId: Int,
        aid: String,
        filename: String,
        savePath: String,
        jpeg: Boolean,
    ): Boolean {
        var bitmap: Bitmap? = null
        var decoded: Bitmap? = null
        var outFile: File? = null
        try {
            outFile = File(savePath)
            outFile.parentFile?.mkdirs()
            bitmap = BitmapFactory.decodeByteArray(webpData, 0, webpData.size) ?: return false
            // 与 jmcomic of_file_name(url, True) 一致：文件名必须去掉扩展名，否则分割数算错
            val baseName = filename.substringBeforeLast('.')
            val num = getNum(scrambleId, aid.toIntOrNull() ?: 0, baseName)
            if (num > 0) {
                decoded = scrambleDecode(bitmap, num)
            }
            val target = decoded ?: bitmap
            val format = if (jpeg) Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
            val quality = if (jpeg) JPEG_QUALITY else 100
            var ok = false
            FileOutputStream(outFile).use { out ->
                ok = target.compress(format, quality, out)
                out.flush()
            }
            if (!ok || !outFile.exists() || outFile.length() <= 0L) {
                try { outFile.delete() } catch (_: Exception) { }
                return false
            }
            return true
        } catch (e: OutOfMemoryError) {
            try { outFile?.delete() } catch (_: Exception) { }
            return false
        } catch (e: Exception) {
            try { outFile?.delete() } catch (_: Exception) { }
            return false
        } finally {
            try { decoded?.recycle() } catch (_: Exception) { }
            try { bitmap?.recycle() } catch (_: Exception) { }
        }
    }

    /** 图片分割数（与 jmcomic jm_toolkit.get_num 算法一致） */
    private fun getNum(scrambleId: Int, aid: Int, filename: String): Int {
        if (aid < scrambleId) return 0
        if (aid < SCRAMBLE_268850) return 10
        val x = if (aid < SCRAMBLE_421926) 10 else 8
        val s = "$aid$filename"
        val digest = MessageDigest.getInstance("MD5").digest(s.toByteArray())
        // 注意：Byte 是带符号的，必须掩码 0xFF 再格式化，否则负数会输出 8 位导致取错字符
        val hex = digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val num = hex.last().code % x
        return num * 2 + 2
    }

    /** scramble 解密：按行分段重排（与 jmcomic decode_and_save 一致） */
    private fun scrambleDecode(src: Bitmap, num: Int): Bitmap {
        val w = src.width
        val h = src.height
        val decoded = createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(decoded)
        val paint = Paint()
        val moveBase = Math.floorDiv(h, num)
        val over = h % num
        for (i in 0 until num) {
            var move = moveBase
            var ySrc = h - (moveBase * (i + 1)) - over
            var yDst = moveBase * i
            if (i == 0) {
                move += over
            } else {
                yDst += over
            }
            canvas.drawBitmap(
                src,
                Rect(0, ySrc, w, ySrc + move),
                Rect(0, yDst, w, yDst + move),
                paint
            )
        }
        return decoded
    }
}
