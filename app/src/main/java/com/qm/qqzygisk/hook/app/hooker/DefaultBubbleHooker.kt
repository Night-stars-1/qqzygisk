package com.qm.qqzygisk.hook.app.hooker

import com.qm.qqzygisk.hook.app.base.BaseHooker
import com.qm.qqzygisk.hook.app.data.HostData.toAppClass
import io.github.nightstars1.hookbridge.hook
import com.qm.qqzygisk.hook.utils.HookSettings
import java.lang.reflect.Modifier

object DefaultBubbleHooker : BaseHooker() {
    override val key = "default_bubble"
    override val name = "强制使用默认气泡"
    override val description = "将 QQ 聊天中的个性气泡显示为默认样式。切换后重启 QQ 可刷新已加载的消息。"

    override fun initOnce() {
        val msgItem = "com.tencent.mobileqq.aio.msg.AIOMsgItem".toAppClass()
        val bubbleUtils = "com.tencent.mobileqq.aio.utils.p".toAppClass()
        // QQ 9.3.75 在聊天界面解析气泡样式时，用空字符串表示默认气泡，"0" 表示没有气泡挂件文字。
        val lookups = mapOf("b" to "", "a" to "0").map { (name, defaultId) ->
            val method = bubbleUtils.getDeclaredMethod(name, msgItem)
            require(method.returnType == String::class.java && !Modifier.isStatic(method.modifiers))
            method to defaultId
        }
        lookups.forEach { (method, defaultId) ->
            method.hook {
                before {
                    if (HookSettings.isEnabled(key, defaultEnabled)) result = defaultId
                }
            }
        }
    }
}
