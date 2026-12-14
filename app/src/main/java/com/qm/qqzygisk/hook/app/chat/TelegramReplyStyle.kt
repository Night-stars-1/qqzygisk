package com.qm.qqzygisk.hook.app.chat

import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** 保留 QQ 的引用内容、缩略图和跳转控件，只更改当前这次绑定的排版和配色。 */
internal class TelegramReplyStyle(private val density: Float, colors: QQBubbleColors) {
    private val undo = mutableListOf<() -> Unit>()
    private val side = dp(TelegramMessageStyle.SIDE_DP)
    private val accent = when (colors) {
        QQBubbleColors.SENT -> Color.WHITE
        QQBubbleColors.RECEIVED -> 0xff0879bf.toInt()
        QQBubbleColors.NIGHT -> 0xff83caff.toInt()
    }
    private val tint = when (colors) {
        QQBubbleColors.SENT -> 0x20000000
        QQBubbleColors.RECEIVED -> 0x160099ff
        QQBubbleColors.NIGHT -> 0x2083caff
    }

    fun bind(quote: RelativeLayout) {
        val params = quote.layoutParams as? LinearLayout.LayoutParams ?: return
        quote.replaceParams(LinearLayout.LayoutParams(params).apply {
            setMargins(0, 0, side, dp(5))
        })
        val original = quote.background
        undo.add { quote.background = original }
        val fill = GradientDrawable().apply {
            cornerRadius = 6f * density
            setColor(tint)
        }
        val stripe = GradientDrawable().apply {
            cornerRadius = 1.5f * density
            setColor(accent)
        }
        quote.background = LayerDrawable(arrayOf(fill, stripe)).apply {
            setLayerWidth(1, dp(3))
            setLayerGravity(1, Gravity.LEFT or Gravity.FILL_VERTICAL)
        }
        val panel = quote.getChildAt(0) as? RelativeLayout ?: return
        val author = panel.getChildAt(0) as? TextView ?: return
        panel.pad(dp(10), dp(4), dp(7), dp(4))
        styleAuthor(author, quote.getChildAt(1) as? ImageView)
        for (i in 1 until panel.childCount) {
            val child = panel.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            val layout = child.layoutParams as? RelativeLayout.LayoutParams ?: continue
            if (child is TextView && author.id != View.NO_ID && layout.getRule(RelativeLayout.RIGHT_OF) == author.id) {
                // 原消息时间在作者右侧，回复自身的时间由气泡绘制。
                undo.add { child.visibility = View.VISIBLE }
                child.visibility = View.GONE
            } else {
                child.replaceParams(RelativeLayout.LayoutParams(layout).apply { topMargin = dp(1) })
                if (child is TextView && child.javaClass.simpleName == "AIOMsgTextView") styleSummary(child)
            }
        }
    }

    private fun styleAuthor(author: TextView, jump: ImageView?) {
        val oldColor = author.textColors
        val oldFont = author.typeface
        val oldPadding = author.includeFontPadding
        undo.add {
            author.setTextColor(oldColor)
            author.typeface = oldFont
            author.includeFontPadding = oldPadding
        }
        author.setTextColor(accent)
        author.typeface = Typeface.create(oldFont, 600, false)
        author.includeFontPadding = false
        if (jump != null) {
            // 缩小图标但保留原来的点击范围，给长昵称预留右上角的位置。
            val oldFilter = jump.colorFilter
            undo.add { jump.colorFilter = oldFilter }
            jump.setColorFilter(accent, PorterDuff.Mode.SRC_IN)
            val size = jump.layoutParams
            if (size.width >= dp(20) && size.height >= dp(19)) {
                jump.pad(size.width - dp(20), dp(6), dp(7), size.height - dp(19))
            }
            val nameParams = author.layoutParams as? RelativeLayout.LayoutParams
            if (nameParams != null) author.replaceParams(RelativeLayout.LayoutParams(nameParams).apply {
                rightMargin = dp(18)
            })
        }
    }

    private fun styleSummary(summary: TextView) {
        val lines = summary.maxLines
        val height = summary.maxHeight
        val ellipsize = summary.ellipsize
        val padding = summary.includeFontPadding
        undo.add {
            if (lines >= 0) summary.maxLines = lines else summary.maxHeight = height
            summary.ellipsize = ellipsize
            summary.includeFontPadding = padding
        }
        summary.maxLines = 1
        summary.ellipsize = TextUtils.TruncateAt.END
        summary.includeFontPadding = false
    }

    fun alignBody(content: LinearLayout, text: View?, right: Int) {
        for (i in 1 until content.childCount) {
            val child = content.getChildAt(i)
            val params = child.layoutParams as? LinearLayout.LayoutParams ?: continue
            val margin = if (child === text) right else side
            if (params.rightMargin != margin) child.replaceParams(LinearLayout.LayoutParams(params).apply {
                rightMargin = margin
            })
        }
    }

    private fun View.replaceParams(params: ViewGroup.LayoutParams) {
        val original = layoutParams
        undo.add { if (layoutParams === params) layoutParams = original }
        layoutParams = params
    }

    private fun View.pad(left: Int, top: Int, right: Int, bottom: Int) {
        val original = Rect(paddingLeft, paddingTop, paddingRight, paddingBottom)
        undo.add { setPadding(original.left, original.top, original.right, original.bottom) }
        setPadding(left, top, right, bottom)
    }

    fun restore() {
        for (i in undo.indices.reversed()) undo[i]()
        undo.clear()
    }

    private fun dp(value: Int) = (value * density).roundToInt()
}
