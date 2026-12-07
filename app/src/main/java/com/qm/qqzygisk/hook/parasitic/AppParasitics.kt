package com.qm.qqzygisk.hook.parasitic

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.highcapable.kavaref.extension.lazyClass
import com.qm.qqzygisk.R
import com.qm.qqzygisk.hook.utils.Log
import com.qm.qqzygisk.hook.utils.ModuleUtils
import io.github.nightstars1.hookbridge.activity.ModuleActivities
import io.github.nightstars1.hookbridge.hook

@JvmOverloads
fun Context.registerReceiver(
    filter: IntentFilter,
    flags: Int? = null,
    exported: Boolean = true,
    body: BroadcastReceiver.(context: Context, intent: Intent) -> Unit
): BroadcastReceiver {
    val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (context == null || intent == null) return
            body(context, intent)
        }
    }
    var receiverFlags = flags

    if (exported)
        receiverFlags = if (receiverFlags == null) Context.RECEIVER_EXPORTED
        else receiverFlags or Context.RECEIVER_EXPORTED

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        if (receiverFlags != null)
            registerReceiver(receiver, filter, receiverFlags)
        else registerReceiver(receiver, filter)
    else registerReceiver(receiver, filter)

    return receiver
}

internal object AppParasitics {
    /** Android 系统框架名称 */
    internal const val SYSTEM_FRAMEWORK_NAME = "android"

    /** 当前 Hook APP (宿主) 的生命周期演绎者数组 */
    private val appLifecycleActors = mutableMapOf<String, AppLifecycleActor>()

    /**
     * 当前 Hook APP (宿主) 的全局生命周期 Application
     */
    var hostApplication: Application? = null

    val appApplication get() = ActivityThreadClass.resolve().firstMethod { name = "currentApplication" }.invoke<Application>()

    val appContext get() = hostApplication ?: appApplication

    private val ActivityThreadClass by lazyClass("android.app.ActivityThread")

    /** [Application.attach] 回调是否已记录过日志 */
    private val attachCallbackLogged = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 全局框架生命周期 hook 只安装一次，避免 LoadedApk 二次更新导致重复挂钩。 */
    private val lifecycleRegistered = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 配置模块 Activity 与资源注入：资源 APK 路径、资源可用性判定，以及宿主 Activity 创建前派发生命周期回调。
     *
     * 只需在进入宿主时调用一次，之后 [ModuleActivities.register] / 资源注入才会生效。
     */
    internal fun initModuleActivities() {
        ModuleActivities.init(
            ModuleActivities.Config(
                moduleApkPath = { ModuleUtils.moduleAppFilePath },
                isResourcesReady = { resources ->
                    runCatching {
                        resources.getColor(R.color.qqz_primary, null)
                        resources.getResourceName(R.style.Theme_AppDefault)
                    }.isSuccess
                },
                beforeActivityCreate = ::dispatchBeforeActivityCreate,
            )
        )
    }


    /**
     * 在宿主 Activity 创建入口（`ModuleActivities` 的 Instrumentation 包装 `callActivityOnCreate`）转发给宿主原始实现之前，
     * 派发所有 [AppLifecycleActor.beforeActivityCreateCallback]。
     *
     * 这里是普通 Java 子类的直接方法调用，不是框架 Instrumentation 的 HookTransformer，
     * 因此依赖宿主 UI 的安装在首个 Activity 方法体执行前同步完成，且不会在 hook 回调里再次嵌套安装。
     */
    internal fun dispatchBeforeActivityCreate(activity: Activity) {
        if (appLifecycleActors.isEmpty()) return
        appLifecycleActors.forEach { (_, actor) ->
            runCatching { actor.beforeActivityCreateCallback?.invoke(activity) }
                .onFailure { Log.error("beforeActivityCreate", it) }
        }
    }

