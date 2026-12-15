package com.qm.qqzygisk.hook.app.chat

import android.graphics.BitmapFactory
import com.qm.qqzygisk.hook.utils.ImageDownloader
import com.qm.qqzygisk.hook.utils.ImageDownloader.DownloadedImage
import com.qm.qqzygisk.hook.utils.Log
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest

/** 保存面板只持有本条图片消息，每次预览重新解析原图位置。 */
internal class ChatImageSource(private val message: Any, private val element: Any, private val picture: Any) {
    private fun string(method: String) = NtMsgAccess.invokeNoArg(picture, method) as? String
    private fun number(method: String) = NtMsgAccess.asLong(NtMsgAccess.invokeNoArg(picture, method))

    fun load(): DownloadedImage {
        checkActive()
        readOriginal(string("getSourcePath"))?.let {
            Log.debug("聊天图片已加载（原图缓存）")
            return it
        }
        val origin = string("getOriginImageUrl").orEmpty()
        fun fetch(url: String?): DownloadedImage? {
            if (url.isNullOrBlank()) return null
            checkActive()
            // CDN 有时返回 HTTP 200 和一段错误文本。只有图像才可交给保存面板。
            return runCatching { image(ImageDownloader.fetch(url).bytes) }.getOrNull()
        }
        val first = NtImageRkeyProvider.url(origin)
        fetch(first)?.let {
            Log.debug("聊天图片已加载（图片地址）")
            return it
        }

        // 链接过期、QQ 刚启动尚未拿到 rkey 或地址为空时，按原消息向 QQ 请求原图。
        checkActive()
        val file = QQOriginalImage.download(message, element)
        checkActive()
        // QQ 下载期间可能刷新了图片地址或授权。若有新地址，优先使用未经客户端转码的文件。
        val latest = string("getOriginImageUrl").orEmpty().ifBlank { origin }
        fetch(NtImageRkeyProvider.url(latest)?.takeIf { it != first })?.let {
            Log.debug("聊天图片已加载（更新后的地址）")
            return it
        }
        (readOriginal(file, fromDownload = true) ?: readOriginal(string("getSourcePath")))?.let {
            Log.debug("聊天图片已加载（QQ 原图）")
            return it
        }
        error("原图暂时不可用")
    }

    private fun readOriginal(path: String?, fromDownload: Boolean = false): DownloadedImage? {
        if (path.isNullOrBlank()) return null
        return runCatching {
            val file = File(path)
            if (!file.isAbsolute || !file.isFile) return null
            val thumbnails = NtMsgAccess.invokeNoArg(picture, "getThumbPath") as? Map<*, *>
            if (thumbnails?.containsValue(path) == true) return null
            val size = file.length()
            if (size !in 1L..ImageDownloader.DEFAULT_MAX_BYTES.toLong()) return null
            val bytes = ByteArray(size.toInt())
            DataInputStream(file.inputStream()).use {
                it.readFully(bytes)
                if (it.read() != -1) return null
            }
            val bounds = BitmapFactory.Options()
            val result = image(bytes, bounds) ?: return null
            // QQ 可能对本地原图转码，奇数边长会向下取偶数。仅信任已匹配原消息、元素和下载类型的回调。
            if (fromDownload && fullSize(bounds.outWidth, bounds.outHeight)) return result
            val hashes = listOfNotNull(string("getMd5HexStr"), string("getOriginImageMd5")).filter { it.length == 32 }
            if (hashes.isEmpty()) return result.takeIf { size == number("getFileSize") }
            val md5 = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
            result.takeIf { hashes.any { hash -> hash.equals(md5, ignoreCase = true) } }
        }.getOrNull()
    }

    private fun fullSize(width: Int, height: Int): Boolean {
        val w = number("getPicWidth")?.toInt() ?: return false
        val h = number("getPicHeight")?.toInt() ?: return false
        return w > 0 && h > 0 && (width == w || width == w - w % 2) && (height == h || height == h - h % 2)
    }

    private fun image(bytes: ByteArray, options: BitmapFactory.Options = BitmapFactory.Options()): DownloadedImage? {
        options.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        val extension = when (options.outMimeType) {
            "image/png" -> "png"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "image/jpeg" -> "jpg"
            else -> return null
        }
        return DownloadedImage(bytes, extension)
    }

    private fun checkActive() {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
    }
}
