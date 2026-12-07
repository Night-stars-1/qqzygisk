package com.qm.qqzygisk.hook.core

import com.qm.qqzygisk.hook.app.DouyinEntry
import com.qm.qqzygisk.hook.app.QQEntry
import com.qm.qqzygisk.hook.app.WeChatEntry
import com.qm.qqzygisk.hook.parasitic.AppParasitics
import org.lsposed.lsparanoid.Obfuscate

@Obfuscate
object ApplicationHook {
    fun init(packageName: String, classloader: ClassLoader) {
        val entry: (ClassLoader, String) -> Unit = when (packageName) {
            "com.tencent.mobileqq" -> QQEntry::init
            "com.tencent.mm" -> WeChatEntry::init
            "com.ss.android.ugc.aweme" -> DouyinEntry::init
            else -> return
        }
        // 模块资源与模块 Activity 依赖它，必须先于任何宿主 hook。
        AppParasitics.initModuleActivities()
        entry(classloader, packageName)
    }
}