package com.qm.qqzygisk.hook.app.chat

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

/** 使用当前 GitHub 页面的仓库信息和正文，不额外访问 API。 */
internal object GitHubPreview {
    private val stars = Regex(""""stargazerCount"\s*:\s*(\d+)""")
    private val forks = Regex(""""forksCount"\s*:\s*(\d+)""")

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
