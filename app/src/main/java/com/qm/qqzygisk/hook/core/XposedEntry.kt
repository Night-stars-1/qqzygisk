package com.qm.qqzygisk.hook.core

import com.qm.qqzygisk.hook.utils.ModuleUtils
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import io.github.nightstars1.hookbridge.HookBridgeXposedModule

/** LSPosed（libxposed API 101+）入口，登记在 `META-INF/xposed/java_init.list`。 */
class XposedEntry : HookBridgeXposedModule() {
    override fun onModuleLoaded(param: ModuleLoadedParam) {
        super.onModuleLoaded(param)
        ModuleUtils.onXpLoadModule(moduleApplicationInfo.sourceDir)
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (param.isFirstPackage) ModuleUtils.onXpFirstPackage(param.packageName)
        ApplicationHook.init(param.packageName, param.classLoader)
    }
}
