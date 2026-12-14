package com.qm.qqzygisk.hook.app.chat

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import kotlin.math.roundToInt

/** 末行刚滑进聊天区时，只补绘被行顶裁掉的那部分头像，不修改整个列表的裁剪或触摸行为。 */
internal class TelegramAvatarOverflow(
    private val list: ViewGroup,
    private val row: View,
    private val avatar: View,
) : Drawable() {
    private var opacity = 255

    init {
        list.overlay.add(this)
    }

    fun update(clipBottom: Float) {
        val left = (row.x + avatar.x - list.scrollX).roundToInt()
        val top = (row.y + avatar.y - list.scrollY).roundToInt()
        val bottom = minOf(top + avatar.height, (clipBottom - list.scrollY).roundToInt())
        alpha = (row.alpha * avatar.alpha * 255).roundToInt().coerceIn(0, 255)
        if (bounds.left == left && bounds.top == top && bounds.bottom == bottom && bounds.width() == avatar.width) return
        setBounds(left, top, left + avatar.width, bottom)
        invalidateSelf()
    }

    fun remove() = list.overlay.remove(this)

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty || opacity == 0 || !avatar.isShown || row.parent !== list) return
        val checkpoint = canvas.save()
        try {
            canvas.clipRect(bounds)
            canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
            if (opacity < 255) canvas.saveLayerAlpha(0f, 0f, bounds.width().toFloat(), bounds.height().toFloat(), opacity)
            avatar.draw(canvas)
        } finally {
            canvas.restoreToCount(checkpoint)
        }
    }

    override fun setAlpha(alpha: Int) {
        if (opacity == alpha) return
        opacity = alpha
        invalidateSelf()
    }

    override fun getAlpha() = opacity
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit

    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
