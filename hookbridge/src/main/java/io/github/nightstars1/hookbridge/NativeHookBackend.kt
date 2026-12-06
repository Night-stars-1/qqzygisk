package io.github.nightstars1.hookbridge

import android.util.Log
import com.v7878.unsafe.invoke.EmulatedStackFrame
import com.v7878.unsafe.invoke.Transformers
import com.v7878.vmtools.HookTransformer
import com.v7878.vmtools.Hooks
import com.v7878.vmtools.Hooks.EntryPointType
import java.lang.invoke.MethodHandle
import java.lang.reflect.Executable
import java.lang.reflect.Modifier

/**
 * Zygisk 后端：AndroidVMTools 直接改写 ArtMethod 入口。
 *
 * 拦截器异常按 libxposed `ExceptionMode.PROTECTIVE` 处理，与 LSPosed 默认行为一致：
 * 尚未 proceed 时记录日志并按原参数执行原方法；已 proceed 时返回原方法的结果（或重新抛出原方法的异常）。
 */
internal object NativeHookBackend : HookBackend {
    override val framework: HookFramework
        get() = HookFramework.ZYGISK

    override fun hook(target: Executable, interceptor: HookInterceptor) {
        val hasReceiver = !Modifier.isStatic(target.modifiers)
        val parameterTypes = target.parameterTypes
        Hooks.hook(
            target,
            EntryPointType.DIRECT,
            HookTransformer { original: MethodHandle, frame: EmulatedStackFrame ->
                val chain = NativeHookChain(target, parameterTypes, original, frame, hasReceiver)
                val result = try {
                    interceptor.intercept(chain)
                } catch (th: Throwable) {
                    chain.recover(th)
                }
                chain.setReturnValue(result)
            },
            EntryPointType.DIRECT,
        )
    }

    override fun deoptimize(target: Executable): Boolean {
        Hooks.deoptimize(target)
        return true
    }
}

/**
 * 直接读写调用帧的拦截链：[proceed] 在原帧上调用原方法，返回值留在帧的返回槽中，无需额外复制参数。
 */
private class NativeHookChain(
    override val executable: Executable,
    private val parameterTypes: Array<Class<*>>,
    private val original: MethodHandle,
    private val frame: EmulatedStackFrame,
    hasReceiver: Boolean,
) : HookChain {
    private val accessor = frame.accessor()

    /** 实例方法与构造器的 receiver 位于帧的 0 号槽。 */
    private val offset = if (hasReceiver) 1 else 0

    override val argCount: Int
        get() = parameterTypes.size

    override val thisObject: Any?
        get() = if (offset == 0) null else accessor.getValue(0)

    override fun arg(index: Int): Any? {
        if (index !in 0 until argCount) throw IndexOutOfBoundsException("参数下标 $index 超出范围 0..<$argCount")
        return accessor.getValue(index + offset)
    }

    private var proceeded = false
    private var proceedResult: Any? = null
    private var proceedError: Throwable? = null

    override fun proceed(): Any? {
        proceeded = true
        proceedResult = null
        proceedError = null
        try {
            Transformers.invokeExact(original, frame)
        } catch (th: Throwable) {
            proceedError = th
            throw th
        }
        return accessor.getValue(EmulatedStackFrame.RETURN_VALUE_IDX).also { proceedResult = it }
    }

    override fun proceed(args: Array<Any?>): Any? {
        require(args.size == argCount) { "参数个数 ${args.size} 与方法声明的 $argCount 不一致" }
        // 引用槽直接写入帧，不经过 ART 类型检查；全部校验通过后再写，避免校验失败时留下改了一半的帧。
        for (i in args.indices) {
            val type = parameterTypes[i]
            val value = args[i]
            if (type.isPrimitive) {
                requireNotNull(value) { "参数 $i 是 ${type.name}，不能为 null" }
            } else if (value != null && !type.isInstance(value)) {
                throw ClassCastException("参数 $i 需要 ${type.name}，实际为 ${value.javaClass.name}")
            }
        }
        for (i in args.indices) accessor.setValue(i + offset, args[i])
        return proceed()
    }

    /** 拦截器抛出 [error] 后的 PROTECTIVE 处理，返回最终结果或抛出原方法的异常。 */
    fun recover(error: Throwable): Any? {
        proceedError?.let { throw it }
        Log.e(TAG, "拦截器异常，已按原方法执行: ${executable.declaringClass.name}.${executable.name}", error)
        return if (proceeded) proceedResult else proceed()
    }

    /** void 返回类型下为空操作。 */
    fun setReturnValue(value: Any?) {
        accessor.setValue(EmulatedStackFrame.RETURN_VALUE_IDX, value)
    }
}

private const val TAG = "HookBridge"
