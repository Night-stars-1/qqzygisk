package com.qm.qqzygisk.hook.app.chat

import android.graphics.Paint
import android.graphics.drawable.Drawable
import com.qm.qqzygisk.hook.app.QQMethodCode
import com.qm.qqzygisk.hook.utils.HostTargetCache
import com.qm.qqzygisk.hook.utils.ShapeSelector
import com.v7878.dex.Opcode
import com.v7878.dex.immutable.FieldId
import com.v7878.dex.immutable.TypeId
import com.v7878.dex.immutable.bytecode.Instruction22c
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** 按字体工厂参数和构造器赋值关系还原字体描述，转换时只替换副本的正文。 */
internal class QQFontInfo private constructor(
    val factory: Method,
    private val constructor: Constructor<*>,
    private val arguments: List<Field>,
) {
    val type: Class<*> = constructor.declaringClass
    private val mutableFields = type.declaredFields.filter {
        !Modifier.isStatic(it.modifiers) && !Modifier.isFinal(it.modifiers) && it != arguments.first()
    }.onEach { it.isAccessible = true }

    fun text(info: Any): CharSequence = arguments.first().get(info) as CharSequence

    fun copy(info: Any, text: CharSequence): Any {
        val values = arrayOfNulls<Any>(constructor.parameterCount)
        values[0] = text
        for (index in 1 until arguments.size) values[index] = arguments[index].get(info)
        if (values.size > arguments.size) values[arguments.size] = 0 // Kotlin 默认参数掩码
        val copy = constructor.newInstance(*values)
        for (field in mutableFields) {
            val value = when (val original = field.get(info)) {
                is Paint -> Paint(original)
                is IntArray -> original.clone()
                else -> original
            }
            field.set(copy, value)
        }
        return copy
    }

    companion object {
        private val parameters = listOf(
            CharSequence::class.java, Integer.TYPE, Integer.TYPE, java.lang.Boolean.TYPE,
            String::class.java, java.lang.Long.TYPE, java.lang.Long.TYPE,
        )

        fun resolve(manager: Class<*>): QQFontInfo =
            HostTargetCache.resolve("qq-font-info", manager.classLoader!!) { targets ->
                val factory = targets.method("factory") {
                    manager.declaredMethods.single {
                        it.name == "getFontDrawable" && it.parameterCount == 1 && !it.isBridge &&
                            Drawable::class.java.isAssignableFrom(it.returnType) && !it.parameterTypes[0].isPrimitive
                    }
                }
                val type = factory.parameterTypes[0]
                val constructor = targets.constructor("fontInfo") {
                    val constructors = type.declaredConstructors
                    constructors.singleOrNull { ShapeSelector.matches(it, parameters) }
                        ?: constructors.single(ShapeSelector.maskedConstructorShape("字体描述", parameters).matches)
                }
                val fields by lazy { argumentFields(constructor) }
                val arguments = parameters.indices.map { index ->
                    targets.field("argument$index") { fields[index] }
                }
                QQFontInfo(factory, constructor, arguments)
            }

        // 同为 int 的字体 ID / 字体类型、同为 long 的时间戳 / 消息 ID 不能按反射顺序区分。
        // 构造器开头将七个输入写到 this，再复用寄存器初始化画笔、颜色等可变状态。
        private fun argumentFields(constructor: Constructor<*>): List<Field> {
            val type = constructor.declaringClass
            val code = QQMethodCode(type).body(constructor)
            val receiver = code.registerCount - 1 - constructor.parameterTypes.sumOf { TypeId.of(it).registerCount }
            val writes = code.instructions.asSequence().filterIsInstance<Instruction22c>()
                .filter { it.register2 == receiver && it.opcode in FIELD_WRITES }
                .take(parameters.size).associateBy { it.register1 }
            var register = receiver + 1
            return parameters.map { parameter ->
                val id = writes.getValue(register).reference1 as FieldId
                check(id.declaringClass == TypeId.of(type) && id.type == TypeId.of(parameter))
                register += id.type.registerCount
                type.getDeclaredField(id.name)
            }.also { check(it.distinct().size == parameters.size) }
        }

        private val FIELD_WRITES = setOf(Opcode.IPUT, Opcode.IPUT_BOOLEAN, Opcode.IPUT_WIDE, Opcode.IPUT_OBJECT)
    }
}
