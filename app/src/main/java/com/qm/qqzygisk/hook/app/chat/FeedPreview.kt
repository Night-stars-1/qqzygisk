package com.qm.qqzygisk.hook.app.chat

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.util.Locale

/** 只读取当前分享页的正文和配图。列表、登录页和缺少正文的空页面保留通用预览。 */
internal object FeedPreview {
    fun parse(site: PreviewSite, url: HttpUrl, page: PreviewPage, base: LinkPreviewMetadata): LinkPreviewMetadata {
        val doc = page.doc
        val path = url.pathSegments
        return when {
            site == PreviewSite.X && "status" in path -> post(site, page, base)
            site == PreviewSite.WEIBO && (path.first() in setOf("status", "detail") ||
                path.first().toLongOrNull() != null && path.getOrNull(1)?.isNotBlank() == true) -> post(site, page, base)
            site == PreviewSite.REDNOTE && path.first() in setOf("explore", "discovery") ->
                note(page, path.last { it.isNotEmpty() }, base)
            site == PreviewSite.ZHIHU && path.first() in setOf("question", "answer", "p") ->
                zhihu(page, path, base)
            site == PreviewSite.WECHAT && path.first() == "s" -> {
                val title = doc.textOf("#activity-name") ?: page.meta("og:title") ?: return base
                val account = doc.textOf("#js_name") ?: page.author()
                base.copy(title = title, detail = PreviewDetail.Site(site, author = account?.take(80)))
            }
            else -> base
        }
    }

    private fun post(site: PreviewSite, page: PreviewPage, base: LinkPreviewMetadata): LinkPreviewMetadata {
        val doc = page.doc
        val x = site == PreviewSite.X
        // 微博移动分享页可能把正文放在内联的首屏数据中，仅读取当前 status。
        val status = if (x) null else doc.select("script:not([src])").asSequence().map { it.data().trimStart() }
            .firstOrNull { it.startsWith("var \$render_data") || it.startsWith("window.\$render_data") }
            ?.let { runCatching { JSONArray(it.substringAfter('=')).optJSONObject(0)?.optJSONObject("status") }.getOrNull() }
        val user = status?.optJSONObject("user")
        val body = status?.field("text")?.let { Jsoup.parseBodyFragment(it).text() }?.takeIf(String::isNotBlank)
            ?: base.description.takeIf { page.meta("og:description", "twitter:description") != null } ?: return base
        val article = doc.selectFirst("article")
        val name = if (x) {
            page.meta("og:title")?.takeIf { " (@" in it }?.substringBefore(" (@")
                ?: page.meta("twitter:creator")
        } else {
            user?.field("screen_name") ?: page.author() ?: base.title.takeIf { it.endsWith("的微博") }?.removeSuffix("的微博")
        }
        val avatar = if (x) {
            page.image(article?.selectFirst("img[src*='/profile_images/']")?.attr("src"))
                ?: base.imageUrl?.takeIf { "/profile_images/" in it }
        } else page.image(user?.field("profile_image_url") ?: page.meta("og:avatar"))

        val images = buildList<String> {
            val pics = status?.optJSONArray("pics")
            if (pics != null) for (i in 0 until minOf(pics.length(), 3)) {
                page.image(pics.optJSONObject(i)?.field("url"))?.let { add(it) }
            }
            if (isEmpty()) {
                base.imageUrl?.let { add(it) }
                for (meta in doc.select("meta[property='og:image'][content]").take(3)) {
                    page.image(meta.attr("content"))?.let { add(it) }
                }
                if (x) article?.select("img[src*='/media/']")?.take(6)?.forEach { img ->
                    page.image(img.attr("src"))?.let { add(it) }
                }
            }
        }.filterNot { it == avatar || "/profile_images/" in it }
            .distinctBy { if (x) it.substringBefore('?') else it }.take(3)
        return base.copy(
            title = body, description = body, imageUrl = images.firstOrNull(),
            detail = PreviewDetail.Site(site, author = name?.take(80), images = images.drop(1), avatar = avatar),
        )
    }

