package com.qm.qqzygisk.hook.app.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintLayout.LayoutParams
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.qm.qqzygisk.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.FutureTask
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class TelegramFollowFlowTest {
    @Test
    fun followKeepsItsSideAndHitAreaThroughExpansionAndRowReuse() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val task = FutureTask {
            for (outgoing in listOf(false, true)) {
                val row = ConstraintLayout(context).apply { setBackgroundColor(0xffe9edf1.toInt()) }
                val bubble = TextView(context).apply {
                    id = View.generateViewId()
                    gravity = Gravity.CENTER
                    text = "Telegram"
                    setTextColor(if (outgoing) Color.WHITE else Color.BLACK)
                    background = TelegramBubbleDrawable(3f, outgoing,
                        if (outgoing) QQBubbleColors.SENT else QQBubbleColors.RECEIVED, "12:34", outgoing)
                }
                row.addView(bubble, LayoutParams(540, 108).apply {
                    topToTop = 0
                    topMargin = 54
                    if (outgoing) endToEnd = 0 else startToStart = 0
                })
                var hits = 0
                val button = ImageView(context).apply {
                    contentDescription = "+1"
                    setImageResource(R.drawable.ic_repeat_plus)
                    setColorFilter(0xff12b7f5.toInt())
                    setOnTouchListener { _, event ->
                        if (event.actionMasked == MotionEvent.ACTION_UP) hits++
                        true
                    }
                }
                val slot = FrameLayout(context).apply { addView(button, 75, 75) }
                row.addView(slot, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    bottomToBottom = bubble.id
                    bottomMargin = 48
                    if (outgoing) endToStart = bubble.id else startToEnd = bubble.id
                })
                fun layout() {
                    row.measure(View.MeasureSpec.makeMeasureSpec(810, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(440, View.MeasureSpec.EXACTLY))
                    row.layout(0, 0, row.measuredWidth, row.measuredHeight)
                }
                layout()
                val originalLeft = slot.left
                val restore = requireNotNull(TelegramMessageStyle.centerFollowButton(bubble))
                for (height in listOf(108, 330)) {
                    bubble.layoutParams = bubble.layoutParams.apply { this.height = height }
                    layout()
                    assertEquals(originalLeft, slot.left)
                    assertTrue(if (outgoing) slot.right <= bubble.left else slot.left >= bubble.right)
                    assertTrue(abs(slot.top + slot.bottom - bubble.top - bubble.bottom) <= 1)
                    val now = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val touch = MotionEvent.obtain(now, now, action, slot.x + slot.width / 2f,
                            bubble.y + bubble.height / 2f, 0)
                        try { assertTrue(row.dispatchTouchEvent(touch)) } finally { touch.recycle() }
                    }
                    if (InstrumentationRegistry.getArguments().getString("followProof") == "true") {
                        val image = Bitmap.createBitmap(row.width, height + 108, Bitmap.Config.ARGB_8888)
                        row.draw(Canvas(image))
                        File(context.cacheDir, "follow-$outgoing-$height.png").outputStream().use {
                            image.compress(Bitmap.CompressFormat.PNG, 100, it)
                        }
                        image.recycle()
                    }
                }
                assertEquals(2, hits)
                restore()
                layout()
                assertEquals(bubble.bottom - 48, slot.bottom)
                assertEquals(originalLeft, slot.left)
            }
        }
        instrumentation.runOnMainSync(task)
        task.get()
    }
}
