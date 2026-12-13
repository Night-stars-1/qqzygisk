package com.qm.qqzygisk.hook.app.chat

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.math.roundToInt

/** 一张卡只绑定一个链接，点击始终打开消息中的原地址。 */
internal class LinkPreviewCard(
    context: Context,
    val url: String,
    outgoing: Boolean,
    private val plainText: Boolean,
    private val onVisibility: (LinkPreviewCard) -> Unit,
) : PreviewLayout(context, outgoing) {
    private val site = url.toHttpUrl().host
    private val corners = PreviewCorners(this, dp(11), bottomOnly = true)
    val preferredWidth = minOf(dp(263), (resources.displayMetrics.widthPixels * 0.65f).roundToInt())
    private val blue = if (outgoing) ink else color(0xff0969da, 0xff79c0ff)
    private val pink = if (outgoing) ink else color(0xffd93372, 0xffff86ae)
    private var displayed: LinkPreviewData? = null
    private val load = Runnable { if (isAttachedToWindow) LinkPreviewLoader.subscribe(this) }

    init {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            if (plainText) topMargin = dp(8)
        }
        // 延续宿主气泡的颜色。正文和预览之间是平直的分界，只保留下方两个圆角。
        setBackgroundColor(if (outgoing) color(0x0d000000, 0x13000000) else color(0x0811263a, 0x11ffffff))
        // 只有拿到可展示的内容后才展开气泡。
        visibility = GONE
        setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(intent) }.onFailure {
                Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun draw(canvas: Canvas) = corners.draw(canvas) { super.draw(canvas) }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val bubble = parent as? LinearLayout
        val video = displayed?.metadata?.detail as? PreviewDetail.Bilibili
        if (plainText && bubble != null && MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST &&
            video?.kind == "视频" && displayed?.thumbnail != null
        ) {
            // QQ 先量正文，再统一子视图宽度，此时首轮高度已固定。用正文和气泡的实际宽度算封面高度。
            val contentWidth = maxOf(
                bubble.getChildAt(0).measuredWidth,
                bubble.minimumWidth - bubble.paddingLeft - bubble.paddingRight,
            )
            if (contentWidth in 1 until MeasureSpec.getSize(widthMeasureSpec)) {
                super.onMeasure(MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY), heightMeasureSpec)
                return
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 缓存命中时直接参与首次布局，仅延迟网络请求，跳过快速滚动经过的行。
        if (!LinkPreviewLoader.displayCached(this)) postDelayed(load, 250L)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(load)
        LinkPreviewLoader.unsubscribe(this)
        super.onDetachedFromWindow()
    }

    fun hidePreview() {
        if (visibility == GONE) return
        visibility = GONE
        displayed = null
        removeAllViews()
        onVisibility(this)
    }

    fun display(data: LinkPreviewData) {
        if (!isAttachedToWindow || (visibility == VISIBLE && displayed === data)) return
        removeAllViews()
        when (val detail = data.metadata.detail) {
            is PreviewDetail.GitHub -> github(data.metadata, detail)
            is PreviewDetail.Bilibili -> bilibili(data, detail)
            is PreviewDetail.Site -> addView(SitePreviewCard(context, outgoing, data, detail))
            null -> web(data)
        }
        displayed = data
        if (visibility != VISIBLE) {
            visibility = VISIBLE
            onVisibility(this)
        }
    }

    private fun web(data: LinkPreviewData) {
        val row = row().apply { inset(12, 10) }
        val labels = column()
        labels.addView(label(site, 12f, blue).apply {
            textDirection = View.TEXT_DIRECTION_LTR
            ellipsize = TextUtils.TruncateAt.MIDDLE
        })
        val meta = data.metadata
        if (meta.title.isNotBlank() && meta.title != site) labels.line(meta.title, top = 3)
        labels.summary(meta, top = 3)
        row.addView(labels, flexible())
        data.thumbnail?.let { row.addView(image(it, 6), square(58)) }
        addView(row)
    }

    private fun github(meta: LinkPreviewMetadata, repo: PreviewDetail.GitHub) {
        val body = column().apply { inset(13, 12) }
        val header = row()
        val version = repo.tag?.takeUnless { meta.title.contains(it, ignoreCase = true) }
        val badge = listOfNotNull(repo.kind, version).joinToString("  ")
        val release = repo.kind == "Release"
        header.addView(label("GitHub", 13f, ink, bold = true).apply {
            icon(PreviewIcon.GITHUB, 19, ink, 6)
        }, flexible())
        header.addView(label(badge, 11f, if (release && !outgoing) color(0xff116329, 0xff7ee787) else blue, bold = true).apply {
            maxWidth = preferredWidth / 2
            background = rounded(
                when {
                    outgoing -> 0x33ffffff
                    release -> color(0xffdafbe1, 0xff143922)
                    else -> color(0xffddf4ff, 0xff142e4c)
                }, 6,
            )
            inset(7, 3)
        })
        body.addView(header)
        val repoName = repo.repository
        if (!repoName.isNullOrBlank() && meta.title != repoName) {
            body.addView(label(repoName, 12f, blue).apply {
                ellipsize = TextUtils.TruncateAt.MIDDLE
                textDirection = View.TEXT_DIRECTION_LTR
            }, below(9))
        }
        body.line(meta.title, top = if (body.childCount == 1) 10 else 4, size = 16f)
        body.summary(meta, top = 5, lines = if (release) 3 else 2)
        val stats = row()
        repo.stars?.takeIf { it.isNotBlank() }?.let {
            stats.metric(it, PreviewIcon.STAR, "星标", muted, if (outgoing) ink else color(0xffbc8300, 0xffe3b341))
        }
        repo.forks?.takeIf { it.isNotBlank() }?.let { stats.metric(it, PreviewIcon.FORK, "分叉", muted) }
        repo.language?.takeIf { it.isNotBlank() }?.let {
            stats.addView(label(it, 12f, muted), flexible())
        }
        if (stats.childCount > 0) body.addView(stats, below(10))
        addView(body)
    }

    private fun bilibili(data: LinkPreviewData, info: PreviewDetail.Bilibili) {
        val meta = data.metadata
        val profile = info.kind == "个人空间"
        val thumbnail = data.thumbnail?.takeUnless { profile }
        if (thumbnail != null) addView(cover(thumbnail, videoStats(info, Color.WHITE)))
        val body = column().apply { inset(13, 12) }
        val heading = row()
        val labels = column()
        labels.line(meta.title, top = 0)
        if (thumbnail == null || info.kind != "视频") labels.summary(meta, top = 4)
        heading.addView(labels, flexible())
        if (profile && data.thumbnail != null) heading.addView(image(data.thumbnail, 25), square(50))
        body.addView(heading)
        if (thumbnail == null) videoStats(info, muted)?.let { body.addView(it, below(7)) }
        val footer = row()
        footer.addView(label("哔哩哔哩", 12f, pink, bold = true).apply {
            icon(PreviewIcon.BILIBILI, 17, pink, 4)
        })
        val credit = info.author?.takeIf { it.isNotBlank() && it != meta.title }?.let {
            if (info.kind == "视频") "UP  $it" else it
        } ?: info.kind
        footer.addView(label(credit, 12f, muted).apply { gravity = Gravity.END }, flexible(start = 8))
        body.addView(footer, below(9))
        addView(body)
    }

    private fun videoStats(info: PreviewDetail.Bilibili, tint: Int): LinearLayout? {
        val stats = row()
        info.views?.let { stats.metric(it, PreviewIcon.PLAY, "播放", tint) }
        info.comments?.let { stats.metric(it, PreviewIcon.DANMAKU, "弹幕", tint) }
        info.duration?.let {
            stats.addView(label(it, 12f, tint, bold = true).apply { gravity = Gravity.END }, flexible())
        }
        return stats.takeIf { it.childCount > 0 }
    }

    private fun LinearLayout.metric(value: String, symbol: PreviewIcon, name: String, tint: Int, iconTint: Int = tint) {
        addView(label(value, 12f, tint).apply {
            icon(symbol, 14, iconTint, 4)
            contentDescription = "$name $value"
            setPadding(0, 0, dp(12), 0)
        })
    }
}
