package com.qm.qqzygisk.hook.app.chat

import android.graphics.Bitmap
import com.qm.qqzygisk.hook.utils.ImageDownloader
import okhttp3.Call
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/** 网页、跳转和缩略图都检查目标地址。保留 198.18.0.0/15 供 Fake-IP 代理使用。 */
internal object PreviewDns : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname).filter(::isAllowedAddress)
        if (addresses.isEmpty()) throw UnknownHostException("预览目标地址受限")
        return addresses
    }

    private fun isAllowedAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        val bytes = address.address
        val first = bytes[0].toInt() and 255
        val second = bytes[1].toInt() and 255
        val third = bytes[2].toInt() and 255
        if (bytes.size == 16) {
            // 仅接受全球单播地址，排除 6to4、Teredo 隧道和文档保留段。
            val prefix = (third shl 8) or (bytes[3].toInt() and 255)
            return first in 0x20..0x3f && !(first == 0x20 && second == 0x02) &&
                !(first == 0x20 && second == 0x01 && (prefix == 0 || prefix == 0xdb8))
        }
        return first in 1..223 &&
            !(first == 100 && second in 64..127) &&
            !(first == 192 && second == 0 && (third == 0 || third == 2)) &&
            !(first == 198 && second == 51 && third == 100) &&
            !(first == 203 && second == 0 && third == 113)
    }

    fun allows(url: HttpUrl): Boolean {
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return false
        val host = url.host.trimEnd('.')
        if (host.endsWith(".local") || host.endsWith(".localhost")) return false
        // 部分网络栈直接使用 IP 字面量，不走 Dns.lookup。
        if (':' in host || host.all { it.isDigit() || it == '.' }) {
            return runCatching { isAllowedAddress(InetAddress.getByName(host)) }.getOrDefault(false)
        }
        return '.' in host
    }
}

internal class LinkPreviewHttp {
    @Volatile private var cancelled = false
    @Volatile private var active: Call? = null

    fun cancel() {
        cancelled = true
        active?.cancel()
    }

    fun load(url: String, onCoverReady: (LinkPreviewData) -> Unit): LinkPreviewData? {
        val source = url.toHttpUrlOrNull() ?: return null
        val page = fetch(source, imageOnly = false) ?: return null
        if (page.isImage) {
            val bitmap = ImageDownloader.decode(page.bytes, THUMBNAIL_SIZE) ?: return null
            val name = page.url.pathSegments.last().ifBlank { page.url.host }
            return LinkPreviewData(LinkPreviewMetadata(name, "", null), bitmap)
        }
        val meta = LinkPreviewHtml.parse(page.bytes, page.contentType, page.url, source) ?: return null
        val detail = meta.detail as? PreviewDetail.Site
        val size = when (detail?.site) {
            PreviewSite.YOUTUBE, PreviewSite.STEAM, PreviewSite.X, PreviewSite.WEIBO -> COVER_SIZE
            null -> if (meta.detail is PreviewDetail.Bilibili) COVER_SIZE else THUMBNAIL_SIZE
            else -> 384
        }
        val first = LinkPreviewData(meta, bitmap(meta.imageUrl, size))
        // HTML 缺失标题时会用落地页域名兜底。图片地址也要等解码成功后才算可展示内容。
        val preview = first.takeIf { it.thumbnail != null || meta.hasContent(source.host, page.url.host) }
        if (preview != null && meta.detail is PreviewDetail.GitHub) {
            val endpoint = GitHubPreview.languagesUrl(page.url, meta.detail) ?: return preview
            onCoverReady(preview)
            val languages = runCatching { githubLanguages(endpoint) }.getOrNull()
            if (languages.isNullOrEmpty()) return preview
            return preview.copy(metadata = meta.copy(detail = meta.detail.copy(languages = languages)))
        }
        if (detail == null || (detail.avatar == null && detail.images.isEmpty())) return preview

        // 主图到达即可显示。头像与附图共用额外的时间预算，滚出屏幕时仍可取消。
        preview?.let(onCoverReady)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        val avatar = detail.avatar?.takeUnless { it == meta.imageUrl }?.let { bitmap(it, 96, deadline) }
        val gallery = detail.images.distinct().filterNot { it == meta.imageUrl || it == detail.avatar }
            .take(2).mapNotNull { bitmap(it, 320, deadline) }
        return if (avatar == null && gallery.isEmpty()) preview else first.copy(avatar = avatar, gallery = gallery)
    }

    private fun LinkPreviewMetadata.hasContent(source: String, destination: String): Boolean {
        fun String.domain() = trim().lowercase().removePrefix("https://").removePrefix("http://")
            .removePrefix("www.").trimEnd('/', '.')
        val original = source.domain()
        val finalHost = destination.domain()
        fun String.isContent() = domain().let { it.isNotEmpty() && it != original && it != finalHost }
        if (title.isContent() || description.isContent()) return true
        return when (val info = detail) {
            is PreviewDetail.GitHub -> info.repository != null || info.tag != null
            is PreviewDetail.Bilibili -> info.author != null || info.views != null || info.duration != null || info.comments != null
            is PreviewDetail.Site -> info.author != null || info.stats != null || info.price != null || info.duration != null
            null -> false
        }
    }

