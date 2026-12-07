package com.qm.qqzygisk.hook.utils

import android.content.Context
import android.content.Intent
import com.highcapable.kavaref.KavaRef.Companion.asResolver
import com.qm.qqzygisk.ui.activity.SettingActivity
import com.qm.qqzygisk.hook.parasitic.AppLifecycle

fun Any.set(key: String, value: Any?) {
    asResolver()
        .firstField {
            name = key
            superclass()
        }
        .set(value)
}

fun <T> Any.get(key: String): T? {
    return asResolver()
        .firstField { name = key }
        .get<T>()
}

fun Context.startModuleSettings() {
    startActivity(Intent(this, SettingActivity::class.java))
}

/**
 * 获取数组内容依次列出的字符串表示
 * @return [String]
 */
internal inline fun <reified T> Array<out T>.value() = if (isNotEmpty()) {
    var value = ""
    forEach { value += "$it, " }
    "[${value.trim().let { it.substring(0, it.lastIndex) }}]"
} else "[]"

/**
 * 监听当前 Hook APP 生命周期装载事件
 *
 * @param isOnFailureThrowToApp 是否在发生异常时将异常抛出给宿主 - 默认是 (仅在第一个 Hooker 设置有效)
 * @param initiate 方法体
 */
inline fun onAppLifecycle(isOnFailureThrowToApp: Boolean = true, initiate: AppLifecycle.() -> Unit) =
    AppLifecycle(isOnFailureThrowToApp).apply(initiate).build()