package com.qm.qqzygisk.hook.app.hooker

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.view.View
import com.qm.qqzygisk.R
import com.qm.qqzygisk.hook.app.base.BaseHooker
import com.qm.qqzygisk.hook.app.chat.NtMsgAccess
import com.qm.qqzygisk.hook.app.chat.TelegramMessageGroups
import com.qm.qqzygisk.hook.app.chat.TelegramMessageStyle
import com.qm.qqzygisk.hook.utils.HookSettings
import com.qm.qqzygisk.hook.utils.Log
import java.util.WeakHashMap

/** 复用 QQ 原生消息行的绑定回调。只持有当前行的显示状态。 */
internal object TelegramChatHooker : BaseHooker() {
    override val key = "telegram_chat"
    override val name = "Telegram 风格消息"
    override val description = "调整消息气泡、文件卡片、引用和链接预览，合并连续消息的头像并显示发送时间。切换后重新进入聊天生效。"

    private val rows = WeakHashMap<View, Unit>()
    private var warned = false
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, name ->
        if (name == key) Handler(Looper.getMainLooper()).post {
            if (!enabled()) rows.keys.toList().forEach(::clear)
        }
    }

    override fun initOnce() {
        HookSettings.registerChangeListener(listener)
    }

    fun enabled() = HookSettings.isEnabled(key, defaultEnabled)

    // 设备会话（DATALINE、DATALINEMQQ）也使用标准消息气泡，仅在显示层支持。
    fun supports(type: Int) = NtMsgAccess.isSupportedChat(type) || type == 8 || type == 134

    fun bind(row: View, bubble: View, item: Any) {
        if (Looper.myLooper() !== Looper.getMainLooper()) return
        runCatching {
            val record = NtMsgAccess.invokeNoArg(item, "getMsgRecord") ?: return
            val type = NtMsgAccess.asInt(NtMsgAccess.invokeNoArg(record, "getChatType")) ?: return
            if (!supports(type)) return
            val outgoing = NtMsgAccess.invokeNoArg(item, "isSelf") as? Boolean ?: return
            val style = TelegramMessageStyle(row, record, outgoing)
            row.setTag(R.id.qqz_telegram_bubble, style)
            rows[row] = Unit
            style.bind(bubble, item)
            TelegramMessageGroups.bind(row, bubble, item, outgoing, style::joined)
        }.onFailure {
            clear(row)
            warn(it)
        }
    }

    /** 预览的异步挂载会让 QQ 重新应用默认皮肤，只刷新仍持有该布局的行。 */
    fun refresh(layout: View) {
        var current: View? = layout
        while (current != null) {
            val style = current.getTag(R.id.qqz_telegram_bubble) as? TelegramMessageStyle
            if (style != null) {
                runCatching { style.refresh() }.onFailure(::warn)
                return
            }
            current = current.parent as? View
        }
    }

    fun clear(row: View) {
        val style = row.getTag(R.id.qqz_telegram_bubble) as? TelegramMessageStyle ?: return
        row.setTag(R.id.qqz_telegram_bubble, null)
        rows.remove(row)
        runCatching { TelegramMessageGroups.clear(row) }.onFailure(::warn)
        runCatching { style.restore() }.onFailure(::warn)
    }

    private fun warn(error: Throwable) {
        if (warned) return
        warned = true
        Log.warn("Telegram 聊天样式应用失败", error)
    }
}