    /**
     * 注入当前 Hook APP (宿主) 全局生命周期
     * @param packageName 包名
     */
    internal fun registerToAppLifecycle(packageName: String) {
        if (appLifecycleActors.isEmpty()) return
        if (!lifecycleRegistered.compareAndSet(false, true)) return

        /** Hook [Application] 装载方法 */
        runCatching {
            // Hook Resources.setImpl，在系统替换底层 ResourcesImpl 时重新注入模块资源
//            Resources::class.resolve()
//                .optional(silent = true)
//                .firstMethodOrNull { name = "setImpl" }
//                ?.hook {
//                    after {
//                        runCatching {
//                            val res = this.instance as? Resources ?: return@after
//                            if (injectedResources.contains(res)) {
//                                Log.info("setImpl re-inject: resources=$res assets=${res.assets}")
//                                res.assets.asResolver()
//                                    .firstMethod {
//                                        name = "addAssetPath"
//                                        parameters(String::class)
//                                    }.invoke(ModuleUtils.moduleAppFilePath)
//                            }
//                        }.onFailure { Log.error("setImpl re-inject failed", it) }
//                    }
//                }
            Application::class.resolve()
                .optional(silent = true)
                .apply {
                    // 最早的初始化时机
                    runCatching {
                        firstMethod {
                            name = "attach";
                            parameters(Context::class)
                        }
                            .hook {
                                before {
                                    runCatching {
                                        if (attachCallbackLogged.compareAndSet(false, true)) {
                                            Log.info("Application.attach 回调已触发")
                                        }
                                        appLifecycleActors.forEach { (_, actor) ->
                                            (this.args[0] as? Context?)?.also { actor.attachBaseContextCallback?.invoke(it, false) }
                                        }
                                    }.onFailure { Log.error("attach",it) }
                                }
                                after {
                                    runCatching {
                                        appLifecycleActors.forEach { (_, actor) ->
                                            (this.args[0] as? Context?)?.also { actor.attachBaseContextCallback?.invoke(it, true) }
                                        }
                                    }.onFailure { Log.error("attach",it) }
                                }
                            }
                        Log.info("Application.attach 生命周期 hook 已安装")
                    }.onFailure {
                        // 找不到 attach 时生命周期回调永远不会触发，宿主侧必须自带兜底。
                        Log.error("安装 Application.attach 生命周期 hook 失败", it)
                    }

                    // 应用终止时调用
                    // 用于清理资源、保存状态
                    firstMethod {
                        name = "onTerminate"
                    }
                        .hook {
                            after {
                                runCatching {
                                    appLifecycleActors.forEach { (_, actor) ->
                                        (this.instance as? Application?)?.also { actor.onTerminateCallback?.invoke(it) }
                                    }
                                }.onFailure { Log.error("onTerminate",it) }
                            }
                        }

                    // 系统内存不足时调用
                    // 用于释放非必要资源
                    firstMethod {
                        name = "onLowMemory"
                    }
                        .hook {
                            after {
                                runCatching {
                                    appLifecycleActors.forEach { (_, actor) ->
                                        (this.instance as? Application?)?.also { actor.onLowMemoryCallback?.invoke(it) }
                                    }
                                }.onFailure { Log.error("onLowMemory",it) }
                            }
                        }

                    // 系统内存压力变化时调用
                    // 根据 level 参数决定释放多少资源
                    firstMethod {
                        name = "onTrimMemory"
                        parameters(Int::class)
                    }
                        .hook {
                            after {
                                runCatching {
                                    val self = this.instance as? Application? ?: return@after
                                    val type = this.args[0] as? Int? ?: return@after
                                    appLifecycleActors.forEach { (_, actor) -> actor.onTrimMemoryCallback?.invoke(self, type) }
                                }.onFailure { Log.error("onTrimMemory", it) }
                            }
                        }

                    // 配置变更时调用
                    // 如屏幕旋转、语言切换、深色模式等
                    firstMethod {
                        name = "onConfigurationChanged"
                    }
                        .hook {
                            after {
                                runCatching {
                                    val self = this.instance as? Application? ?: return@after
                                    val config = this.args[0] as? Configuration? ?: return@after
                                    appLifecycleActors.forEach { (_, actor) -> actor.onConfigurationChangedCallback?.invoke(self, config) }
                                }.onFailure { Log.error("onConfigurationChanged", it) }
                            }
                        }
                }

            // Application 完全初始化后调用
            // 用于执行模块初始化逻辑、注册广播接收器
            Instrumentation::class
                .resolve()
                .optional(silent = true)
                .firstMethodOrNull { name = "callApplicationOnCreate" }
                ?.hook {
                    after {
                        runCatching {
                            (this.args[0] as? Application?)?.also {
                                /**
                                 * 注册广播
                                 * @param result 回调 - ([Context] 当前实例, [Intent] 当前对象)
                                 */
                                fun IntentFilter.registerReceiver(result: (Context, Intent) -> Unit) {
                                    it.registerReceiver(filter = this, exported = true) { context, intent ->
                                        result(context, intent)
                                    }
                                }
                                hostApplication = it
                                appLifecycleActors.forEach { (_, actor) ->
                                    actor.onCreateCallback?.invoke(it)
                                    actor.onReceiverActionsCallbacks.takeIf { e -> e.isNotEmpty() }?.forEach { (_, e) ->
                                        if (e.first.isNotEmpty()) IntentFilter().apply {
                                            e.first.forEach { action -> addAction(action) }
                                        }.registerReceiver(e.second)
                                    }
                                    actor.onReceiverFiltersCallbacks.takeIf { e -> e.isNotEmpty() }
                                        ?.forEach { (_, e) -> e.first.registerReceiver(e.second) }
                                }
                            }
                        }.onFailure { Log.error("callApplicationOnCreate",it) }
                    }
                }
        }.onFailure { Log.error("registerToAppLifecycle", it) }
    }
    /**
     * 当前 Hook APP (宿主) 的生命周期演绎者
     */
    internal class AppLifecycleActor {

