package com.qm.qqzygisk.hook.app.hooker

import com.qm.qqzygisk.hook.app.QQMethodCode
import com.qm.qqzygisk.hook.app.base.BaseHooker
import com.qm.qqzygisk.hook.app.data.HostData.appClassLoader
import com.qm.qqzygisk.hook.app.data.HostData.toAppClass
import com.qm.qqzygisk.hook.utils.HookSettings
import com.qm.qqzygisk.hook.utils.HostTargetCache
import com.qm.qqzygisk.hook.utils.Log
import com.v7878.dex.immutable.MethodId
import io.github.nightstars1.hookbridge.intercept
import java.lang.reflect.Modifier

/** 让 QQ 在消息头像里加载普通头像，保留原有头像容器及其点击和长按操作。 */
internal object QQShowAvatarHooker : BaseHooker() {
    override val key = "hide_qq_show_avatar"
    override val name = "隐藏 QQ 秀头像"
    override val description = "聊天消息只显示普通头像。两种消息风格分别保存，重新进入聊天生效。"
    override val isShow = false // 设置页在 Telegram 风格开关下方显示当前风格的选项。

    private val normal = toSettingData()
    private val telegram = normal.copy(key = "telegram_hide_qq_show_avatar", defaultEnabled = true)

    fun setting(telegramEnabled: Boolean) = if (telegramEnabled) telegram else normal

    private fun enabled(): Boolean {
        val option = setting(TelegramChatHooker.enabled())
        return HookSettings.isEnabled(option.key, option.defaultEnabled)
    }

    override fun initOnce() {
        val impl = "com.tencent.mobileqq.ai.avatar.api.impl.AIAvatarSwitchApiImpl".toAppClass()
        val chat = impl.getDeclaredMethod(
            "isQQShowEnableForAIO", java.lang.Long.TYPE, Integer.TYPE, java.lang.Long.TYPE,
        )
        check(chat.returnType == java.lang.Boolean.TYPE)
        // QQProAvatarView 也用于普通头像。只让其消息场景跳过 QQ 秀图层。
        chat.intercept { chain -> if (enabled()) false else chain.proceed() }

        // 缺少会话信息时，头像加载器改用场景名查询。其它场景（如资料卡）原样放行。
        runCatching {
            val scene = impl.getDeclaredMethod("isQQShowEnable", java.lang.Long.TYPE, String::class.java)
            check(scene.returnType == java.lang.Boolean.TYPE)
            scene.intercept { chain ->
                if (chain.arg(1) == "aio" && enabled()) false else chain.proceed()
            }
        }.onFailure { Log.warn("QQ 秀头像场景判断未适配", it) }

        // 头像占位还会走独立的场景判断。按接口调用定位消息组件的判断，避免改动全局开关。
        runCatching {
            HostTargetCache.resolve("qq-show-avatar", appClassLoader) { targets ->
                targets.method("display") {
                    val component = "com.tencent.mobileqq.aio.msglist.holder.component.avatar.AIOAvatarContentComponent".toAppClass()
                    val api = "com.tencent.mobileqq.ai.avatar.api.IAIAvatarSwitchApi".toAppClass()
                    val query = MethodId.of(api.getDeclaredMethod(chat.name, *chat.parameterTypes))
                    val code = QQMethodCode(component)
                    component.declaredMethods.single {
                        !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 &&
                            it.returnType == java.lang.Boolean.TYPE && query in code.references(it)
                    }
                }
            }.intercept { chain -> if (enabled()) false else chain.proceed() }
        }.onFailure { Log.warn("QQ 秀头像占位判断未适配", it) }
    }
}
