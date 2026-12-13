package com.qm.qqzygisk.hook.app.chat

import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.RelativeLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** 复用 QQ 的文件控件。文件名、缩略图、进度、状态和点击事件始终由宿主更新。 */
internal class TelegramFileStyle(
    private val density: Float,
    private val colors: QQBubbleColors,
    private val bubble: TelegramBubbleDrawable,
) {
    private val undo = mutableListOf<() -> Unit>()

    fun bind(host: View) {
        val card = host.findViewById<ViewGroup>(CARD) ?: return
        // QQ 复用同一套布局展示图片、视频文件，此时普通文件面板仍在树中但不可见。
        if (card.visibility != View.VISIBLE) return
        val icon = card.findViewById<ImageView>(ICON) ?: return
        val title = card.findViewById<TextView>(TITLE) ?: return
        val detail = card.findViewById<TextView>(DETAIL) ?: return
        val progress = card.findViewById<ProgressBar>(PROGRESS)
        val online = card.findViewById<TextView>(ONLINE)
        val parent = card.parent as? ViewGroup ?: return
        val regular = parent is RelativeLayout && parent.id == HOLDER && progress != null
        if (!regular && !(parent is FrameLayout && online != null)) return
        val outer = if (regular) parent.parent as? RelativeLayout ?: return else parent
        val widthLimit = (host.resources.displayMetrics.widthPixels * 0.69f).roundToInt() + dp(10)
        val width = minOf(card.layoutParams.width.takeIf { it > 0 } ?: dp(258), widthLimit)
        if (width < dp(190)) return

        outer.decorate(0, 0, 0, 0)
        card.replaceParams(if (regular) RelativeLayout.LayoutParams(width, WRAP_CONTENT)
            else FrameLayout.LayoutParams(width, WRAP_CONTENT))
        card.decorate(dp(15), dp(9), dp(15), dp(6), bubble)
        bubble.timeRow = detail

        icon.anchor(dp(42), dp(42), "startToStart" to 0, "topToTop" to 0)
        val disk = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(when (this@TelegramFileStyle.colors) {
                QQBubbleColors.RECEIVED -> 0xffe2f3ff.toInt()
                QQBubbleColors.SENT -> 0x42ffffff
                QQBubbleColors.NIGHT -> 0xff33475a.toInt()
            })
        }
        val inset = dp(7)
        icon.decorate(inset, inset, inset, inset, disk)
        title.anchor(0, WRAP_CONTENT, "startToEnd" to ICON, "endToEnd" to 0, "topToTop" to 0,
            start = dp(11), top = dp(1))
        title.styleText(16f, when (colors) {
            QQBubbleColors.SENT -> Color.WHITE
            QQBubbleColors.RECEIVED -> 0xff1a1c1e.toInt()
            QQBubbleColors.NIGHT -> 0xfff0f0f4.toInt()
        }, medium = true)

        val reserve = (bubble.timeWidth - card.paddingRight).coerceAtLeast(0)
        if (online != null) {
            online.anchor(WRAP_CONTENT, dp(18), "startToStart" to TITLE, "topToBottom" to TITLE, top = dp(4))
            online.styleText(11f, if (colors == QQBubbleColors.SENT) Color.WHITE else 0xff168ee3.toInt())
            detail.anchor(0, dp(18), "startToEnd" to ONLINE, "endToEnd" to 0, "topToTop" to ONLINE,
                start = dp(5), end = reserve)
        } else {
            detail.anchor(0, dp(18), "startToStart" to TITLE, "endToEnd" to 0, "topToBottom" to TITLE,
                top = dp(5), end = reserve)
        }
        detail.styleText(12f, if (colors == QQBubbleColors.SENT) 0xe6ffffff.toInt() else colors.secondary)
        progress?.anchor(0, dp(2), "startToStart" to TITLE, "endToEnd" to 0, "topToBottom" to BARRIER,
            top = dp(2), end = reserve)

        // 原生按钮在卡片的同级。作为图标右下角的状态标记，保留独立的下载、暂停等操作。
        parent.findViewById<Button>(ACTION)?.takeIf { it.parent === parent && regular }?.let { button ->
            button.replaceParams(RelativeLayout.LayoutParams(dp(21), dp(21)).apply {
                addRule(RelativeLayout.ALIGN_START, CARD)
                addRule(RelativeLayout.ALIGN_TOP, CARD)
                marginStart = dp(40)
                topMargin = dp(33)
            })
        }
    }

    fun restore() {
        bubble.timeRow = null
        for (i in undo.indices.reversed()) undo[i]()
        undo.clear()
    }

    // 宿主和模块的 ConstraintLayout 可能来自不同的类加载器。原参数完整保留给行复用。
    private fun View.anchor(
        width: Int, height: Int, vararg anchors: Pair<String, Int>,
        start: Int = 0, top: Int = 0, end: Int = 0,
    ) {
        val type = layoutParams.javaClass
        val params = type.getConstructor(Integer.TYPE, Integer.TYPE).newInstance(width, height) as ViewGroup.MarginLayoutParams
        for ((field, target) in anchors) type.getField(field).setInt(params, target)
        params.marginStart = start
        params.marginEnd = end
        params.topMargin = top
        replaceParams(params)
    }

    private fun View.replaceParams(params: ViewGroup.LayoutParams) {
        val original = layoutParams
        undo.add { if (layoutParams === params) layoutParams = original }
        layoutParams = params
    }

    private fun View.decorate(left: Int, top: Int, right: Int, bottom: Int, fill: Drawable? = background) {
        val old = background
        val insets = Rect(paddingLeft, paddingTop, paddingRight, paddingBottom)
        undo.add {
            if (background === fill) background = old
            setPadding(insets.left, insets.top, insets.right, insets.bottom)
        }
        if (background !== fill) background = fill
        setPadding(left, top, right, bottom)
    }

    private fun TextView.styleText(size: Float, tint: Int, medium: Boolean = false) {
        val originalColors = textColors
        val originalSize = textSize
        val originalTypeface = typeface
        val originalPadding = includeFontPadding
        val originalBreaks = breakStrategy
        undo.add {
            setTextColor(originalColors)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, originalSize)
            if (medium) {
                typeface = originalTypeface
                breakStrategy = originalBreaks
            }
            includeFontPadding = originalPadding
        }
        setTextColor(tint)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, size * density)
        if (medium) {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            breakStrategy = Layout.BREAK_STRATEGY_BALANCED
        }
        includeFontPadding = false
    }

    private fun dp(value: Int) = (density * value).roundToInt()

    private companion object {
        const val HOLDER = 0x7f0a4d6e
        const val CARD = 0x7f0a4d74
        const val ICON = 0x7f0a3ee6
        const val TITLE = 0x7f0a8dd7
        const val DETAIL = 0x7f0a8a6a
        const val PROGRESS = 0x7f0a545c
        const val BARRIER = 0x7f0a0a05
        const val ACTION = 0x7f0a120f
        const val ONLINE = 0x7f0a8c2d
    }
}