    private fun pageAddress(source: HttpUrl): HttpUrl {
        // 抖音普通分享页有时只提供脚本。相同作品的抖音精选页提供公开的标题、封面和作者。
        if (source.host in douyinHosts) {
            val id = douyinVideo.matchEntire(source.encodedPath)?.groupValues?.get(1)
            if (id != null) return HttpUrl.Builder().scheme("https").host("jingxuan.douyin.com")
                .encodedPath("/m/video/$id").build()
        }
        // 网易云网页中的 #/song?id=… 不会随 HTTP 请求发送。仅把已知数字 ID 转换为同站路径。
        if (source.host == "music.163.com" && source.encodedPath == "/") {
            val route = musicRoute.find(source.fragment.orEmpty())
            if (route != null) return source.newBuilder().encodedPath("/" + route.groupValues[1])
                .query("id=" + route.groupValues[2]).fragment(null).build()
        }
        return source
    }

    private fun bitmap(address: String?, size: Int, deadline: Long? = null): Bitmap? {
        val url = address?.toHttpUrlOrNull() ?: return null
        return runCatching {
            val bytes = fetch(url, imageOnly = true, deadline = deadline)?.bytes ?: return null
            ImageDownloader.decode(bytes, size)
        }.getOrNull()
    }

    private fun githubLanguages(url: HttpUrl): List<PreviewDetail.GitHub.Language>? {
        if (cancelled || !PreviewDns.allows(url)) return null
        val request = Request.Builder().url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "qqhook-link-preview")
            .build()
        val call = client.newCall(request)
        call.timeout().timeout(4, TimeUnit.SECONDS)
        active = call
        try {
            if (cancelled) return null
            call.execute().use { response ->
                val body = response.body ?: return null
                if (!response.isSuccessful || body.contentType()?.subtype != "json") return null
                if (body.source().request(16_384L + 1)) return null
                return GitHubPreview.languages(body.string())
            }
        } finally {
            active = null
        }
    }

    private data class Page(
        val url: HttpUrl,
        val contentType: String?,
        val isImage: Boolean,
        val bytes: ByteArray,
    )

    private fun fetch(start: HttpUrl, imageOnly: Boolean, deadline: Long? = null): Page? {
        var url = start
        repeat(5) {
            if (cancelled || (deadline != null && System.nanoTime() >= deadline) || !PreviewDns.allows(url)) return null
            if (!imageOnly) {
                PreviewAccess.checkAddress(url)
                url = pageAddress(url)
            }
            val request = Request.Builder().url(url)
                .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/121.0 Mobile Safari/537.36")
                .header("Accept", if (imageOnly) "image/*" else "text/html,application/xhtml+xml,image/*;q=0.8")
                .apply {
                    if (url.host == "store.steampowered.com") header("Accept-Language", "zh-CN,zh;q=0.9")
                }
                .build()
            val call = client.newCall(request)
            if (deadline != null) call.timeout().deadlineNanoTime(deadline)
            active = call
            try {
                if (cancelled) return null
                call.execute().use { response ->
                    if (!response.isRedirect) return readPage(response, imageOnly)
                    val location = response.header("Location") ?: return null
                    url = url.resolve(location) ?: return null
                }
            } finally {
                active = null
            }
        }
        return null
    }

    private fun readPage(response: Response, imageOnly: Boolean): Page? {
        if (!imageOnly && (response.code == 401 || response.code == 403 || response.code == 407 ||
                response.header("cf-mitigated").equals("challenge", ignoreCase = true))
        ) throw PreviewAccessRequired()
        if (!response.isSuccessful) return null
        val body = response.body ?: return null
        val type = body.contentType()
        val image = type?.type == "image"
        if (imageOnly && !image) return null
        if (!image && type != null && type.subtype != "html" && type.subtype != "xhtml+xml") return null
        // YouTube 移动版把视频标签放在大段脚本之后。
        val limit = if (image || PreviewSite.from(response.request.url) == PreviewSite.YOUTUBE) 1_048_576 else 262_144
        if (image && body.contentLength() > limit) return null
        // 网页只读取头部。按解压后的字节数限制大小，避免无长度响应或压缩内容耗尽内存。
        val stream = body.byteStream()
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (out.size() < limit) {
            val count = stream.read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (count < 0) break
            out.write(buffer, 0, count)
        }
        if (image && out.size() == limit && stream.read() != -1) return null
        return Page(response.request.url, type?.toString(), image, out.toByteArray())
    }

    private companion object {
        const val THUMBNAIL_SIZE = 160
        const val COVER_SIZE = 640
        val douyinHosts = setOf("douyin.com", "www.douyin.com", "m.douyin.com", "www.iesdouyin.com", "iesdouyin.com")
        val douyinVideo = Regex("/(?:share/)?video/([0-9]{10,22})/?")
        val musicRoute = Regex("^/(song|album|playlist|artist)\\?id=([0-9]{1,20})(?:&|$)")
        val client by lazy {
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(PreviewDns)
                .followRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(9, TimeUnit.SECONDS)
                .callTimeout(12, TimeUnit.SECONDS)
                .build()
        }
    }
}