        internal companion object {

            /** 是否在发生异常时将异常抛出给宿主 */
            internal var isOnFailureThrowToApp: Boolean? = null

            /**
             * 获取、创建新的 [AppLifecycleActor]
             * @param instance 实例
             * @return [AppLifecycleActor]
             */
            internal fun get(instance: Any) =
                appLifecycleActors[instance.toString()] ?: AppLifecycleActor().apply { appLifecycleActors[instance.toString()] = this }
        }

        /** [Application.attachBaseContext] 回调 */
        internal var attachBaseContextCallback: ((Context, Boolean) -> Unit)? = null

        /** [Application.onCreate] 回调 */
        internal var onCreateCallback: (Application.() -> Unit)? = null

        /** 宿主 Activity 创建前回调（在宿主原始 callActivityOnCreate 之前派发） */
        internal var beforeActivityCreateCallback: ((Activity) -> Unit)? = null

        /** [Application.onTerminate] 回调 */
        internal var onTerminateCallback: (Application.() -> Unit)? = null

        /** [Application.onLowMemory] 回调 */
        internal var onLowMemoryCallback: (Application.() -> Unit)? = null

        /** [Application.onTrimMemory] 回调 */
        internal var onTrimMemoryCallback: ((Application, Int) -> Unit)? = null

        /** [Application.onConfigurationChanged] 回调 */
        internal var onConfigurationChangedCallback: ((Application, Configuration) -> Unit)? = null

        /** 系统广播监听回调 */
        internal val onReceiverActionsCallbacks = mutableMapOf<String, Pair<Array<out String>, (Context, Intent) -> Unit>>()

        /** 系统广播监听回调 */
        internal val onReceiverFiltersCallbacks = mutableMapOf<String, Pair<IntentFilter, (Context, Intent) -> Unit>>()
    }
}