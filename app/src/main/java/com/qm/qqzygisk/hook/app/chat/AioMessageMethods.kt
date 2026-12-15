package com.qm.qqzygisk.hook.app.chat

import android.view.View
import android.widget.TextView
import com.qm.qqzygisk.hook.app.QQMethodCode
import com.qm.qqzygisk.hook.utils.Log
import com.v7878.dex.Opcode
import com.v7878.dex.immutable.TypeId
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.util.concurrent.ConcurrentHashMap

/** QQ 消息组件和字体控件共用的类型关系。 */
internal object AioMessageMethods {
    fun listBind(component: Class<*>, message: Class<*>): Method =
        component.declaredMethods.single {
            val p = it.parameterTypes
            !Modifier.isStatic(it.modifiers) && !it.isBridge && it.returnType == Void.TYPE &&
                p.size == 3 && p[0] == Integer.TYPE && p[2] == List::class.java &&
                p[1] != Any::class.java && p[1].isAssignableFrom(message)
        }.apply { isAccessible = true }

    /** 正文绑定、更新行距和更新气泡签名相同，只有绑定会将本条消息写入内容对象。 */
    fun textBind(content: Class<*>, message: Class<*>): Method {
        val code = QQMethodCode(content)
        val owner = TypeId.of(content)
        return content.declaredMethods.single { method ->
            val item = method.parameterTypes.singleOrNull() ?: return@single false
            if (Modifier.isStatic(method.modifiers) || method.isBridge || method.returnType != Void.TYPE ||
                item == message || !message.isAssignableFrom(item)
            ) return@single false
            val type = TypeId.of(item)
            code.instanceFields(method, Opcode.IPUT_OBJECT).any { it.declaringClass == owner && it.type == type }
        }
    }

    fun viewGetter(type: Class<*>): Method = type.declaredMethods.single {
        !Modifier.isStatic(it.modifiers) && !it.isBridge && it.parameterCount == 0 && it.returnType == View::class.java
    }.apply { isAccessible = true }

    /** 混排组件同时缓存文本包装器和两种图片控件，按 List 元素的文本写入和取 View 能力区分。 */
    fun mixedWidgets(component: Class<*>): Pair<Field, Method> =
        component.declaredFields.mapNotNull { field ->
            if (Modifier.isStatic(field.modifiers) || field.type != List::class.java) return@mapNotNull null
            val list = field.genericType as? ParameterizedType ?: return@mapNotNull null
            val wrapper = list.actualTypeArguments.singleOrNull() as? Class<*> ?: return@mapNotNull null
            if (View::class.java.isAssignableFrom(wrapper)) return@mapNotNull null
            val textSetter = wrapper.declaredMethods.any {
                !Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                    it.parameterTypes.contentEquals(arrayOf(CharSequence::class.java, TextView.BufferType::class.java))
            }
            if (!textSetter) return@mapNotNull null
            field.apply { isAccessible = true } to viewGetter(wrapper)
        }.single()

    /** 标准正文带有额外的 CharSequence 参数，快速文本控件只接收字体对象。 */
    fun textDrawableSetter(type: Class<*>, withText: Boolean): Method =
        type.declaredMethods.single {
            val p = it.parameterTypes
            it.name == "setTextDrawable" && !Modifier.isStatic(it.modifiers) && !it.isBridge &&
                it.returnType == Void.TYPE && p.size == (if (withText) 2 else 1) &&
                !p[0].isPrimitive && (!withText || p[1] == CharSequence::class.java)
        }.apply { isAccessible = true }

    private class FontAccess(val getter: Method?)
    private val fonts = ConcurrentHashMap<Class<*>, FontAccess>()

    fun hasCustomFont(view: Any): Boolean {
        val getter = fonts.computeIfAbsent(view.javaClass) { type ->
            FontAccess(runCatching {
                val font = textDrawableSetter(type, withText = true).parameterTypes[0]
                // QQ 子类还有一个同返回值的转发方法，只在实际持有字体的父类查找。
                val owner = type.getMethod("setFontDrawable", font).declaringClass
                owner.declaredMethods.single {
                    !Modifier.isStatic(it.modifiers) && !it.isBridge &&
                        it.parameterCount == 0 && it.returnType == font
                }.apply { isAccessible = true }
            }.onFailure { Log.warn("QQ 个性字体读取方法未适配", it) }.getOrNull())
        }.getter ?: return false
        return runCatching { getter.invoke(view) != null }.getOrDefault(false)
    }
}
