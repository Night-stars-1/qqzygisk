package io.github.nightstars1.hookbridge

import java.lang.reflect.Executable
import java.lang.reflect.Modifier

/** 以 before/after 回调 Hook 当前方法或构造器。 */
fun Executable.hook(action: MemberHookCreator.() -> Unit) {
    MemberHookCreator(this).apply(action).build()
}

/**
 * before/after 风格的 Hook 构建器，基于 [HookChain] 实现，两种后端语义一致：
 *
 * 1. before 可修改 [MethodCall.args]，或设置 [MethodCall.result] 跳过原方法（此时不调用 after）；
 * 2. 原方法正常返回后执行 after，可读取或改写 [MethodCall.result]；
 * 3. 原方法抛出异常时直接向上传播，不调用 after。需要 finally 语义时改用 [intercept]。
 */
class MemberHookCreator internal constructor(private val target: Executable) {
    private var beforeHookCallback: (MethodCall.() -> Unit)? = null
    private var afterHookCallback: (MethodCall.() -> Unit)? = null

    fun before(initiate: MethodCall.() -> Unit) {
        beforeHookCallback = initiate
    }

    fun after(initiate: MethodCall.() -> Unit) {
        afterHookCallback = initiate
    }

    fun build() {
        val before = beforeHookCallback
        val after = afterHookCallback
        val isStatic = Modifier.isStatic(target.modifiers)
        HookBridge.hook(target) { chain ->
            val call = MethodCall(chain.thisObject, Array(chain.argCount, chain::arg), isStatic)
            before?.invoke(call)
            if (call.shouldSkipOriginalMethodCall) return@hook call.result
            call.onProceeded(chain.proceed(call.args))
            after?.invoke(call)
            call.result
        }
    }
}
