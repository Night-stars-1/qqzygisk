package io.github.nightstars1.hookbridge

import android.util.Log
import com.v7878.vmtools.Hooks
import com.v7878.vmtools.Hooks.EntryPointType
import java.lang.reflect.Field

/**
 * Zygisk 下的包就绪通知：与 `LoadedApk.createOrUpdateClassLoaderLocked` 互换入口，
 * 原方法执行完（ClassLoader 已创建）后回调监听器。
 */
internal object ZygiskBootstrap {
    private const val TAG = "HookBridge"
    private const val TARGET = "createOrUpdateClassLoaderLocked"

    @Volatile
    private var listener: PackageReadyListener? = null
    private lateinit var packageNameField: Field
    private lateinit var classLoaderField: Field

    fun install(listener: PackageReadyListener) {
        val loadedApk = Class.forName("android.app.LoadedApk")
        packageNameField = loadedApk.getDeclaredField("mPackageName").apply { isAccessible = true }
        classLoaderField = loadedApk.getDeclaredField("mClassLoader").apply { isAccessible = true }
        this.listener = listener
        val target = loadedApk.declaredMethods.first { it.name == TARGET }
        val hooker = ZygiskBootstrap::class.java.getDeclaredMethod(TARGET, Any::class.java, Any::class.java)
        Hooks.hookSwap(target, EntryPointType.CURRENT, hooker, EntryPointType.DIRECT)
    }

    /** 入口互换后：外部调用 LoadedApk 原方法会进入这里，这里的自调用则执行原方法。 */
    @JvmStatic
    private fun createOrUpdateClassLoaderLocked(loadedApk: Any, addedPaths: Any?) {
        createOrUpdateClassLoaderLocked(loadedApk, addedPaths)
        try {
            val packageName = packageNameField.get(loadedApk) as String
            val classLoader = classLoaderField.get(loadedApk) as ClassLoader
            checkNotNull(listener).onPackageReady(packageName, classLoader)
        } catch (th: Throwable) {
            Log.e(TAG, "包就绪回调失败", th)
        }
    }
}
