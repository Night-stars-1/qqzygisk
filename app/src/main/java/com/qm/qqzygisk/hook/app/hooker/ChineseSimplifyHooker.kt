package com.qm.qqzygisk.hook.app.hooker

import android.content.SharedPreferences
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import com.qm.qqzygisk.R
import com.qm.qqzygisk.hook.app.base.BaseHooker
import com.qm.qqzygisk.hook.app.chat.AioMessageMethods
import com.qm.qqzygisk.hook.app.chat.ChatTextSimplifier
import com.qm.qqzygisk.hook.app.chat.QQFontInfo
import com.qm.qqzygisk.hook.app.data.HostData.appClassLoader
import com.qm.qqzygisk.hook.app.data.HostData.toAppClass
import com.qm.qqzygisk.hook.utils.HookSettings
import com.qm.qqzygisk.hook.utils.HostTargetCache
import com.qm.qqzygisk.hook.utils.Log
import io.github.nightstars1.hookbridge.hook
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap

/** 只处理 QQ 的消息正文与引用摘要控件；不写入消息模型。 */
object ChineseSimplifyHooker : BaseHooker() {
    override val key = "simplify_chat_text"
    override val name = "聊天消息繁体转简体"
    override val description = "仅转换聊天正文和引用摘要的本机显示，不改原消息或发送内容；链接、@ 和表情保持原样。"
    override val defaultEnabled = false

    private class State {
        var original: CharSequence? = null
        var displayed: CharSequence? = null
        var actualText: CharSequence? = null
        var bufferType: TextView.BufferType? = null
        var originalDrawable: Any? = null
        var hasDrawable = false
        var drawableInput: CharSequence? = null
        var drawableDisplay: CharSequence? = null
    }
    private class FontSource(info: Any) {
        val info = WeakReference(info)
    }

