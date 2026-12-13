package com.qm.qqzygisk.hook.app.chat

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object MessageLink {
    // 匹配完整协议头，避免把其他协议里的域名单独当成网页。
    private val candidate = Regex(
        """(?<![A-Za-z0-9_./@+%-])(?:([A-Za-z][A-Za-z0-9+.-]*+://)|(?<![=:]))""" +
            """([A-Za-z0-9][A-Za-z0-9.-]*\.[A-Za-z0-9-]++|\[[A-Fa-f0-9:]+\])""" +
            """(?::[0-9]++)?(?![A-Za-z0-9_@%:-]|\.[A-Za-z0-9-])""" +
            """(?:[/?#][^\s\p{Z}\p{Cc}\p{Cf}<>"'“”‘’「」『』《》【】（），。！？；：、…]*+)?""",
    )

    // 无协议的地址只识别常见网页后缀，避免因 README.md 等文件名发起请求。
    private val bareSuffixes = setOf(
        "com", "cn", "net", "org", "gov", "edu", "io", "me", "cc", "co", "tv", "app", "dev",
        "ai", "xyz", "info", "top", "link", "site", "tech", "vip", "cloud", "gg", "hk", "tw", "jp", "uk",
    )

    fun fromItem(item: Any?): String? {
        val record = item?.let { NtMsgAccess.invokeNoArg(it, "getMsgRecord") } ?: return null
        val elements = NtMsgAccess.invokeNoArg(record, "getElements") as? Iterable<*> ?: return null
        // 回复的引用内容在 ReplyElement 中，仅扫描本条消息的普通文字，跳过 @ 昵称。
        for (element in elements) {
            if (element == null) continue
            val text = NtMsgAccess.invokeNoArg(element, "getTextElement") ?: continue
            if (NtMsgAccess.invokeNoArg(text, "getAtType") != 0) continue
            val content = NtMsgAccess.invokeNoArg(text, "getContent") as? String ?: continue
            first(content)?.let { return it }
        }
        return null
    }

    fun first(text: String): String? {
        if ('.' !in text && '[' !in text) return null
        for (match in candidate.findAll(text)) {
            if (match.range.last - match.range.first >= 4096) continue
            val scheme = match.groupValues[1].lowercase()
            if (scheme.isNotEmpty() && scheme != "https://" && scheme != "http://") continue
            val host = match.groupValues[2].lowercase()
            if (scheme.isEmpty() && !isBareWebHost(host)) continue
            val url = trimPunctuation(match.value)
            val absolute = if (scheme.isEmpty()) "https://$url" else url
            if (absolute.toHttpUrlOrNull() != null) return absolute
        }
        return null
    }

    private fun isBareWebHost(host: String): Boolean =
        host == "youtu.be" || host == "s.team" || host.substringAfterLast('.') in bareSuffixes ||
            (host.startsWith("www.") && host.indexOf('.', 4) > 4)

    private fun trimPunctuation(value: String): String {
        var parentheses = 0
        var brackets = 0
        for ((index, char) in value.withIndex()) {
            when (char) {
                '(' -> parentheses++
                '[' -> brackets++
                ')' -> if (--parentheses < 0) return value.take(index).trimEnd(*trailing)
                ']' -> if (--brackets < 0) return value.take(index).trimEnd(*trailing)
            }
        }
        return value.trimEnd(*trailing)
    }

    private val trailing = charArrayOf('.', ',', ';', ':', '?', '!', '}')
}
