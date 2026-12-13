package com.qm.qqzygisk.hook.app.chat

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.nio.charset.Charset

internal sealed interface PreviewDetail {
    data class GitHub(
        val repository: String?,
        val kind: String,
        val stars: String? = null,
        val forks: String? = null,
        val language: String? = null,
        val tag: String? = null,
        val languages: List<Language> = emptyList(),
    ) : PreviewDetail {
        data class Language(val name: String, val fraction: Double)
    }

    data class Bilibili(
        val kind: String,
        val author: String? = null,
        val duration: String? = null,
        val views: String? = null,
        val comments: String? = null,
    ) : PreviewDetail

    data class Site(
        val site: PreviewSite,
        val author: String? = null,
        val kind: String? = null,
        val duration: String? = null,
        val stats: String? = null,
        val price: String? = null,
        val discount: String? = null,
        val images: List<String> = emptyList(),
        val avatar: String? = null,
    ) : PreviewDetail
}

internal enum class PreviewSite(val label: String, private vararg val domains: String) {
    YOUTUBE("YouTube", "youtube.com", "youtu.be"),
    DOUYIN("抖音", "douyin.com", "iesdouyin.com"),
    NETEASE("网易云音乐", "music.163.com", "163cn.tv"),
    QQ_MUSIC("QQ 音乐", "y.qq.com"),
    X("X", "x.com", "twitter.com"),
    WEIBO("微博", "weibo.com", "weibo.cn", "t.cn"),
    REDNOTE("小红书", "xiaohongshu.com", "xhslink.com"),
    ZHIHU("知乎", "zhihu.com"),
    WECHAT("微信公众号", "mp.weixin.qq.com"),
    TAOBAO("淘宝", "taobao.com", "tmall.com", "tb.cn"),
    JD("京东", "jd.com", "3.cn"),
    STEAM("Steam", "store.steampowered.com", "s.team");

    companion object {
        fun from(url: HttpUrl) = entries.firstOrNull { site ->
            site.domains.any { url.host == it || url.host.endsWith(".$it") }
        }
    }
}

/** 在站点专属解析中统一处理元数据、相对图片地址及内嵌结构化数据。 */
internal class PreviewPage(val doc: Document) {
    private val fields = buildMap {
        for (tag in doc.select("meta[content]")) {
            val value = tag.attr("content").trim().takeIf(String::isNotBlank) ?: continue
            for (key in attributes) {
                if (tag.hasAttr(key)) putIfAbsent(tag.attr(key).lowercase(), value)
            }
        }
    }

    fun meta(vararg keys: String): String? = keys.firstNotNullOfOrNull { fields[it.lowercase()] }

    fun image(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.length in 1..4096 } ?: return null
        val url = doc.baseUri().toHttpUrlOrNull()?.resolve(value) ?: return null
        return url.toString().takeIf { it.length <= 4096 && url.username.isEmpty() && url.password.isEmpty() }
    }

    val schema: JSONObject? by lazy {
        val items = mutableListOf<JSONObject>()
        fun add(value: Any?, depth: Int) {
            if (depth > 3 || items.size >= 40) return
            when (value) {
                is JSONArray -> for (i in 0 until minOf(40, value.length())) add(value.opt(i), depth + 1)
                is JSONObject -> {
                    if (value.has("@graph")) add(value.opt("@graph"), depth + 1)
                    else items.add(value)
                }
            }
        }
        for (script in doc.select("script[type=application/ld+json]").take(8)) {
            val json = script.data().takeIf { it.length <= 131072 } ?: continue
            add(runCatching { JSONTokener(json).nextValue() }.getOrNull(), 0)
        }
        items.firstOrNull { it.optString("@type").substringAfterLast('/') in contentTypes }
            ?: items.firstOrNull { it.has("title") || it.has("headline") || it.has("name") }
    }

    private companion object {
        val attributes = listOf("property", "name", "itemprop")
        val contentTypes = setOf(
            "VideoObject", "MusicRecording", "MusicAlbum", "SocialMediaPosting", "Article", "NewsArticle",
            "BlogPosting", "Question", "Answer", "QAPage", "Product", "VideoGame", "SoftwareApplication",
        )
    }
}