    private val views = WeakHashMap<View, Unit>()
    private val fonts = WeakHashMap<Any, FontSource>()
    private val refreshing = ThreadLocal<Boolean>()
    private val handler = Handler(Looper.getMainLooper())
    private class Widget(val setText: Method, val setDrawable: Method?, val getText: Method)
    private lateinit var widgets: Map<Class<*>, Widget>
    private var fontInfo: QQFontInfo? = null
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, changedKey ->
        if (changedKey == key) handler.post { refreshViews() }
    }
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            view.post { refreshView(view) }
        }
        override fun onViewDetachedFromWindow(view: View) = Unit
    }

    override fun initOnce() {
        val normal = "com.tencent.qqnt.aio.widget.AIOMsgTextView".toAppClass()
        val faster = runCatching { "com.tencent.qqnt.aio.widget.AIOMsgFasterTextView".toAppClass() }.getOrNull()
        val content = "com.tencent.mobileqq.aio.msg.TextMsgContent".toAppClass()
        val bind = HostTargetCache.resolve("qq-text-content", appClassLoader) { targets ->
            targets.method("bind") {
                AioMessageMethods.textBind(content, "com.tencent.mobileqq.aio.msg.AIOMsgItem".toAppClass())
            }
        }
        val contentView = AioMessageMethods.viewGetter(content)
        // 个性字体协议变化时仍启用普通正文与引用的转换。
        fontInfo = runCatching {
            QQFontInfo.resolve("com.tencent.mobileqq.vas.font.impl.FontManagerImpl".toAppClass())
        }.onFailure { Log.warn("QQ 个性字体描述未适配", it) }.getOrNull()
        widgets = listOfNotNull(normal, faster).associateWith { type ->
            Widget(
                type.getDeclaredMethod("setText", CharSequence::class.java, TextView.BufferType::class.java),
                fontInfo?.let {
                    runCatching { AioMessageMethods.textDrawableSetter(type, withText = type === normal) }
                        .onFailure { Log.warn("QQ 字体控件未适配: ${type.name}", it) }.getOrNull()
                },
                type.getMethod("getText"),
            )
        }
        bind.hook {
            before {
                try {
                    val view = contentView.invoke(instance) as? View ?: return@before
                    if (view.javaClass === normal || view.javaClass === faster) stateFor(view)
                } catch (_: Throwable) {
                    Log.warn("聊天正文控件绑定失败")
                }
            }
        }
        fontInfo?.factory?.hook {
            after {
                val drawable = result
                val info = args.firstOrNull()
                if (drawable is Drawable && info != null) {
                    synchronized(fonts) { fonts[drawable] = FontSource(info) }
                }
            }
        }
        widgets.values.forEach { widget ->
            widget.setText.hook {
                before {
                    if (refreshing.get() == true) return@before
                    try {
                        val view = instance as? View ?: return@before
                        val state = view.getTag(R.id.chat_text_simplifier_state) as? State ?: return@before
                        val input = args[0] as? CharSequence
                        if (input == null) {
                            state.original = null
                            state.displayed = null
                            state.actualText = null
                            state.originalDrawable = null
                            state.hasDrawable = false
                            state.drawableInput = null
                            state.drawableDisplay = null
                        } else {
                            val original = when {
                                input === state.drawableDisplay && state.drawableInput != null -> state.drawableInput!!
                                (input === state.displayed || input === state.actualText) && state.original != null -> state.original!!
                                else -> input
                            }
                            state.original = original
                            state.displayed = input
                            state.actualText = null
                            state.bufferType = args[1] as? TextView.BufferType
                            val display = displayText(original)
                            state.displayed = display
                            args[0] = display
                        }
                    } catch (_: Throwable) {
                        Log.warn("聊天消息繁简转换失败，保留宿主文本")
                    }
                }
                after {
                    if (refreshing.get() != true) {
                        try {
                            val view = instance as? View ?: return@after
                            (view.getTag(R.id.chat_text_simplifier_state) as? State)?.actualText =
                                widget.getText.invoke(view) as? CharSequence
                        } catch (_: Throwable) {
                            Log.warn("聊天消息显示状态读取失败")
                        }
                    }
                }
            }
            widget.setDrawable?.hook {
                before {
                    if (refreshing.get() == true) return@before
                    try {
                        val view = instance as? View ?: return@before
                        val state = view.getTag(R.id.chat_text_simplifier_state) as? State ?: return@before
                        val originalDrawable = args[0]
                        state.originalDrawable = originalDrawable
                        state.hasDrawable = true
                        val input = if (args.size > 1) args[1] as? CharSequence else null
                        state.drawableInput = input
                        state.drawableDisplay = input
                        val replacement = displayDrawable(originalDrawable)
                        val display = input?.let(::displayText)
                        state.drawableDisplay = display
                        args[0] = replacement
                        if (args.size > 1) args[1] = display
                    } catch (_: Throwable) {
                        Log.warn("聊天字体转换失败，保留宿主字体")
                    }
                }
            }
        }
        runCatching { installReplyBody(normal, faster) }
            .onFailure { Log.warn("QQ 回复正文繁简转换 hook 安装失败", it) }
        runCatching { installReplyPreview(normal) }
            .onFailure { Log.warn("QQ 引用摘要繁简转换 hook 安装失败", it) }
        HookSettings.registerChangeListener(listener)
    }

    private fun installReplyBody(normal: Class<*>, faster: Class<*>?) {
        val component = "com.tencent.mobileqq.aio.msglist.holder.base.BaseMixContentComponent".toAppClass()
        val message = "com.tencent.mobileqq.aio.msg.AIOMsgItem".toAppClass()
        val layout = "com.tencent.qqnt.aio.widget.SelectableLinearLayout".toAppClass()
        val params = arrayOf(message, layout, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        val bind = component.declaredMethods.single {
            it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers) && it.parameterTypes.contentEquals(params)
        }
        val (slots, viewOf) = AioMessageMethods.mixedWidgets(component)
        // QQ writes the text before adding its widget to the bubble. Mark only that slot before binding.
        bind.hook {
            before {
                runCatching {
                    val slot = (slots.get(instance) as List<*>).getOrNull(args[2] as Int) ?: return@before
                    val view = viewOf.invoke(slot) as? View ?: return@before
                    if (view.javaClass === normal || view.javaClass === faster) stateFor(view)
                }.onFailure { Log.warn("QQ 混合消息正文控件绑定失败", it) }
            }
        }
        Log.info("QQ 混合消息正文繁简转换 hook 已安装")
    }

    private fun installReplyPreview(normal: Class<*>) {
        val component = "com.tencent.mobileqq.aio.msglist.holder.component.reply.AIOReplyComponent".toAppClass()
        val root = "com.tencent.mobileqq.aio.msglist.holder.component.reply.ReplyTextRelativeLayout".toAppClass()
        val viewBinding = "androidx.viewbinding.ViewBinding".toAppClass()
        val binding = component.declaredFields.asSequence().map { it.type }.distinct().single { type ->
            viewBinding.isAssignableFrom(type) && type.declaredConstructors.any {
                it.parameterTypes.firstOrNull() == root && it.parameterTypes.count { param -> param == normal } == 1
            }
        }
        val text = binding.declaredFields.single { it.type == normal && !Modifier.isStatic(it.modifiers) }
            .apply { isAccessible = true }
        val bind = binding.declaredMethods.single {
            Modifier.isStatic(it.modifiers) && it.returnType == binding &&
                it.parameterCount == 1 && it.parameterTypes[0] == View::class.java
        }
        // Only the quoted text is an AIOMsgTextView; nicknames, timestamps and labels stay untouched.
        bind.hook {
            after {
                val bound = result ?: return@after
                runCatching { stateFor(text.get(bound) as View) }
                    .onFailure { Log.warn("QQ 引用摘要控件绑定失败", it) }
            }
        }
        Log.info("QQ 引用摘要繁简转换 hook 已安装")
    }

    private fun enabled() = HookSettings.isEnabled(key, defaultEnabled)

    private fun displayText(text: CharSequence): CharSequence =
        if (enabled()) ChatTextSimplifier.convert(text) else text

    private fun stateFor(view: View): State {
        val existing = view.getTag(R.id.chat_text_simplifier_state) as? State
        if (existing != null) return existing
        return State().also {
            view.setTag(R.id.chat_text_simplifier_state, it)
            synchronized(views) { views[view] = Unit }
            view.addOnAttachStateChangeListener(attachListener)
        }
    }

    private fun displayDrawable(drawable: Any?): Any? {
        if (drawable == null || !enabled()) return drawable
        val descriptor = fontInfo ?: return drawable
        val info = synchronized(fonts) { fonts[drawable]?.info?.get() }
            ?: findFontInfo(drawable, descriptor.type) ?: error("font descriptor unavailable")
        val originalText = descriptor.text(info)
        val display = ChatTextSimplifier.convert(originalText)
        if (display === originalText) return drawable
        val copy = descriptor.copy(info, display)
        val constructor = drawable.javaClass.getDeclaredConstructor(descriptor.type).apply { isAccessible = true }
        return constructor.newInstance(copy)
    }

    private fun findFontInfo(drawable: Any, infoClass: Class<*>): Any? {
        fun direct(owner: Any): Any? {
            val field = owner.javaClass.declaredFields.singleOrNull { !Modifier.isStatic(it.modifiers) && it.type == infoClass } ?: return null
            field.isAccessible = true
            return field.get(owner)
        }
        direct(drawable)?.let { return it }
        // FontAnimDrawable retains the descriptor in its target-drawable builder.
        val builder = runCatching { drawable.javaClass.getMethod("getTargetDrawableBuild").invoke(drawable) }.getOrNull()
        return builder?.let(::direct)
    }

    private fun refreshViews() {
        val snapshot = synchronized(views) { views.keys.toList() }
        snapshot.forEach { if (it.isAttachedToWindow) refreshView(it) }
    }

    private fun refreshView(view: View) {
        if (!view.isAttachedToWindow) return
        val state = view.getTag(R.id.chat_text_simplifier_state) as? State ?: return
        val original = state.original ?: return
        try {
            val widget = widgets[view.javaClass] ?: return
            val setDrawable = widget.setDrawable
            val text = displayText(original)
            val drawable = if (state.hasDrawable) displayDrawable(state.originalDrawable) else null
            refreshing.set(true)
            try {
                widget.setText.invoke(view, text, state.bufferType)
                state.displayed = text
                state.actualText = widget.getText.invoke(view) as? CharSequence
                if (state.hasDrawable && setDrawable != null) {
                    if (setDrawable.parameterCount == 2) setDrawable.invoke(view, drawable, null)
                    else setDrawable.invoke(view, drawable)
                }
            } finally {
                refreshing.remove()
            }
        } catch (_: Throwable) {
            Log.warn("聊天消息显示刷新失败")
        }
    }
}
