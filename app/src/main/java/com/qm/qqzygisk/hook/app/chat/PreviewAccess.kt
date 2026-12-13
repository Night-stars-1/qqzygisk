package com.qm.qqzygisk.hook.app.chat

import okhttp3.HttpUrl
import org.jsoup.nodes.Document
import java.io.IOException

/** 主页面需要登录或验证，停止解析并跳过后续图片请求。 */
internal class PreviewAccessRequired : IOException()

internal object PreviewAccess {
    private val gateHosts = setOf("login", "signin", "passport", "captcha", "sso")
    private val gatePath = Regex(
        """^/(?:[a-z]{2}(?:-[a-z]{2})?/)?(?:(?:auth|user|users|account|accounts|passport|sso|i/flow)/)?""" +
            """(?:log-?in|sign-?in|captcha|security-check|verify|unhuman|wappoc_appmsgcaptcha)(?:\.(?:html?|php|aspx?))?/?$""",
    )
    private val gateLabel = Regex(
        """(?:请先|请|需要|用户|会员|账号|帐号|密码|扫码|快速|统一|安全)?登[录入](?:后继续|后访问|注册)?|""" +
            """(?:安全|身份|访问|人机|滑块|登录|操作|网络安全)?验证(?:码|中心)?|安全检查|访问异常|环境异常|""" +
            """(?:please )?(?:log ?in|sign ?in)(?: required| to .{1,50})?|authentication required|""" +
            """captcha|security (?:check|verification)|verify (?:that )?you(?: are|'re) (?:a )?human|""" +
            """sina visitor system|just a moment(?:\.{3}|…)?|attention required!|403 forbidden""",
        RegexOption.IGNORE_CASE,
    )
    private val separator = Regex("""\s+[-–—/·]\s+|[|｜_•]""")

    // 只看明确的认证入口，不扫描查询参数中的回跳地址或聊天正文。
    fun checkAddress(url: HttpUrl) {
        val path = url.encodedPath.lowercase()
        if (url.host.substringBefore('.') in gateHosts || gatePath.matches(path) ||
            path.startsWith("/mp/wappoc_appmsgcaptcha") || path.startsWith("/cdn-cgi/challenge-platform/") ||
            (url.host == "accounts.google.com" && "signin" in url.pathSegments)
        ) throw PreviewAccessRequired()
    }

    fun checkPage(document: Document, title: String) {
        // 普通文章也可能有登录按钮或评论区验证码，只检查页面标题、主标题及整页验证表单。
        val titles = listOf(title, document.title(), document.selectFirst("h1")?.text().orEmpty())
        if (titles.any { text ->
                text.length in 1..160 && separator.split(text).any { gateLabel.matches(it.trim()) }
            } || document.selectFirst("form#challenge-form, #cf-challenge-running, #challenge-running") != null
        ) throw PreviewAccessRequired()
    }
}
