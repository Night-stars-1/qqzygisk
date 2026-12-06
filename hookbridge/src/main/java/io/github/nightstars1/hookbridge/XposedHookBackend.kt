package io.github.nightstars1.hookbridge

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Executable

/** LSPosed 后端：libxposed API 101+ 的拦截链 Hook。 */
internal class XposedHookBackend(private val xposed: XposedInterface) : HookBackend {
    override val framework: HookFramework
        get() = HookFramework.XPOSED

    override fun hook(target: Executable, interceptor: HookInterceptor) {
        xposed.hook(target).intercept { chain -> interceptor.intercept(XposedHookChain(chain)) }
    }

    override fun deoptimize(target: Executable): Boolean = xposed.deoptimize(target)
}

private class XposedHookChain(private val chain: XposedInterface.Chain) : HookChain {
    override val executable: Executable
        get() = chain.executable

    override val thisObject: Any?
        get() = chain.thisObject

    override val argCount: Int
        get() = chain.args.size

    override fun arg(index: Int): Any? = chain.getArg(index)

    override fun proceed(): Any? = chain.proceed()

    override fun proceed(args: Array<Any?>): Any? = chain.proceed(args)
}

/** 供已自行继承 `XposedModule` 的项目在 `onModuleLoaded` 中接入 [HookBridge]。 */
object XposedHookBridge {
    @JvmStatic
    fun attach(xposed: XposedInterface) {
        HookBridge.attach(XposedHookBackend(xposed))
    }
}

/**
 * LSPosed 入口基类：在 [onModuleLoaded] 中接入 [HookBridge]。
 *
 * 子类覆写 [onModuleLoaded] 时必须先调用 `super`；宿主逻辑写在 `onPackageReady(PackageReadyParam)`。
 * 入口类需写入 `META-INF/xposed/java_init.list`。
 */
abstract class HookBridgeXposedModule : XposedModule() {
    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        XposedHookBridge.attach(this)
    }
}
