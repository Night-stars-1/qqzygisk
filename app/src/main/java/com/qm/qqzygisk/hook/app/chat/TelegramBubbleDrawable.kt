package com.qm.qqzygisk.hook.app.chat

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.widget.TextView
import kotlin.math.ceil

/** 在原生背景范围内绘制气泡和时间，不往可选中文本中插入字符或可点击子控件。 */
internal class TelegramBubbleDrawable(
    private val density: Float,
    private val outgoing: Boolean,
    colors: QQBubbleColors,
    private val time: String,
    private val sent: Boolean,
) : Drawable() {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = colors.fill
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        textAlign = Paint.Align.RIGHT
        color = colors.secondary
    }
    private val stroke = Paint(label).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val shape = Path()
    // 只为需要描边的消息合并气泡和尾巴，避免沿两个填充区域的重叠处画出内缝。
    private var perimeter: Path? = null
    val borderPath: Path
        get() = perimeter ?: Path().also {
            if (after || !it.op(shape, Path.Op.UNION)) it.set(shape)
            perimeter = it
        }
    private val tick = Path()
    private val face = RectF()
    private var before = false
    private var after = false
    val verticalInset = 1.5f * density
    private val timeInset = density * if (sent) 21 else 9
    // 文件大小和传输状态共用一行，进度条位于它们下方。
    var timeRow: TextView? = null
    // 从末字到背景右边界，含文字间隔 6dp、时间、勾和气泡外侧的 5dp。
    val timeWidth = if (time.isEmpty()) 0 else ceil(label.measureText(time) + timeInset + 11 * density).toInt()

    fun joined(previous: Boolean, following: Boolean) {
        if (before == previous && after == following) return
        before = previous
        after = following
        onBoundsChange(bounds)
        invalidateSelf()
    }

    override fun onBoundsChange(bounds: Rect) {
        perimeter = null
        shape.rewind()
        tick.rewind()
        face.set(bounds)
        if (bounds.isEmpty) return
        face.inset(5f * density, verticalInset)
        val r = 15f * density
        val small = 5f * density
        val tl = if (before && !outgoing) small else r
        val tr = if (before && outgoing) small else r
        val bl = if (outgoing) r else small
        val br = if (outgoing) small else r
        shape.addRoundRect(face, floatArrayOf(tl, tl, tr, tr, br, br, bl, bl),
            if (outgoing) Path.Direction.CCW else Path.Direction.CW)
        if (!after) {
            val x = if (outgoing) face.right else face.left
            val y = face.bottom
            val d = if (outgoing) density else -density
            shape.moveTo(x - 7 * d, y)
            shape.quadTo(x, y, x + 5 * d, y - density)
            shape.quadTo(x, y - 4 * density, x, y - 11 * density)
            shape.lineTo(x - 7 * d, y - 11 * density)
            shape.close()
        }
        if (sent) {
            val x = face.right - 8 * density
            val y = face.bottom - 7 * density
            tick.moveTo(x - 10 * density, y - 3 * density)
            tick.rLineTo(3 * density, 3 * density)
            tick.rLineTo(7 * density, -7 * density)
        }
    }

    override fun draw(canvas: Canvas) {
        canvas.drawPath(shape, fill)
        if (time.isEmpty()) return
        val baseline = face.bottom - 5.5f * density
        val row = timeRow
        if (row != null) {
            canvas.save()
            if (row.baseline >= 0 && row.height > 0) {
                canvas.translate(0f, (row.y + row.baseline + 2 * density - baseline).coerceAtMost(0f))
            }
        }
        canvas.drawText(time, face.right - timeInset, baseline, label)
        if (sent) canvas.drawPath(tick, stroke)
        if (row != null) canvas.restore()
    }

    override fun getOutline(outline: Outline) {
        if (face.isEmpty) {
            outline.setEmpty()
            return
        }
        outline.setRoundRect(face.left.toInt(), face.top.toInt(), face.right.toInt(), face.bottom.toInt(), 13 * density)
        outline.alpha = fill.alpha / 255f
    }

    override fun setAlpha(alpha: Int) {
        fill.alpha = alpha
        label.alpha = alpha
        stroke.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(filter: ColorFilter?) {
        fill.colorFilter = filter
        label.colorFilter = filter
        stroke.colorFilter = filter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Android")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
