package com.qm.qqzygisk.hook.app.chat

import android.graphics.Rect
import android.text.Layout
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/** 变更仅作用于当前行的原生视图。重绑时先还原，绝不改消息、选区、点击和长按回调。 */
internal class TelegramMessageStyle(
    private val row: View,
    record: Any,
    outgoing: Boolean,
) {
    private val density = row.resources.displayMetrics.density
    private val colors = QQBubbleColors.resolve(row.context, outgoing)
    private val time = NtMsgAccess.asLong(NtMsgAccess.invokeNoArg(record, "getMsgTime"))
        ?.takeIf { it > 0 }?.let {
            val instant = if (it > 100_000_000_000L) Instant.ofEpochMilli(it) else Instant.ofEpochSecond(it)
            clock.format(instant.atZone(ZoneId.systemDefault()))
        }.orEmpty()
    private val sent = outgoing && NtMsgAccess.asInt(NtMsgAccess.invokeNoArg(record, "getSendStatus")) in 2..3
    private val background = TelegramBubbleDrawable(density, outgoing, colors, time, sent)
    private val originals = mutableMapOf<View, Original>()
    private var body: LinearLayout? = null
    private var plain: View? = null
    private var originalMaxWidth = -1
    private var originalMinWidth = 0
    private var originalMinHeight = 0
    private var restoreContent: (() -> Unit)? = null
    private var restoreFollow: (() -> Unit)? = null
    private var reply: TelegramReplyStyle? = null

    fun bind(bubble: View, item: Any) {
        restoreFollow = centerFollowButton(bubble)
        when (item.javaClass.name) {
            "com.tencent.mobileqq.aio.msg.FileMsgItem", "com.tencent.mobileqq.aio.msg.OnlineFileMsgItem" -> {
                val file = TelegramFileStyle(density, colors, background)
                restoreContent = file::restore
                file.bind(bubble)
                return
            }
        }
        if (bindPicture(bubble)) return
        val container = bubble.findContainer() ?: return
        val ext = container.getChildAt(0)?.takeIf { it.javaClass.simpleName == "TextExtLinearLayout" } as? LinearLayout
        val content = ext ?: container
        val first = content.getChildAt(0) ?: return
        val quote = (first as? RelativeLayout)?.takeIf { it.javaClass.simpleName == "ReplyTextRelativeLayout" }
        // 只绘制文本、引用和混排，不给图片、语音和独立卡片额外套一层背景。
        if (quote == null && first.javaClass.simpleName != "SelectableFasterTextView" && !content.hasMessageText()) return
        body = content
        remember(content)
        if (quote != null) {
            val style = TelegramReplyStyle(density, colors)
            reply = style
            restoreContent = style::restore
            style.bind(quote)
            // 引用摘要也是 AIOMsgTextView。只处理引用区之后、属于回复正文的直接子项。
            for (i in 1 until content.childCount) {
                val child = content.getChildAt(i)
                if (child.javaClass.simpleName !in textTypes) continue
                if (i == 1 && (2 until content.childCount).all { content.getChildAt(it) is LinkPreviewCard }) {
                    plain = child
                } else {
                    remember(child)
                    child.setPadding(0, 0, 0, 0)
                }
            }
        } else if (ext != null) {
            plain = first
        } else {
            bindMixed(content)
        }
        plain?.let { text ->
            remember(text)
            originalMaxWidth = (text as? TextView)?.maxWidth ?: -1
            originalMinWidth = text.minimumWidth
            originalMinHeight = text.minimumHeight
        }
        refresh()
    }

    // QQ 混排把气泡留白拆到文字的 padding 和图片的 margin 上。外层已统一留白，只保留段间距。
    private fun bindMixed(content: LinearLayout) {
        if (content.orientation != LinearLayout.VERTICAL || content.childCount < 2) return
        val parts = mutableListOf<View>()
        var hasText = false
        var imageWidth = -1
        for (i in 0 until content.childCount) {
            val child = content.getChildAt(i)
            if (child is LinkPreviewCard || child.visibility == View.GONE) continue
            val params = child.layoutParams as? LinearLayout.LayoutParams ?: return
            when (child.javaClass.simpleName) {
                in textTypes -> hasText = true
                "SelectableRoundBubbleImageView", "RoundBubbleImageView" ->
                    imageWidth = maxOf(imageWidth, params.width.coerceAtLeast(0))
                else -> return
            }
            parts += child
        }
        if (!hasText || imageWidth < 0) return

        // 宽图按原尺寸排版，文字跟随图片宽度。小图不把长正文挤成窄列。
        val limit = (maxBubbleWidth() - 2 * dp(SIDE_DP)).coerceAtLeast(1)
        val textLimit = if (imageWidth in dp(180)..limit) imageWidth else limit
        val undo = mutableListOf<() -> Unit>()
        restoreContent = { undo.forEach { it() } }
        parts.forEachIndexed { index, child ->
            val original = child.layoutParams as LinearLayout.LayoutParams
            val adjusted = LinearLayout.LayoutParams(original).apply {
                setMargins(0, if (index == 0) 0 else dp(4), 0, 0)
                // QQ 同时设置了 start/end，布局方向解析时会用它们覆盖左右边距。
                if (isMarginRelative) {
                    marginStart = 0
                    marginEnd = 0
                }
            }
            undo.add { if (child.layoutParams === adjusted) child.layoutParams = original }
            child.layoutParams = adjusted
            if (child.javaClass.simpleName in textTypes) {
                remember(child)
                child.setPadding(0, 0, 0, 0)
                if (child is TextView && child.maxWidth > textLimit) {
                    val oldMax = child.maxWidth
                    undo.add { child.maxWidth = oldMax }
                    child.maxWidth = textLimit
                }
            }
        }
    }

    // 只匹配独立图片。引用缩略图、混排图片和文件封面沿用各自的布局。
    private fun bindPicture(bubble: View): Boolean {
        val holder = (bubble as? ViewGroup)?.getChildAt(0) as? RelativeLayout ?: return false
        if (holder.childCount != 1) return false
        val image = holder.getChildAt(0)
        if (image.javaClass.simpleName != "RoundBubbleImageView") return false
        val original = image.layoutParams as? RelativeLayout.LayoutParams ?: return false
        val inset = background.verticalInset.roundToInt()
        val adjusted = RelativeLayout.LayoutParams(original).apply {
            topMargin = inset
            bottomMargin = inset
        }
        restoreContent = { if (image.layoutParams === adjusted) image.layoutParams = original }
        image.layoutParams = adjusted
        return true
    }

    fun refresh() {
        val content = body ?: return
        val text = plain
        val preview = (0 until content.childCount).firstNotNullOfOrNull { i ->
            (content.getChildAt(i) as? LinkPreviewCard)?.takeIf { it.visibility == View.VISIBLE }
        }
        content.background = background
        if (text != null) {
            text.background = null
            text.setPadding(0, 0, 0, 0)
            // 正文的最小尺寸来自旧气泡。时间应跟随文字，预览仍由外层容器单独限宽。
            if (text.minimumWidth != 0) text.minimumWidth = 0
            if (text.minimumHeight != 0) text.minimumHeight = 0
        }
        // 预览只在正文下方展开。加载前后沿用同一边距、换行宽度和末行收窄规则。
        val side = dp(SIDE_DP)
        val widthLimit = minOf(originalMaxWidth.takeIf { it > 0 } ?: Int.MAX_VALUE, maxBubbleWidth())
        val limit = (widthLimit - 2 * side).coerceAtLeast(1)
        if (text is TextView && originalMaxWidth > 0 && text.maxWidth != limit) {
            text.maxWidth = limit
        }
        var right = side
        var bottom = dp(if (time.isEmpty()) 8 else 20)
        if (text != null && time.isNotEmpty()) {
            // 使用当前正文的真实字体和富文本排版，在父容器首次测量前确定宽度和时间位置。
            val end = measureTextEnd(text, limit)
            if (end != null && side + end + background.timeWidth <= widthLimit) {
                if (preview == null) right = maxOf(side, background.timeWidth - (text.measuredWidth - end))
                bottom = dp(8)
            }
        }
        // 时间从文字末尾移到卡片下方时，把新增的留白也放进展开范围。
        preview?.reserveTime(if (time.isEmpty()) 0 else dp(20) - bottom)
        // QQ 会将引用区拉伸到父容器右边缘。右侧留白统一放在各子项上，时间只影响正文。
        reply?.let {
            it.alignBody(content, text, right)
            right = 0
        }
        content.setPadding(side, dp(8), right, bottom)
        if (reply != null) preview?.sizeBubble(content, 0)
    }

    private fun measureTextEnd(text: View, limit: Int): Int? {
        // 个性字体的字符框在绘制后才生成。不可复用上一条消息的字符位置。
        if (text.javaClass.simpleName == "AIOMsgTextView" && AioMessageMethods.hasCustomFont(text)) return null
        val widthSpec = View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        text.measure(widthSpec, heightSpec)
        val layout = (if (text is TextView) text.layout else NtMsgAccess.invokeNoArg(text, "getLayout") as? Layout)
            ?: return null
        if (text is TextView && text.maxWidth == limit && text.measuredWidth == limit &&
            layout.lineCount > 1 && layout.alignment == Layout.Alignment.ALIGN_NORMAL
        ) {
            var longest = 0f
            for (i in 0 until layout.lineCount) {
                longest = maxOf(longest, layout.getLineRight(i))
                if (longest >= limit - dp(2)) break
            }
            val compact = ceil(longest).toInt() + dp(2)
            if (compact in dp(15) until limit) {
                text.maxWidth = compact
                // 收窄后换行点可能变化，以最终布局的末行决定时间是否能放下。
                text.measure(widthSpec, heightSpec)
            }
        }
        val finalLayout = if (text is TextView) text.layout ?: return null else layout
        if (finalLayout.lineCount == 0) return null
        return ceil(finalLayout.getLineRight(finalLayout.lineCount - 1)).toInt()
    }

    fun joined(previous: Boolean, following: Boolean) = background.joined(previous, following)

    fun restore() {
        restoreFollow?.invoke()
        restoreFollow = null
        restoreContent?.invoke()
        restoreContent = null
        reply = null
        plain?.let { text ->
            if (text.minimumWidth != originalMinWidth) text.minimumWidth = originalMinWidth
            if (text.minimumHeight != originalMinHeight) text.minimumHeight = originalMinHeight
            if (text is TextView && originalMaxWidth > 0 && text.maxWidth != originalMaxWidth) text.maxWidth = originalMaxWidth
        }
        body = null
        plain = null
        originals.forEach { (view, saved) -> saved.restore(view) }
        originals.clear()
    }

    private fun remember(view: View) {
        originals.getOrPut(view) { Original(view) }
    }

    private class Original(view: View) {
        private val background = view.background
        private val padding = Rect(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)

        fun restore(view: View) {
            if (view.background !== background) view.background = background
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
        }
    }

    private fun View.findContainer(): LinearLayout? {
        if (this is LinearLayout && javaClass.simpleName in containers) return this
        if (this !is ViewGroup || this is LinkPreviewCard) return null
        for (i in 0 until childCount) getChildAt(i).findContainer()?.let { return it }
        return null
    }

    private fun View.hasMessageText(): Boolean {
        if (this is LinkPreviewCard) return false
        if (this is TextView && javaClass.simpleName in textTypes) return true
        return this is ViewGroup && (0 until childCount).any { getChildAt(it).hasMessageText() }
    }

    private fun maxBubbleWidth() = (row.resources.displayMetrics.widthPixels * 0.69f).roundToInt() + dp(10)

    private fun dp(value: Int) = (value * density).roundToInt()

    companion object {
        const val SIDE_DP = 15

        // QQ 的 +1 是气泡旁独立的 FrameLayout，原本固定距气泡底部 16dp。
        // 只补齐纵向约束，保留收发方向、原生点击区和后续内容展开时的自动定位。
        fun centerFollowButton(bubble: View): (() -> Unit)? {
            val row = bubble.parent as? ViewGroup ?: return null
            if (bubble.id == View.NO_ID) return null
            for (index in row.indexOfChild(bubble) + 1 until row.childCount) {
                val slot = row.getChildAt(index) as? FrameLayout ?: continue
                val button = slot.getChildAt(0) as? ImageView ?: continue
                if (slot.childCount != 1 || button.contentDescription != "+1") continue
                val params = slot.layoutParams as? ViewGroup.MarginLayoutParams ?: continue
                // 宿主使用自己的 ConstraintLayout 类加载器，不能强转为模块里的 LayoutParams。
                val bottom = NtMsgAccess.findField(params.javaClass, "bottomToBottom") ?: continue
                if (bottom.getInt(params) != bubble.id) continue
                val top = NtMsgAccess.findField(params.javaClass, "topToTop") ?: continue
                val oldTop = top.getInt(params)
                val oldMargin = params.bottomMargin
                if (oldTop == bubble.id && oldMargin == 0) return null
                top.setInt(params, bubble.id)
                params.bottomMargin = 0
                slot.requestLayout()
                return {
                    if (slot.layoutParams === params) {
                        top.setInt(params, oldTop)
                        params.bottomMargin = oldMargin
                        slot.requestLayout()
                    }
                }
            }
            return null
        }

        private val containers = setOf("SelectableLinearLayout", "AIOReplyLinearLayout")
        private val textTypes = setOf("AIOMsgTextView", "SelectableFasterTextView", "SelectableTextView", "QUIBlendTextView")
        private val clock: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    }
}
