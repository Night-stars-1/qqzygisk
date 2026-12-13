package com.qm.qqzygisk.hook.app.chat

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import com.qm.qqzygisk.hook.utils.Log
import java.util.concurrent.Executors

internal data class LinkPreviewData(
    val metadata: LinkPreviewMetadata,
    val thumbnail: Bitmap?,
    val avatar: Bitmap? = null,
    val gallery: List<Bitmap> = emptyList(),
)

/** 仅在主线程管理订阅和缓存，工作线程只负责本次下载和解析。 */
internal object LinkPreviewLoader {
    private class Pending {
        val request = LinkPreviewHttp()
        val cards = mutableSetOf<LinkPreviewCard>()
    }

    private class Cached(val data: LinkPreviewData?, val expiresAt: Long) {
        fun render(card: LinkPreviewCard) {
            if (data == null) card.hidePreview() else card.display(data)
        }
    }

    // 每份结果至少占一格，大封面按实际内存多占几格，总计最多约 9 MiB。
    private val cache = object : LruCache<String, Cached>(48) {
        override fun sizeOf(key: String, value: Cached): Int {
            val data = value.data ?: return 1
            val bytes = (data.thumbnail?.allocationByteCount ?: 0) + (data.avatar?.allocationByteCount ?: 0) +
                data.gallery.sumOf { it.allocationByteCount }
            return 1 + bytes / (192 * 1024)
        }
    }
    private val pending = mutableMapOf<String, Pending>()
    private val main = Handler(Looper.getMainLooper())
    private val workers = Executors.newFixedThreadPool(3)

    fun displayCached(card: LinkPreviewCard): Boolean {
        val cached = cache.get(card.url) ?: return false
        if (cached.expiresAt <= SystemClock.elapsedRealtime()) return false
        cached.render(card)
        return true
    }

    fun subscribe(card: LinkPreviewCard) {
        if (displayCached(card)) return
        val url = card.url
        val existing = pending[url]
        if (existing != null) {
            existing.cards.add(card)
            return
        }
        val task = Pending()
        task.cards.add(card)
        pending[url] = task
        workers.execute {
            val result = runCatching {
                task.request.load(url) { first ->
                    main.post {
                        if (pending[url] === task) task.cards.forEach { it.display(first) }
                    }
                }
            }
            main.post {
                // 同一链接滚出又滚回时，旧任务可能比新任务更晚返回。
                if (pending[url] !== task) return@post
                pending.remove(url)
                val data = result.getOrNull()
                val ttl = if (data == null) 60_000L else 30 * 60_000L
                val cached = Cached(data, SystemClock.elapsedRealtime() + ttl)
                cache.put(url, cached)
                task.cards.forEach(cached::render)
                if (data == null && result.exceptionOrNull() !is PreviewAccessRequired) {
                    Log.debug("网页预览获取失败：${result.exceptionOrNull()?.javaClass?.simpleName ?: "无网页信息"}")
                }
            }
        }
    }

    fun unsubscribe(card: LinkPreviewCard) {
        val task = pending[card.url] ?: return
        if (task.cards.remove(card) && task.cards.isEmpty()) {
            pending.remove(card.url)
            task.request.cancel()
        }
    }
}
