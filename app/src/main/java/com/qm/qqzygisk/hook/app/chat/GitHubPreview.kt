package com.qm.qqzygisk.hook.app.chat

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import org.jsoup.nodes.Document

/** 先读取 GitHub 页面，只有仓库首页需要补充公开的语言统计。 */
internal object GitHubPreview {
    private val stars = Regex(""""stargazerCount"\s*:\s*(\d+)""")
    private val forks = Regex(""""forksCount"\s*:\s*(\d+)""")

    fun languagesUrl(page: HttpUrl, repo: PreviewDetail.GitHub): HttpUrl? {
        val name = repo.repository ?: return null
        val path = page.pathSegments
        if (repo.kind != "仓库" || path.size !in 2..3 || !path.getOrNull(2).isNullOrEmpty() ||
            !name.equals("${path[0]}/${path[1]}", ignoreCase = true)
        ) return null
        return HttpUrl.Builder().scheme("https").host("api.github.com")
            .addPathSegment("repos").addPathSegment(path[0]).addPathSegment(path[1])
            .addPathSegment("languages").build()
    }

    fun languages(json: String): List<PreviewDetail.GitHub.Language> {
        val counts = JSONObject(json)
        val entries = counts.keys().asSequence().mapNotNull { name ->
            val bytes = (counts.opt(name) as? Number)?.toLong() ?: return@mapNotNull null
            if (bytes > 0 && name.isNotBlank() && name.length <= 64) name to bytes else null
        }.sortedByDescending { it.second }.toList()
        val total = entries.sumOf { it.second.toDouble() }
        // 图例最多四项，合并长尾时仍按整个仓库的字节数计算。
        val shown = if (entries.size <= 4) entries else {
            entries.take(3) + ("其他" to entries.drop(3).sumOf { it.second })
        }
        return shown.map { (name, bytes) -> PreviewDetail.GitHub.Language(name, bytes / total) }
    }

    fun parse(url: HttpUrl, document: Document, base: LinkPreviewMetadata): LinkPreviewMetadata {
        val repo = document.selectFirst("meta[name=octolytics-dimension-repository_nwo]")
            ?.attr("content")?.takeIf { it.isNotBlank() }
        if (repo == null) {
            val profile = document.selectFirst("meta[property='profile:username']")?.attr("content")
            return base.copy(
                title = profile?.takeIf(String::isNotBlank) ?: base.title.removeSuffix(" · GitHub"),
                imageUrl = null,
                detail = PreviewDetail.GitHub(null, if (profile.isNullOrBlank()) "页面" else "个人主页"),
            )
        }
        val path = url.pathSegments
        val section = path.getOrNull(2).orEmpty()
        val kind = when (section) {
            "releases" -> "Release"
            "issues" -> "Issue"
            "pull", "pulls" -> "Pull Request"
            "blob" -> "文件"
            "tree" -> "目录"
            "commit", "commits" -> "提交"
            "discussions" -> "讨论"
            else -> "仓库"
        }
        var title = base.title.removeSuffix(" · GitHub").removeSuffix(" · $repo")
        var summary = base.description.removeSuffix(" - $repo")
            .removePrefix("Contribute to $repo development by creating an account on GitHub.")
        var detail = PreviewDetail.GitHub(repo, kind)
        when (section) {
            "" -> {
                title = repo
                if (summary.isBlank()) {
                    val readme = document.selectFirst("article.markdown-body")
                    summary = readme?.select("p")?.firstOrNull { it.hasText() }?.text()
                        ?: readme?.selectFirst("h1")?.text().orEmpty()
                }
                // GitHub 新版将统计值放在内嵌页面数据中，语言列表有时仅在 JS 执行后加载。
                val payload = document.selectFirst("script[data-target='react-app.embeddedData']")?.data().orEmpty()
                detail = detail.copy(
                    stars = stars.find(payload)?.groupValues?.get(1)
                        ?: document.selectFirst("#repo-stars-counter-star, a[href$='/stargazers'] strong")?.text()?.take(12),
                    forks = forks.find(payload)?.groupValues?.get(1)
                        ?: document.selectFirst("#repo-network-counter, a[href$='/forks'] strong")?.text()?.take(12),
                    language = document.selectFirst("a[href*='/search?l='] span, [itemprop=programmingLanguage]")
                        ?.text()?.takeIf { it.length in 1..32 },
                )
            }
            "releases" -> {
                // 列表只读第一个版本所在的 section，避免版本没有正文时误用下一条的摘要。
                val single = path.getOrNull(3) == "tag"
                val release = if (single) document else document.selectFirst("section[data-release-anchor], section[id^=release-]")
                val heading = release?.selectFirst(if (single) "h1.d-inline" else "a[href*='/releases/tag/']")
                val tagUrl = if (single) url else heading?.absUrl("href")?.toHttpUrlOrNull()
                val tag = tagUrl?.pathSegments?.drop(4)?.joinToString("/")?.takeIf(String::isNotBlank)
                val notes = release?.selectFirst("[data-test-selector=body-content], .markdown-body")
                title = heading?.text()?.takeIf(String::isNotBlank) ?: title.removePrefix("Release ")
                summary = notes?.selectFirst("p, li")?.text() ?: notes?.text() ?: summary
                detail = detail.copy(tag = tag?.take(64))
            }
            "issues", "pull", "discussions" -> {
                val number = path.getOrNull(3)?.toIntOrNull()
                if (number != null) {
                    title = document.selectFirst("h1 .markdown-title, h1 .js-issue-title")?.text()
                        ?: title.substringBefore(" · $kind #$number")
                    detail = detail.copy(tag = "#$number")
                }
            }
        }
        return base.copy(title = title, description = summary, imageUrl = null, detail = detail)
    }
}
