package com.qm.qqzygisk.hook.app.chat

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** 使用宿主的字体大小和气泡文字颜色，所有尺寸以 dp 为单位。 */
internal open class PreviewLayout(context: Context, val outgoing: Boolean, val telegram: Boolean) : LinearLayout(context) {
    init {
        orientation = VERTICAL
    }

    protected val bubbleColors = if (telegram) QQBubbleColors.resolve(context, outgoing) else null
    protected val dark = bubbleColors?.let { it == QQBubbleColors.NIGHT }
        ?: (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES)
    private val blue = outgoing && bubbleColors != QQBubbleColors.NIGHT
    protected val ink = if (blue) Color.WHITE else color(0xff141920, 0xffeef0f4)
    protected val muted = if (blue) 0xd9ffffff.toInt() else color(0xff656e79, 0xffa8b2be)
    protected val secondary = if (blue) 0xf2ffffff.toInt() else color(0xff4a5562, 0xffc6cdd6)

    protected fun cover(bitmap: Bitmap, stats: View? = null, ratioWidth: Int = 16, ratioHeight: Int = 9): FrameLayout {
        val cover = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val height = MeasureSpec.getSize(widthMeasureSpec) * ratioHeight / ratioWidth
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            }
        }
        cover.addView(image(bitmap, 0))
        if (stats != null) cover.overlay(stats)
        return cover
    }

    protected fun FrameLayout.overlay(stats: View, portrait: Boolean = false) {
        stats.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, 0x8c000000.toInt()),
        )
        if (portrait) stats.setPadding(dp(6), dp(17), dp(6), dp(6))
        else stats.setPadding(dp(11), dp(21), dp(11), dp(9))
        addView(stats, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
    }

    protected fun TextView.icon(symbol: PreviewIcon, size: Int, tint: Int, gap: Int) {
        setCompoundDrawablesRelative(symbol.drawable(dp(size), tint), null, null, null)
        compoundDrawablePadding = dp(gap)
    }

    protected fun LinearLayout.line(value: String, top: Int, size: Float = 15f) {
        addView(label(value, size, ink, 2, bold = true).apply {
            breakStrategy = Layout.BREAK_STRATEGY_BALANCED
        }, below(top))
    }

    protected fun LinearLayout.summary(meta: LinkPreviewMetadata, top: Int, lines: Int = 2, tint: Int = muted) {
        if (meta.description.isBlank() || meta.description == meta.title) return
        addView(label(meta.description, 13f, tint, lines), below(top))
    }

    protected fun label(value: String, size: Float, tint: Int, lines: Int = 1, bold: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size
            setTextColor(tint)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            maxLines = lines
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }

    protected fun image(bitmap: Bitmap, radius: Int): ImageView = object : ImageView(context) {
        private val corners = if (radius > 0) PreviewCorners(this, dp(radius)) else null

        override fun draw(canvas: Canvas) {
            val clip = corners
            if (clip == null) super.draw(canvas) else clip.draw(canvas) { super.draw(canvas) }
        }
    }.apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setImageBitmap(bitmap)
    }

    protected fun roundedFrame(radius: Int): FrameLayout = object : FrameLayout(context) {
        private val corners = PreviewCorners(this, dp(radius))

        override fun dispatchDraw(canvas: Canvas) = corners.draw(canvas) { super.dispatchDraw(canvas) }
    }

    protected fun rounded(tint: Int, radius: Int) = GradientDrawable().apply {
        setColor(tint)
        cornerRadius = dp(radius).toFloat()
    }

    protected fun View.inset(x: Int, y: Int) = setPadding(dp(x), dp(y), dp(x), dp(y))
    protected fun column() = LinearLayout(context).apply { orientation = VERTICAL }
    protected fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    protected fun square(size: Int) = LayoutParams(dp(size), dp(size)).apply { marginStart = dp(10) }
    protected fun below(gap: Int) = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        .apply { topMargin = dp(gap) }
    protected fun flexible(start: Int = 0) = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        .apply { marginStart = dp(start) }
    protected fun color(light: Long, night: Long) = (if (dark) night else light).toInt()
    fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}

/** 硬件绘制由系统裁剪。软件 Canvas 不支持 clipToOutline，需将图片和蒙层一起裁掉。 */
internal class PreviewCorners(
    private val view: View,
    private val radius: Int,
    bottomOnly: Boolean = false,
) : ViewOutlineProvider() {
    // 把上边的两个圆角移到正文与预览的分界线之外。
    private val top = if (bottomOnly) -radius else 0
    private var mask: Path? = null
    private val cornerRadius get() = minOf(radius.toFloat(), view.width / 2f, view.height / 2f)

    init {
        view.outlineProvider = this
        view.clipToOutline = true
    }

    override fun getOutline(view: View, outline: Outline) {
        outline.setRoundRect(0, top, view.width, view.height, cornerRadius)
    }

    inline fun draw(canvas: Canvas, content: () -> Unit) {
        if (canvas.isHardwareAccelerated && view.isHardwareAccelerated) return content()
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        val layer = canvas.saveLayer(0f, 0f, w, h, null)
        try {
            content()
            val path = mask ?: Path().also { mask = it }
            path.rewind()
            path.fillType = Path.FillType.INVERSE_WINDING
            path.addRoundRect(0f, top.toFloat(), w, h, cornerRadius, cornerRadius, Path.Direction.CW)
            canvas.drawPath(path, erase)
        } finally {
            canvas.restoreToCount(layer)
        }
    }

    companion object {
        private val erase = Paint(Paint.ANTI_ALIAS_FLAG).apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
    }
}
