package com.qm.qqzygisk.hook.app.chat

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.time.Duration

/** 只读取当前作品的公开信息。页面没有作品数据时保留通用预览。 */
internal object MediaPreview {
    fun parse(site: PreviewSite, url: HttpUrl, page: PreviewPage, base: LinkPreviewMetadata): LinkPreviewMetadata {
        return when (site) {
            PreviewSite.YOUTUBE, PreviewSite.DOUYIN -> video(site, url, page, base)
            PreviewSite.NETEASE, PreviewSite.QQ_MUSIC -> music(site, url, page, base)
            else -> base
        }
    }

    private fun video(site: PreviewSite, url: HttpUrl, page: PreviewPage, base: LinkPreviewMetadata): LinkPreviewMetadata {
        val douyin = site == PreviewSite.DOUYIN
        val item = if (douyin) douyinItem(page.doc, url) else null
        val schema = page.schema?.takeIf { it.optString("@type").endsWith("VideoObject") }
        if (item == null && schema == null && page.meta("og:type")?.startsWith("video") != true &&
            !(douyin && "video" in url.pathSegments && page.meta("og:title") != null)
        ) return base
        val title = item.field("desc") ?: item.field("title") ?: schema.field("name")
            ?: base.title.removeSuffix(" - ${site.label}")
        if (title.isBlank() || title == site.label || title == url.host) return base
        val creator = item?.optJSONObject("author") ?: item?.optJSONObject("media_user")
        val author = creator.field("nickname") ?: creator.field("screen_name")
            ?: page.doc.selectFirst("[itemprop=author] [itemprop=name][content]")?.attr("content")
            ?: schema?.optJSONObject("author").field("name") ?: page.meta("author", "video:actor")
        val video = item?.optJSONObject("video")
        val cover = page.image(video.firstUrl("cover")) ?: base.imageUrl ?: page.image(
            schema.field("thumbnailUrl") ?: schema?.optJSONArray("thumbnailUrl")?.optString(0),
        )
        val seconds = video?.optLong("duration")?.takeIf { it > 0 }?.div(1000)
            ?: (page.meta("duration", "video:duration") ?: schema.field("duration"))?.let {
                it.toLongOrNull() ?: runCatching { Duration.parse(it).seconds }.getOrNull()
            }
        // YouTube 同时列出喜欢数与观看次数，不能将第一项直接当作播放量。
        val action = if (douyin) "LikeAction" else "WatchAction"
        val count = item?.optJSONObject("statistics").field("digg_count") ?: item.field("digg_count")
            ?: page.doc.selectFirst("[itemprop=interactionType][content$=$action] + [itemprop=userInteractionCount]")
                ?.attr("content")
            ?: schema?.optJSONObject("interactionStatistic")
                ?.takeIf { it.optString("interactionType").endsWith(action) }.field("userInteractionCount")
        return base.copy(
            title = title,
            imageUrl = cover,
            detail = PreviewDetail.Site(
                site, author = author?.shortLabel(), kind = "视频",
                duration = seconds?.takeIf { it > 0 }?.let(::previewDuration),
                stats = count?.let(::previewCount)?.let {
                    val number = if (it.last() in "万亿") it.dropLast(1) + " " + it.last() else it
                    number + if (douyin) "赞" else "次观看"
                },
                avatar = page.image(creator.firstUrl("avatar_thumb") ?: creator.field("avatar_url")),
            ),
        )
    }

    private fun douyinItem(doc: Document, url: HttpUrl): JSONObject? {
        val id = url.pathSegments.dropWhile { it != "video" }.getOrNull(1) ?: return null
        val scripts = doc.select("script:not([src])").asSequence().map { it.data().trimStart() }
        if (url.host == "jingxuan.douyin.com") {
            val data = scripts.firstOrNull { it.startsWith("window._SSR_DATA") } ?: return null
            val root = runCatching { JSONObject(data.substringAfter('=')) }.getOrNull()
            return root?.optJSONObject("data")?.optJSONObject("storeState")?.optJSONObject("detail")
                ?.optJSONObject("videoData")?.optJSONObject("result")?.takeIf { it.field("gid") == id }
        }
        val data = scripts
            .firstOrNull { "_ROUTER_DATA" in it && "item_list" in it } ?: return null
        val json = data.substringAfter("_ROUTER_DATA").substringAfter('=').trim().removeSuffix(";")
        val page = runCatching { JSONObject(json) }.getOrNull()
            ?.optJSONObject("loaderData")?.optJSONObject("video_(id)/page")
        return page?.optJSONObject("videoInfoRes")?.optJSONArray("item_list")?.optJSONObject(0)
            ?.takeIf { it.optString("aweme_id") == id }
    }

    private fun music(site: PreviewSite, url: HttpUrl, page: PreviewPage, base: LinkPreviewMetadata): LinkPreviewMetadata {
        val netease = site == PreviewSite.NETEASE
        val path = url.pathSegments
        val kind = when (page.meta("og:type")) {
            "music.song" -> "单曲"
            "music.album" -> "专辑"
            "music.playlist" -> "歌单"
            else -> when {
                "playsong" in path || "songDetail" in path || "song" in path -> "单曲"
                "album" in path || "albumDetail" in path -> "专辑"
                "playlist" in path || "playsquare" in path -> "歌单"
                else -> return base
            }
        }
        val schema = page.schema
        val heading = base.title.substringBefore(" - QQ音乐").removeSuffix(" - 网易云音乐").removeSuffix(" - $kind")
        val embeddedArtist = if (kind != "歌单" && "playsong" !in path) {
            heading.substringAfterLast(" - ", "").substringBefore('（').shortLabel()
        } else null
        val artist = embeddedArtist ?: schema?.optJSONObject("byArtist").field("name")?.shortLabel()
            ?: if (!netease && "playsong" in path) {
                (schema.field("description") ?: base.description.substringAfter("歌手：", "").substringBefore('。')).shortLabel()
            } else null
        val shortTitle = if (netease) schema.field("title") else null
        val name = shortTitle ?: if (embeddedArtist != null) heading.substringBeforeLast(" - ") else heading
        if (name.isBlank() || name == url.host || name == site.label || name == "QQ音乐") return base
        // 网易云原始专辑图可能超过图片大小限制，优先用页面中的歌曲小图。
        val small = if (netease) page.doc.selectFirst(".m-song-img img, img[alt=song-img]")?.attr("src") else null
        val image = page.image(small) ?: base.imageUrl ?: page.image(schema?.optJSONArray("images")?.optString(0))
        if (image == null && artist == null && page.meta("og:type") == null) return base
        return base.copy(
            title = name,
            imageUrl = image?.toHttpUrlOrNull()?.let {
                if (it.host.endsWith(".music.126.net")) it.newBuilder().scheme("https").build().toString() else image
            },
            detail = PreviewDetail.Site(site, author = artist, kind = kind),
        )
    }

    private fun JSONObject?.firstUrl(field: String) = this?.optJSONObject(field)?.optJSONArray("url_list")?.optString(0)
    private fun String.shortLabel() = trim().take(64).trimEnd { it.isHighSurrogate() }.ifBlank { null }
}
