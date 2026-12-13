package com.qm.qqzygisk.hook.app.chat

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

/** 使用宿主的字体大小和气泡文字颜色，所有尺寸以 dp 为单位。 */
internal open class PreviewLayout(context: Context, val outgoing: Boolean) : LinearLayout(context) {
    init {
        orientation = VERTICAL
    }

    protected val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    protected val ink = if (outgoing) Color.WHITE else color(0xff192335, 0xfff2f4f7)
    protected val muted = if (outgoing) 0xd9ffffff.toInt() else color(0xff566276, 0xffb8c0cd)

    protected fun cover(bitmap: Bitmap, stats: View? = null, ratioWidth: Int = 16, ratioHeight: Int = 9): FrameLayout {
        val cover = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val height = MeasureSpec.getSize(widthMeasureSpec) * ratioHeight / ratioWidth
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            }
        }
        cover.addView(image(bitmap, 0))
        if (stats == null) return cover
        stats.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, 0xb3000000.toInt()),
        )
        stats.setPadding(dp(10), dp(19), dp(10), dp(7))
        cover.addView(stats, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        return cover
    }

    protected fun TextView.icon(symbol: PreviewIcon, size: Int, tint: Int, gap: Int) {
        setCompoundDrawablesRelative(symbol.drawable(dp(size), tint), null, null, null)
        compoundDrawablePadding = dp(gap)
    }

    protected fun LinearLayout.line(value: String, top: Int, size: Float = 15f) {
        addView(label(value, size, ink, 2, bold = true), below(top))
    }

    protected fun LinearLayout.summary(meta: LinkPreviewMetadata, top: Int, lines: Int = 2) {
        if (meta.description.isBlank() || meta.description == meta.title) return
        addView(label(meta.description, 13f, muted, lines), below(top))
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

    protected fun image(bitmap: Bitmap, radius: Int) = ImageView(context).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        setImageBitmap(bitmap)
        if (radius > 0) {
            background = rounded(Color.WHITE, radius)
            clipToOutline = true
        }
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
