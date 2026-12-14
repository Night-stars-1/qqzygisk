package com.qm.qqzygisk.hook.app.chat

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlin.math.roundToInt

/** 一张卡只绑定一个链接，点击始终打开消息中的原地址。 */
internal class LinkPreviewCard @JvmOverloads constructor(
    context: Context,
    val url: String,
    outgoing: Boolean,
    plainText: Boolean,
    telegram: Boolean = false,
    private val onVisibility: (LinkPreviewCard) -> Unit,
) : PreviewLayout(context, outgoing, telegram) {
    private val site = url.toHttpUrl().host
    private val corners = PreviewCorners(this, dp(if (telegram) 8 else 11), bottomOnly = !telegram)
    val preferredWidth = minOf(dp(263), (resources.displayMetrics.widthPixels * 0.65f).roundToInt())
    private val blue = if (outgoing) ink else color(0xff0969da, 0xff79c0ff)
    private val pink = if (outgoing) ink else color(0xffd93372, 0xffff86ae)
    private var displayed: LinkPreviewData? = null
    private var originalWidth = 0
    private var appliedWidth = -1
    private var fullWidth = 0
    private var reveal: ValueAnimator? = null
    private var fullHeight = 0
    private var visibleHeight = 0
    private val load = Runnable { if (isAttachedToWindow) LinkPreviewLoader.subscribe(this) }

    init {
        minimumWidth = dp(247)
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            if (telegram) topMargin = dp(7) else if (plainText) topMargin = dp(8)
        }
        if (bubbleColors != null) {
            val accent = if (bubbleColors == QQBubbleColors.SENT) muted else color(0xff0099ff, 0xff7a95cc)
            val stripe = dp(3)
            background = LayerDrawable(arrayOf(ColorDrawable(bubbleColors.inset), ColorDrawable(accent))).apply {
                setLayerWidth(1, stripe)
                setLayerGravity(1, Gravity.LEFT or Gravity.FILL_VERTICAL)
            }
            // 给竖线留出位置，避免横版封面覆盖竖线或遮住图片内容。
            setPadding(stripe, 0, 0, 0)
        } else {
            // QQ 原生气泡中正文和预览之间是平直的分界，只保留下方两个圆角。
            setBackgroundColor(if (outgoing) color(0x0d000000, 0x13000000) else color(0x0811263a, 0x11ffffff))
        }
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

    // MATCH_PARENT 子视图不会撑开按正文包裹的父布局，混排和回复也要给气泡留出空间。
    fun sizeBubble(bubble: LinearLayout, textWidth: Int) {
        if (bubble.minimumWidth != appliedWidth) originalWidth = bubble.minimumWidth
        val width = maxOf(minimumWidth, textWidth) + horizontalSpace(bubble)
        fullWidth = maxOf(originalWidth, width)
        if (reveal == null) applyWidth(bubble, fullWidth)
    }

    // 回复气泡把右边距留在子项上。撑开气泡和测量卡片内容要使用同一组边距。
    private fun horizontalSpace(bubble: LinearLayout): Int {
        val margins = layoutParams as LayoutParams
        return bubble.paddingLeft + bubble.paddingRight + margins.leftMargin + margins.rightMargin
    }

    private fun applyWidth(bubble: LinearLayout, width: Int) {
        appliedWidth = width
        if (bubble.minimumWidth != width) bubble.minimumWidth = width
    }

    fun restoreWidth(bubble: LinearLayout) {
        reveal?.end()
        // 宿主可能已经为下一条消息设置了新宽度。
        if (bubble.minimumWidth == appliedWidth) bubble.minimumWidth = originalWidth
        appliedWidth = -1
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // LinearLayout 第二次统一 MATCH_PARENT 宽度时，只改变可见范围，保留首轮排好的内容。
        if (telegram && reveal != null && fullHeight > 0 && MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY &&
            MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
        ) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
            return
        }
        super.onMeasure(cardWidthSpec(widthMeasureSpec), heightMeasureSpec)
        // 展开时只改变可见范围，避免封面和文字逐帧缩放。
        if (reveal != null && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.EXACTLY) {
            fullHeight = measuredHeight
            setMeasuredDimension(measuredWidthAndState, minOf(fullHeight, visibleHeight))
        }
    }

    private fun cardWidthSpec(widthMeasureSpec: Int): Int {
        val bubble = parent as? LinearLayout
        val video = displayed?.metadata?.detail as? PreviewDetail.Bilibili
        val needsBubbleWidth = telegram || getChildAt(0) is GitHubRepositoryCard ||
            (video?.kind == "视频" && displayed?.thumbnail != null)
        if (needsBubbleWidth && bubble != null && MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.AT_MOST) {
            // QQ 统一宽度前已固定高度，首轮就按气泡宽度计算仓库名换行和视频封面高度。
            var contentWidth = maxOf(fullWidth, bubble.minimumWidth) - horizontalSpace(bubble)
            for (i in 0 until bubble.childCount) {
                val child = bubble.getChildAt(i)
                if (child === this) break
                if (child.visibility != GONE) contentWidth = maxOf(contentWidth, child.measuredWidth)
            }
            if (contentWidth in 1 until MeasureSpec.getSize(widthMeasureSpec)) {
                return MeasureSpec.makeMeasureSpec(contentWidth, MeasureSpec.EXACTLY)
            }
        }
        return widthMeasureSpec
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 缓存命中时直接参与首次布局，仅延迟网络请求，跳过快速滚动经过的行。
        if (!LinkPreviewLoader.displayCached(this)) postDelayed(load, 250L)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(load)
        LinkPreviewLoader.unsubscribe(this)
        reveal?.end()
        super.onDetachedFromWindow()
    }

    fun hidePreview() {
        if (visibility == GONE) return
        reveal?.end()
        visibility = GONE
        displayed = null
        removeAllViews()
        onVisibility(this)
    }

    fun display(data: LinkPreviewData, animate: Boolean) {
        if (!isAttachedToWindow || (visibility == VISIBLE && displayed === data)) return
        removeAllViews()
        when (val detail = data.metadata.detail) {
            is PreviewDetail.GitHub -> github(data.metadata, detail)
            is PreviewDetail.Bilibili -> bilibili(data, detail)
            is PreviewDetail.Site -> addView(SitePreviewCard(context, outgoing, telegram, data, detail))
            null -> web(data)
        }
        displayed = data
        if (visibility != VISIBLE) {
            visibility = VISIBLE
            onVisibility(this)
            // 只对已显示的消息首次异步加载做过渡。缓存命中、回收重绑都直接使用完整高度。
            val bubble = parent as? LinearLayout
            if (animate && bubble?.isLaidOut == true && bubble.isShown && ValueAnimator.areAnimatorsEnabled()) {
                expand(bubble)
            }
        }
    }

    fun reserveTime(space: Int) {
        val params = layoutParams as? LayoutParams ?: return
        if (reveal != null || params.bottomMargin == space) return
        params.bottomMargin = space
        requestLayout()
    }

    private fun expand(bubble: LinearLayout) {
        val params = layoutParams as? LayoutParams ?: return
        val top = params.topMargin
        val bottom = params.bottomMargin
        if (top < 0 || bottom < 0) return
        val startWidth = bubble.width
        fullHeight = 0
        reveal = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 200L
            addUpdateListener {
                val progress = it.animatedFraction
                // 短链接会撑宽右对齐气泡，宽度也从原消息尺寸开始过渡。
                if (telegram && startWidth in 1 until fullWidth && bubble.minimumWidth == appliedWidth) {
                    applyWidth(bubble, startWidth + ((fullWidth - startWidth) * progress).roundToInt())
                }
                // 先为时间和正文分隔留出空间，剩余高度才用于显示卡片。
                val height = ((fullHeight + top + bottom) * progress).roundToInt()
                params.bottomMargin = minOf(bottom, height)
                params.topMargin = (height - bottom).coerceIn(0, top)
                visibleHeight = (height - top - bottom).coerceAtLeast(0)
                if (progress >= 1f) reveal = null
                requestLayout()
            }
        }
        reveal?.start()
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
        if (repo.kind == "仓库" && meta.title == repo.repository) {
            addView(GitHubRepositoryCard(context, outgoing, telegram, meta, repo))
            return
        }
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