    private fun note(page: PreviewPage, id: String, base: LinkPreviewMetadata): LinkPreviewMetadata {
        if (id.length != 24) return base
        val doc = page.doc
        val note = doc.select("script:not([src])").asSequence().map { it.data().trimStart() }
            .filter { it.startsWith("window.__SETUP_SERVER_STATE__") || it.startsWith("window.__INITIAL_STATE__") }
            .firstNotNullOfOrNull { script ->
                val state = runCatching { JSONObject(script.substringAfter('=')) }.getOrNull()
                val current = state?.optJSONObject("LAUNCHER_SSR_STORE_PAGE_DATA")?.optJSONObject("noteData")
                    ?: state?.optJSONObject("noteData")?.optJSONObject("data")?.optJSONObject("noteData")
                    ?: state?.optJSONObject("note")?.optJSONObject("noteDetailMap")?.optJSONObject(id)?.optJSONObject("note")
                current?.takeUnless { it.field("noteId")?.let { key -> key != id } == true }
            }
        val title = note?.field("title") ?: doc.textOf("#detail-title") ?: page.meta("og:title")?.takeUnless { it == "小红书" }
            ?: note?.field("desc") ?: return base
        val user = note?.optJSONObject("user")
        val name = user.field("nickName") ?: user.field("nickname") ?: doc.textOf(".author .name") ?: page.author()
        val avatar = page.image(user.field("avatar") ?: doc.selectFirst(".author img")?.attr("src"))
        val photo = note?.optJSONArray("imageList")?.optJSONObject(0)
        val cover = base.imageUrl ?: page.image(photo.field("urlDefault") ?: photo.field("url"))
        val count = note?.optJSONObject("interactInfo")?.field("collectedCount")
            ?: page.meta("og:xhs:note_collect") ?: doc.textOf(".collect-wrapper .count")
        return base.copy(
            title = title.removeSuffix(" - 小红书"),
            imageUrl = cover.secureImage(),
            detail = PreviewDetail.Site(
                PreviewSite.REDNOTE, author = name?.take(80), stats = count.metric(" 收藏"), avatar = avatar.secureImage(),
            ),
        )
    }

    private fun String?.secureImage(): String? {
        val url = this?.toHttpUrlOrNull() ?: return null
        return if (url.host.endsWith(".xhscdn.com")) url.newBuilder().scheme("https").build().toString() else this
    }

    private fun zhihu(page: PreviewPage, path: List<String>, base: LinkPreviewMetadata): LinkPreviewMetadata {
        val doc = page.doc
        val kind = when {
            "answer" in path -> "回答"
            path.first() == "p" -> "专栏文章"
            else -> "问题"
        }
        val title = doc.textOf(".QuestionHeader-title, .Post-Title") ?: page.meta("og:title")
            ?: base.title.takeIf { it.endsWith(" - 知乎") } ?: return base
        // 问题页的首条回答可能随排序变化，不将其作者和票数当作问题本身的信息。
        val content = when (kind) {
            "回答" -> doc.selectFirst(".AnswerItem")
            "专栏文章" -> doc.selectFirst(".Post-Main, .Post-content")
            else -> null
        }
        val author = if (kind == "问题") null else content?.textOf(".AuthorInfo-name") ?: page.author()
        val avatar = page.image(content?.selectFirst(".AuthorInfo-avatar")?.attr("src"))
        val votes = content?.selectFirst("meta[itemprop=upvoteCount]")?.attr("content")
            ?: page.schema?.field("upvoteCount")?.takeUnless { kind == "问题" }
        return base.copy(
            title = title.removeSuffix(" - 知乎"), description = content?.textOf(".RichText") ?: base.description,
            imageUrl = null,
            detail = PreviewDetail.Site(
                PreviewSite.ZHIHU, author = author?.take(80), kind = kind, stats = votes.metric(" 人赞同"), avatar = avatar,
            ),
        )
    }

    private fun PreviewPage.author() = meta("og:article:author", "author", "article:author", "twitter:creator")
        ?.takeUnless { "://" in it } ?: schema?.optJSONObject("author")?.field("name")

    private fun Element.textOf(selector: String) = selectFirst(selector)?.text()?.takeIf(String::isNotBlank)

    private fun String?.metric(unit: String): String? {
        if (this == null || length !in 1..16 || !first().isDigit()) return null
        val count = replace(",", "").toLongOrNull() ?: return this + unit
        if (count < 10_000) return String.format(Locale.ROOT, "%,d", count) + unit
        val short = String.format(Locale.ROOT, "%.1f", count / 10_000.0).removeSuffix(".0")
        return short + " 万" + unit.trimStart()
    }
}
