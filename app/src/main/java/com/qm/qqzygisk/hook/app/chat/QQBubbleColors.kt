package com.qm.qqzygisk.hook.app.chat

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import com.qm.qqzygisk.hook.app.data.HostData.toAppClass

/** QQ 默认气泡的底色、辅助文字和内嵌内容底色。正文和链接由 QQ 自己着色。 */
internal enum class QQBubbleColors(val fill: Int, val secondary: Int, val inset: Int) {
    SENT(0xff0099ff.toInt(), 0xccffffff.toInt(), 0x0d000000),
    RECEIVED(Color.WHITE, 0xff909094.toInt(), 0x0811263a),
    NIGHT(0xff242628.toInt(), 0xff909094.toInt(), 0x11ffffff);

    companion object {
        // QQ 可以单独切换夜间模式。只缓存方法，每次重新绑定时读取当前主题。
        private val nightMode by lazy {
            runCatching { "com.tencent.mobileqq.utils.QQTheme".toAppClass().getMethod("isNowThemeIsNight") }.getOrNull()
        }

        fun resolve(context: Context, outgoing: Boolean): QQBubbleColors {
            val night = runCatching { nightMode?.invoke(null) as? Boolean }.getOrNull()
                ?: (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                    Configuration.UI_MODE_NIGHT_YES)
            return when {
                night -> NIGHT
                outgoing -> SENT
                else -> RECEIVED
            }
        }
    }
}