internal fun JSONObject?.field(key: String): String? = when (val value = this?.opt(key)) {
    is String -> value.trim().takeUnless { it.isBlank() || it == "null" }
    is Number -> value.toString()
    else -> null
}

internal data class LinkPreviewMetadata(
    val title: String,
    val description: String,
    val imageUrl: String?,
    val detail: PreviewDetail? = null,
)

/** 只解析已下载的网页片段。相对地址以重定向后的页面地址和 HTML 的 base 为准。 */
internal object LinkPreviewHtml {
    private val whitespace = Regex("""[\s\p{Z}\p{Cc}]+""")
    private val charset = Regex("""(?i);\s*charset\s*=\s*["']?([^"'\s;]+)""")

    fun parse(bytes: ByteArray, contentType: String?, pageUrl: HttpUrl, source: HttpUrl): LinkPreviewMetadata? {
        val mime = contentType.orEmpty().substringBefore(';').trim().lowercase()
        if (bytes.isEmpty()) return null
        if (mime.isNotEmpty() && mime != "text/html" && mime != "application/xhtml+xml") return null
        // 未指定字符集或声明无效时，交给 jsoup 检测 BOM 和 meta charset。
        val declared = charset.find(contentType.orEmpty())?.groupValues?.get(1)
        val encoding = declared?.let { runCatching { Charset.forName(it).name() }.getOrNull() }
        val document = Jsoup.parse(bytes.inputStream(), encoding, pageUrl.toString())
        val page = PreviewPage(document)
        val title = page.meta("og:title", "twitter:title")?.replace(whitespace, " ")
            ?: document.title().ifBlank { document.selectFirst("h1")?.text().orEmpty() }
        PreviewAccess.checkPage(document, title)
        val description = page.meta("og:description", "twitter:description", "description")
            ?.replace(whitespace, " ").orEmpty()
        val image = listOf("og:image:secure_url", "og:image", "og:image:url", "twitter:image", "twitter:image:src")
            .firstNotNullOfOrNull { page.image(page.meta(it)) }
            ?: page.image(document.selectFirst("link[rel=image_src][href]")?.attr("href"))
        val sourceSite = PreviewSite.from(source)
        val site = sourceSite?.takeIf { PreviewSite.from(pageUrl) == it }
        if (sourceSite != null && title in unavailableTitles) return null
        if (site == null && title.isBlank() && description.isBlank() && image == null) return null
        val base = LinkPreviewMetadata(title.ifBlank { pageUrl.host }, description, image)
        // 同时检查消息里的域名和最终落地页，避免给第三方跳转链接套上可信站点的外观。
        val result = runCatching {
            when {
                source.isGitHub() && pageUrl.isGitHub() -> GitHubPreview.parse(pageUrl, document, base)
                source.isBilibili() && pageUrl.isBilibili() -> BilibiliPreview.parse(pageUrl, document, base)
                site != null -> when (site) {
                    PreviewSite.YOUTUBE, PreviewSite.DOUYIN, PreviewSite.NETEASE, PreviewSite.QQ_MUSIC ->
                        MediaPreview.parse(site, pageUrl, page, base)
                    PreviewSite.STEAM, PreviewSite.TAOBAO, PreviewSite.JD ->
                        StorePreview.parse(site, pageUrl, page, base)
                    else -> FeedPreview.parse(site, pageUrl, page, base)
                }
                else -> base
            }
        }.getOrDefault(base)
        if (site != null && result.detail == null && (title.isBlank() || title == site.label)) return null
        return result.copy(title = result.title.limit(160), description = result.description.limit(320))
    }

    private val unavailableTitles = setOf(
        "商品详情页", "商品详情", "淘宝网 - 淘！我喜欢", "微信公众平台",
    )

    private fun HttpUrl.isGitHub() = host == "github.com" || host == "www.github.com"

    private fun HttpUrl.isBilibili() = host == "bilibili.com" || host.endsWith(".bilibili.com") ||
        host == "b23.tv" || host.endsWith(".b23.tv")

    private fun String.limit(length: Int): String {
        if (this.length <= length) return this
        val end = if (this[length - 1].isHighSurrogate()) length - 1 else length
        return substring(0, end)
    }
}
