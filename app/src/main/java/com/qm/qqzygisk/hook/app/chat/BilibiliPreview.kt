package com.qm.qqzygisk.hook.app.chat

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document
import java.util.Locale

/** 从 B 站页面自身读取信息，避免把推荐列表中的其他视频当作当前视频。 */
internal object BilibiliPreview {
    private val suffix = Regex("""(?:_哔哩哔哩(?:_bilibili)?| - 哔哩哔哩|-bilibili)$""", RegexOption.IGNORE_CASE)
    private val videoStats = Regex("""视频播放量\s*(\d+)、弹幕量\s*(\d+)""")

    fun parse(url: HttpUrl, document: Document, base: LinkPreviewMetadata): LinkPreviewMetadata {
        val section = url.pathSegments.firstOrNull()
        val kind = when {
            url.host == "live.bilibili.com" || section == "live" -> "直播"
            url.host == "space.bilibili.com" || section == "space" -> "个人空间"
            url.host == "t.bilibili.com" || section == "dynamic" -> "动态"
            section == "video" -> "视频"
            section == "bangumi" -> "番剧"
            section == "read" -> "专栏"
            section == "opus" -> "图文"
            else -> "网页"
        }
        val video = kind == "视频"
        val profile = kind == "个人空间"
        val opus = section == "opus"
        val title = when {
            profile -> document.selectFirst(".m-space-info .base .name")?.text()
            opus -> document.selectFirst(".opus-module-title")?.text()
            else -> null
        }?.takeIf { it.isNotBlank() } ?: base.title.replace(suffix, "").trim().ifBlank { base.title }

        val author = document.selectFirst("meta[name=author]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: when {
                video -> document.selectFirst(".main-info .author .text")?.text()
                opus -> document.selectFirst(".opus-module-author__name")?.text()
                else -> null
            }
        val stats = if (video) videoStats.find(base.description) else null
        val description = when {
            profile -> document.selectFirst(".m-space-info .desc .content")?.text()
            opus -> document.selectFirst(".opus-module-content .content-wrapper")?.text()
            stats != null -> base.description.take(stats.range.first).trimEnd(' ', ',', '，').let { if (it == "-") "" else it }
            else -> null
        } ?: base.description

        // 移动版合集中，简介中没有播放量和弹幕数，主视频封面区仍有这两项。
        val cover = if (video) document.selectFirst(".main-cover") else null
        val counts = cover?.select(".count .num")?.takeIf { it.size == 2 }
        val seconds = document.selectFirst("""meta[property="video:duration"]""")?.attr("content")?.toLongOrNull()
        val detail = PreviewDetail.Bilibili(
            kind = kind,
            author = author?.take(64)?.trimEnd { it.isHighSurrogate() },
            duration = seconds?.takeIf { it > 0 }?.let(::previewDuration) ?: cover?.selectFirst(".duration")?.text()?.take(12),
            views = counts?.get(0)?.text()?.take(12) ?: stats?.groupValues?.get(1)?.let(::previewCount),
            comments = counts?.get(1)?.text()?.take(12) ?: stats?.groupValues?.get(2)?.let(::previewCount),
        )
        val image = base.imageUrl ?: when {
            profile -> document.selectFirst(".m-space-info .user-face img")
            opus -> document.selectFirst(".opus-module-content .content-wrapper img")
            else -> cover?.selectFirst("img")
        }?.absUrl("src")
        return base.copy(
            title = title,
            description = description,
            imageUrl = image?.takeIf { it.length <= 4096 }?.toHttpUrlOrNull()?.let {
                if (it.host.endsWith(".hdslb.com")) it.newBuilder().scheme("https").build().toString() else it.toString()
            },
            detail = detail,
        )
    }
}

internal fun previewDuration(seconds: Long): String {
    val time = String.format(Locale.ROOT, "%02d:%02d", seconds / 60 % 60, seconds % 60)
    return if (seconds < 3600) time else (seconds / 3600).toString() + ":" + time
}

internal fun previewCount(raw: String): String? {
    val count = raw.toLongOrNull() ?: return null
    if (count < 10_000) return raw
    val divisor = if (count < 100_000_000) 10_000 else 100_000_000
    val value = String.format(Locale.ROOT, "%.1f", count.toDouble() / divisor).removeSuffix(".0")
    return value + if (divisor == 10_000) "万" else "亿"
}
