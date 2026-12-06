package io.github.nightstars1.hookbridge

/**
 * [MemberHookCreator] 的 before/after 回调参数。
 *
 * - [args] 不含 `this`，可原地修改或整体替换，原方法以修改后的参数执行；
 * - before 中给 [result] 赋值会跳过原方法与 after，直接返回该值。
 */
class MethodCall internal constructor(
    private val thisObject: Any?,
    var args: Array<Any?>,
    val isStatic: Boolean,
) {
    val instance: Any
        get() = if (isStatic) error("该方法为静态成员，没有instance") else thisObject!!

    private var resultValue: Any? = null
    private var skipOriginalMethodCall = false

    var result: Any?
        get() = resultValue
        set(value) {
            skipOriginalMethodCall = true
            resultValue = value
        }

    val shouldSkipOriginalMethodCall: Boolean
        get() = skipOriginalMethodCall

    internal fun onProceeded(value: Any?) {
        resultValue = value
    }
}
