package com.qm.qqzygisk.hook.utils

import android.util.Log
import com.qm.qqzygisk.BuildConfig
import com.v7878.zygisk.ZygoteLoader
import org.lsposed.lsparanoid.Obfuscate

@Obfuscate
object Log {
    private const val LSP = "LSPosed"
    private const val TAG = "QQ Zygisk"

    /** QQ 设置页「调试模式」的设置键，见 [com.qm.qqzygisk.hook.app.hooker.DebugModeSetting]。 */
    const val DEBUG_MODE_KEY = "debug_mode"

    private data class WLogData(
        val tag: String = TAG,
        val priority: String = "",
        var msg: String = "",
        var throwable: Throwable? = null
    ) {
        companion object {
            val packageName: String by lazy {
                ModuleUtils.packageName ?: BuildConfig.APPLICATION_ID
            }
        }
        override fun toString() = "[$tag][$priority][$packageName] $msg"
    }

    private fun log(data: WLogData) {
        when (data.priority) {
            "D" -> Log.d(LSP, data.toString(), data.throwable)
            "I" -> Log.i(LSP, data.toString(), data.throwable)
            "W" -> Log.w(LSP, data.toString(), data.throwable)
            "E" -> Log.e(LSP, data.toString(), data.throwable)
            else -> Log.wtf(LSP, data.toString(), data.throwable)
        }
    }

    /** 只在 QQ 设置页「调试模式」打开时输出；微信、抖音没有该开关，调试日志一律不输出。 */
    fun debug(msg: Any? = null, e: Throwable? = null) {
        if (!HookSettings.isEnabled(DEBUG_MODE_KEY, false)) return
        log(WLogData(priority = "D", msg = msg.toString(), throwable = e))
    }

    fun info(msg: Any? = null, e: Throwable? = null) {
        log(WLogData(priority = "I", msg = msg.toString(), throwable = e))
    }

    fun warn(msg: Any? = null, e: Throwable? = null) {
        log(WLogData(priority = "W", msg = msg.toString(), throwable = e))
    }

    fun error(msg: Any? = null, e: Throwable? = null) {
        log(WLogData(priority = "E", msg = msg.toString(), throwable = e))
    }
}