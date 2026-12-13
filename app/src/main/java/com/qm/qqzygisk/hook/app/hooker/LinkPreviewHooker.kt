package com.qm.qqzygisk.hook.app.hooker

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.RelativeLayout
import android.widget.TextView
import com.qm.qqzygisk.R
import com.qm.qqzygisk.hook.app.base.BaseHooker
import com.qm.qqzygisk.hook.app.chat.LinkPreviewCard
import com.qm.qqzygisk.hook.app.chat.MessageLink
import com.qm.qqzygisk.hook.app.chat.NtMsgAccess
import com.qm.qqzygisk.hook.app.data.HostData.toAppClass
import com.qm.qqzygisk.hook.utils.HookSettings
import com.qm.qqzygisk.hook.utils.Log
import io.github.nightstars1.hookbridge.hook
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

internal object LinkPreviewHooker : BaseHooker() {
    override val key = "link_preview"
    override val name = "自定义链接预览"
    override val description = "预览收发消息正文中的第一个网页链接。设备会直接访问网页和缩略图地址，相关网站可看到你的 IP。"

    private const val COMPONENT = "com.tencent.mobileqq.aio.msglist.holder.component."
    private val active = WeakHashMap<LinearLayout, Unit>()
    private var warned = false
    private val settingListener = SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
        if (changed == key) {
            Handler(Looper.getMainLooper()).post {
                if (!enabled()) active.keys.toList().forEach { clear(it, restore = true) }
            }
        }
    }

    override fun initOnce() {
        val layout = "com.tencent.qqnt.aio.widget.SelectableLinearLayout".toAppClass()
        HookSettings.registerChangeListener(settingListener)
        runCatching { installText() }
            .onFailure { Log.warn("链接预览未适配普通文本", it) }
        // 混排和回复将正文放到各自的纵向布局，绑定时会重建子视图。
        for (component in listOf("mix.AIOMixContentComponent", "reply.AIOReplyComponent")) {
            runCatching { installMixed(COMPONENT + component, layout) }
                .onFailure { Log.warn("链接预览未适配 $component", it) }
        }
    }

    private fun installText() {
        val item = "com.tencent.mobileqq.aio.msg.AIOMsgItem".toAppClass()
        val content = "com.tencent.mobileqq.aio.msg.TextMsgContent".toAppClass()
        // QQ 9.3.75 的 TextExtLinearLayout 与正文共用气泡，外层 SelectableLinearLayout 只负责选取。
        val container = content.declaredFields.single {
            !Modifier.isStatic(it.modifiers) && it.type == LinearLayout::class.java
        }.apply { isAccessible = true }
        val original = content.declaredFields.single {
            !Modifier.isStatic(it.modifiers) && it.type == RelativeLayout::class.java
        }.apply { isAccessible = true }
        // 初次绑定和异步更新都走此入口。只从消息正文取链接，接管成功后跳过 QQ 的卡片加载。
        val update = content.declaredMethods.single {
            !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE && it.parameterCount == 2 &&
                item.isAssignableFrom(it.parameterTypes[0]) &&
                it.parameterTypes[1].name == "com.tencent.qqnt.kernel.nativeinterface.LinkInfo"
        }
        val message = update.parameterTypes[0]
        fun extensionMethod(vararg params: Class<*>) = content.declaredMethods.single {
            !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE && it.parameterTypes.contentEquals(params)
        }.apply { isAccessible = true }
        val attach = extensionMethod(View::class.java, message, Integer.TYPE)
        val detach = extensionMethod(View::class.java, message)
        update.hook {
            before {
                if (enabled()) {
                    runCatching {
                        val host = instance ?: return@runCatching
                        val current = args[0] ?: return@runCatching
                        val bubble = container.get(host) as? LinearLayout ?: return@runCatching
                        if (bind(bubble, current, TextBubble(host, current, attach, detach))) {
                            // 复用的行可能还保留着上一条消息的 QQ 卡片。
                            (original.get(host) as? View)?.visibility = View.GONE
                            result = null
                        }
                    }.onFailure(::reportFailure)
                }
            }
        }
    }

    private fun installMixed(name: String, layout: Class<*>) {
        val type = name.toAppClass()
        val container = type.declaredMethods.single {
            !Modifier.isStatic(it.modifiers) && it.parameterCount == 0 && it.returnType == layout
        }.apply { isAccessible = true }
        val bindMethod = type.declaredMethods.single {
            !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE && it.parameterCount == 3 &&
                it.parameterTypes[0] == Integer.TYPE && it.parameterTypes[1].name == "com.tencent.aio.data.msglist.a" &&
                it.parameterTypes[2] == List::class.java
        }
        bindMethod.hook {
            after {
                if (enabled()) {
                    runCatching { bind(container.invoke(instance) as LinearLayout, args[1]) }
                        .onFailure(::reportFailure)
                }
            }
        }
    }

    private fun enabled() = HookSettings.isEnabled(key, defaultEnabled)

    private class TextBubble(val host: Any, val item: Any, val attach: Method, val detach: Method) {
        fun mount(layout: LinearLayout, card: LinkPreviewCard): Int {
            // 使用 QQ 的扩展内容挂载入口，把当前皮肤背景从文字移到共同父容器。
            // 同一消息的皮肤刷新也会重置背景和内边距，已有卡片也要重新应用。
            attach.invoke(host, card, item, 0)
            val text = layout.getChildAt(0)
            val maxText = (text as? TextView)?.maxWidth?.takeIf { it > 0 } ?: card.preferredWidth
            if (card.telegram) {
                layout.setPadding(card.dp(9), layout.paddingTop, card.dp(9), card.dp(10))
                text.setPadding(0, 0, 0, 0)
            } else {
                val left = card.dp(if (card.outgoing) 10 else 8)
                val right = card.dp(if (card.outgoing) 8 else 10)
                layout.setPadding(left, layout.paddingTop, right, card.dp(10))
                text.setPadding(card.dp(12), 0, card.dp(12), 0)
            }
            return minOf(card.preferredWidth, maxText)
        }
    }

    private class Bound(val card: LinkPreviewCard, var bubble: TextBubble?) {
        private var originalWidth = 0
        private var appliedWidth = -1

        fun mount(layout: LinearLayout) {
            val textWidth = bubble?.mount(layout, card) ?: 0
            // MATCH_PARENT 子视图不会撑开按正文包裹的父布局，混排和回复也要给气泡留出空间。
            if (layout.minimumWidth != appliedWidth) originalWidth = layout.minimumWidth
            val width = maxOf(card.minimumWidth, textWidth) + layout.paddingLeft + layout.paddingRight
            appliedWidth = maxOf(originalWidth, width)
            if (layout.minimumWidth != appliedWidth) layout.minimumWidth = appliedWidth
            // QQ 的异步扩展挂载会重设背景，还需要按新高度给气泡内时间留位。
            if (card.telegram) TelegramChatHooker.refresh(layout)
        }

        fun restoreWidth(layout: LinearLayout) {
            // 宿主可能已经为下一条消息设置了新宽度。
            if (layout.minimumWidth == appliedWidth) layout.minimumWidth = originalWidth
            appliedWidth = -1
        }
    }

    private fun bind(layout: LinearLayout, item: Any?, bubble: TextBubble? = null): Boolean {
        if (Looper.myLooper() !== Looper.getMainLooper()) return false
        val old = layout.getTag(R.id.qqz_link_preview) as? Bound
        val url = runCatching { MessageLink.fromItem(item) }.onFailure(::reportFailure).getOrNull()
        val outgoing = url != null && item != null && NtMsgAccess.invokeNoArg(item, "isSelf") == true
        val telegram = url != null && TelegramChatHooker.enabled()
        val reusable = old?.takeIf {
            it.card.url == url && it.card.outgoing == outgoing && it.card.telegram == telegram && it.card.parent === layout
        }
        if (old != null && reusable == null) clear(layout)
        if (url == null) return false
        val bound = reusable?.also { it.bubble = bubble }
            ?: Bound(LinkPreviewCard(layout.context, url, outgoing, bubble != null, telegram, ::syncBubble), bubble)
        // addView 可能同步命中缓存。先记录当前消息，隐藏状态下不改动 QQ 的原始气泡。
        layout.setTag(R.id.qqz_link_preview, bound)
        active[layout] = Unit
        if (reusable == null) layout.addView(bound.card)
        else if (bound.card.visibility == View.VISIBLE) bound.mount(layout)
        return true
    }

    private fun syncBubble(card: LinkPreviewCard) {
        val layout = card.parent as? LinearLayout ?: return
        val bound = layout.getTag(R.id.qqz_link_preview) as? Bound ?: return
        if (bound.card !== card) return
        if (card.visibility == View.VISIBLE) {
            runCatching { bound.mount(layout) }.onFailure(::reportFailure)
        } else {
            bound.restoreWidth(layout)
            if (bound.bubble == null) {
                if (card.telegram) TelegramChatHooker.refresh(layout)
                return
            }
            // 旧卡片缓存过期后，页面可能改为要求验证。等 attach 完成后再让 QQ 还原宽度。
            layout.post {
                val current = layout.getTag(R.id.qqz_link_preview) as? Bound
                if (current?.card === card && card.visibility == View.GONE) clear(layout, restore = true)
            }
        }
    }

    private fun clear(layout: LinearLayout, restore: Boolean = false) {
        val bound = layout.getTag(R.id.qqz_link_preview) as? Bound ?: return
        active.remove(layout)
        layout.setTag(R.id.qqz_link_preview, null)
        bound.restoreWidth(layout)
        // 切换开关时由宿主还原默认气泡。回收重绑时不能用上一条消息刷新当前皮肤。
        if (restore && bound.card.parent === layout) bound.bubble?.let {
            runCatching { it.detach.invoke(it.host, bound.card, it.item) }.onFailure(::reportFailure)
        }
        if (bound.card.parent === layout) layout.removeView(bound.card)
        if (restore && bound.card.telegram) TelegramChatHooker.refresh(layout)
    }

    private fun reportFailure(error: Throwable) {
        if (warned) return
        warned = true
        Log.warn("链接预览绑定失败，${error.javaClass.simpleName}")
    }
}
