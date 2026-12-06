package io.github.nightstars1.hookbridge

import java.lang.reflect.Executable

/** 当前生效的 Hook 后端。 */
enum class HookFramework {
    /** Zygisk（ZygoteLoader + AndroidVMTools）。 */
    ZYGISK,

    /** LSPosed 等实现 libxposed API 101+ 的框架。 */
    XPOSED,
}

/** 宿主包的 ClassLoader 创建完成。同一进程可能多次回调（插件包、WebView 等），需自行按包名过滤。 */
fun interface PackageReadyListener {
    fun onPackageReady(packageName: String, classLoader: ClassLoader)
}

/**
 * 一次被 Hook 方法调用的拦截链，语义对齐 libxposed `XposedInterface.Chain`。
 *
 * 参数下标不含 `this`；构造器的 [thisObject] 是正在构造的对象。
 */
interface HookChain {
    val executable: Executable

    /** 静态方法为 `null`。 */
    val thisObject: Any?

    val argCount: Int

    /** 读取第 [index] 个参数，基本类型返回装箱值。 */
    fun arg(index: Int): Any?

    /** 以原参数调用下一个拦截器或原方法；void 方法与构造器返回 `null`。 */
    fun proceed(): Any?

    /**
     * 以 [args] 调用下一个拦截器或原方法，长度必须等于 [argCount]。
     *
     * Zygisk 后端把 [args] 写回调用帧，之后 [arg] 读到的是新值；LSPosed 后端 [arg] 仍返回原值。
     */
    fun proceed(args: Array<Any?>): Any?
}

/** 拦截器：返回值即被 Hook 方法的返回值；void 方法与构造器返回 `null`。 */
fun interface HookInterceptor {
    @Throws(Throwable::class)
    fun intercept(chain: HookChain): Any?
}

internal interface HookBackend {
    val framework: HookFramework

    fun hook(target: Executable, interceptor: HookInterceptor)

    fun deoptimize(target: Executable): Boolean
}

/**
 * Zygisk 与 LSPosed 共用的 Hook 入口。
 *
 * - Zygisk：在 ZygoteLoader 的 `main()` 中调用 [installZygisk]；
 * - LSPosed：入口类继承 [HookBridgeXposedModule]，或在自有 `XposedModule.onModuleLoaded` 中调用 [XposedHookBridge.attach]。
 *
 * 之后两种环境都通过 [hook] / [Executable.intercept] / [Executable.hook] 安装 Hook。
 */
object HookBridge {
    @Volatile
    private var backend: HookBackend? = null

    /** 当前后端；尚未初始化（例如模块自身的设置界面进程）时为 `null`。 */
    val framework: HookFramework?
        get() = backend?.framework

    /**
     * 启用 Zygisk 后端，并在每个 `LoadedApk` 创建或更新 ClassLoader 后回调 [listener]。
     *
     * 每个进程只能调用一次。
     */
    @JvmStatic
    fun installZygisk(listener: PackageReadyListener) {
        attach(NativeHookBackend)
        ZygiskBootstrap.install(listener)
    }

    /** 安装拦截器。目标方法安装成功后会登记到 [HookDeoptimizer]，避免之后被误去优化。 */
    @JvmStatic
    fun hook(target: Executable, interceptor: HookInterceptor) {
        requireBackend().hook(target, interceptor)
        HookDeoptimizer.markHooked(target)
    }

    /** 让 [target] 回到解释执行，使其内联的已 Hook 方法重新生效。 */
    @JvmStatic
    fun deoptimize(target: Executable): Boolean = requireBackend().deoptimize(target)

    internal fun attach(newBackend: HookBackend) {
        synchronized(this) {
            val current = backend
            check(current == null || current.framework == HookFramework.XPOSED && newBackend.framework == HookFramework.XPOSED) {
                "HookBridge 已初始化为 ${current?.framework}，不能再切换为 ${newBackend.framework}"
            }
            // LSPosed 每个模块代际都会重新实例化入口类，此时用新代际的框架接口替换旧的。
            backend = newBackend
        }
    }

    private fun requireBackend(): HookBackend =
        backend ?: error("HookBridge 尚未初始化：Zygisk 调用 HookBridge.installZygisk，LSPosed 入口继承 HookBridgeXposedModule")
}

/** 以拦截链方式 Hook 当前方法或构造器。 */
fun Executable.intercept(interceptor: HookInterceptor) {
    HookBridge.hook(this, interceptor)
}
