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
import androidx.core.view.isVisible
import kotlin.math.roundToInt

/** 复用 QQ 的文件控件。文件名、缩略图、进度、状态和点击事件始终由宿主更新。 */
internal class TelegramFileStyle(
    private val density: Float,
    private val colors: QQBubbleColors,
    private val bubble: TelegramBubbleDrawable,
) {
    private val undo = mutableListOf<() -> Unit>()

    fun bind(host: View) {
        hideGroupFileBadge(host)
        // QQ 9.3.95 更换了资源 ID。两种卡片的第二项分别为进度条和在线状态。
        val card = (host as? ViewGroup)?.findCard() ?: return
        val icon = card.getChildAt(0) as? ImageView ?: return
        val progress = card.getChildAt(1) as? ProgressBar
        val online = card.getChildAt(1) as? TextView
        val title = card.getChildAt(2) as? TextView ?: return
        val detail = card.getChildAt(3) as? TextView ?: return
        val parent = card.parent as? ViewGroup ?: return
        val regular = parent is RelativeLayout && progress != null
        if (!regular && !(parent is FrameLayout && online != null)) return
        val barrier = card.getChildAt(4)?.takeIf { it.javaClass.simpleName == "Barrier" }
        if (regular && (barrier == null || barrier.id == View.NO_ID)) return
        if (card.id == View.NO_ID || icon.id == View.NO_ID || title.id == View.NO_ID || online?.id == View.NO_ID) return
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
        title.anchor(0, WRAP_CONTENT, "startToEnd" to icon.id, "endToEnd" to 0, "topToTop" to 0,
            start = dp(11), top = dp(1))
        title.styleText(16f, when (colors) {
            QQBubbleColors.SENT -> Color.WHITE
            QQBubbleColors.RECEIVED -> 0xff1a1c1e.toInt()
            QQBubbleColors.NIGHT -> 0xfff0f0f4.toInt()
        }, medium = true)

        val reserve = (bubble.timeWidth - card.paddingRight).coerceAtLeast(0)
        if (online != null) {
            online.anchor(WRAP_CONTENT, dp(18), "startToStart" to title.id, "topToBottom" to title.id, top = dp(4))
            online.styleText(11f, if (colors == QQBubbleColors.SENT) Color.WHITE else 0xff168ee3.toInt())
            detail.anchor(0, dp(18), "startToEnd" to online.id, "endToEnd" to 0, "topToTop" to online.id,
                start = dp(5), end = reserve)
        } else {
            detail.anchor(0, dp(18), "startToStart" to title.id, "endToEnd" to 0, "topToBottom" to title.id,
                top = dp(5), end = reserve)
        }
        detail.styleText(12f, if (colors == QQBubbleColors.SENT) 0xe6ffffff.toInt() else colors.secondary)
        if (progress != null && barrier != null) {
            progress.anchor(0, dp(2), "startToStart" to title.id, "endToEnd" to 0, "topToBottom" to barrier.id,
                top = dp(2), end = reserve)
        }

        // 原生按钮在卡片的同级。作为图标右下角的状态标记，保留独立的下载、暂停等操作。
        if (!regular) return
        val button = (0 until parent.childCount).firstNotNullOfOrNull { parent.getChildAt(it) as? Button } ?: return
        button.replaceParams(RelativeLayout.LayoutParams(dp(21), dp(21)).apply {
            addRule(RelativeLayout.ALIGN_START, card.id)
            addRule(RelativeLayout.ALIGN_TOP, card.id)
            marginStart = dp(40)
            topMargin = dp(33)
        })
    }

    private fun ViewGroup.findCard(): ViewGroup? {
        if (javaClass.simpleName == "ConstraintLayout" && getChildAt(0) is ImageView &&
            getChildAt(2) is TextView && getChildAt(3) is TextView
        ) return this
        for (i in 0 until childCount) {
            val child = getChildAt(i) as? ViewGroup ?: continue
            // 图片、视频文件也包含一个隐藏的普通文件面板。
            if (child.isVisible) child.findCard()?.let { return it }
        }
        return null
    }

    private fun hideGroupFileBadge(host: View) {
        val row = host.parent as? ViewGroup ?: return
        val index = row.indexOfChild(host)
        if (index < 0) return
        var hidden: View? = null
        fun update() {
            if (hidden != null) return
            // 只检查气泡后的操作区，文件名本身也可能是“群文件”。
            for (i in index + 1 until row.childCount) {
                val slot = row.getChildAt(i) as? FrameLayout ?: continue
                val badge = slot.groupFileBadge() ?: continue
                badge.isVisible = false
                hidden = badge
                return
            }
        }

        update()
        // 首次绑定时底部列表可能还没有创建子项。
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> update() }
        if (hidden == null) row.addOnLayoutChangeListener(listener)
        undo.add {
            row.removeOnLayoutChangeListener(listener)
            hidden?.isVisible = true
        }
    }

    private fun View.groupFileBadge(): View? {
        if (!isVisible) return null
        if (this is TextView && parent?.parent?.javaClass?.simpleName == "MaxWidthRecyclerView" &&
            text.contentEquals("群文件")
        ) return this
        if (this !is ViewGroup) return null
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val badge = child.groupFileBadge() ?: continue
            // 发送侧比接收侧多一层容器。仅收起独占的父容器，保留并列的其他操作。
            return if (childCount == 1 && badge === child) this else badge
        }
        return null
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
}
