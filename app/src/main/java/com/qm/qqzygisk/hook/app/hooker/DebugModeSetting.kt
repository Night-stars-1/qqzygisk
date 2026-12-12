package com.qm.qqzygisk.hook.app.hooker

import com.qm.qqzygisk.hook.app.base.BaseSetting
import com.qm.qqzygisk.hook.utils.Log

/**
 * QQ 设置页的「调试模式」开关，只控制日志：关闭时 [com.qm.qqzygisk.hook.utils.Log.debug] 不输出。
 * 不安装任何 hook；修改立即生效，无需重启 QQ。
 */
object DebugModeSetting : BaseSetting() {
    override val key = Log.DEBUG_MODE_KEY
    override val name = "调试模式"
    override val description = "输出详细调试日志（图片 rkey、相机、防撤回原消息查询等），用于排查问题。日常使用保持关闭。"
    override val defaultEnabled = false
}
