package com.qm.qqzygisk.hook.app.chat

import android.content.Context
import android.content.SharedPreferences
import com.qm.qqzygisk.hook.utils.Log

/**
 * 已处理过的撤回提示，跨进程重启保留。
 *
 * QQ 重启后的离线同步会把已经处理过的撤回通知再送一遍；只在内存里去重，就会给同一条撤回再插一次提示。
 * 键由账号、会话和消息序号组成（没有序号时用撤回包指纹），与撤回经在线推送还是离线同步到达无关。
 * 只在提示线程上读写，不加锁；保留最近 [LIMIT] 条，按写入顺序淘汰。
 */
internal object RevokeTipHistory {
    private const val PREFERENCES_NAME = "qqzygisk_revoke_tips"
    private const val STORE_KEY = "handled"
    private const val LIMIT = 512

    private val keys = LinkedHashSet<String>()
    private var loaded = false

    fun key(account: String, chatType: Int, peer: String, seq: Long?, fingerprint: String): String =
        if (seq != null && seq > 0) "$account|$chatType|$peer|$seq" else "$account|$chatType|$peer|fp:$fingerprint"

    fun contains(context: Context?, key: String): Boolean {
        load(context)
        return key in keys
    }

    fun add(context: Context?, key: String) {
        load(context)
        if (!keys.add(key)) return
        while (keys.size > LIMIT) keys.remove(keys.first())
        val prefs = context?.let(::prefs) ?: return
        runCatching { prefs.edit().putString(STORE_KEY, keys.joinToString("\n")).apply() }
            .onFailure { Log.warn("保存撤回提示记录失败", it) }
    }

    /** 宿主 Context 不可用时只用内存记录，拿到 Context 后再并入磁盘上的历史。 */
    private fun load(context: Context?) {
        if (loaded || context == null) return
        loaded = true
        val stored = runCatching { prefs(context).getString(STORE_KEY, null) }
            .onFailure { Log.warn("读取撤回提示记录失败", it) }
            .getOrNull()
            ?.split('\n')
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        if (stored.isEmpty()) return
        val current = keys.toList()
        keys.clear()
        keys.addAll(stored)
        keys.addAll(current)
        while (keys.size > LIMIT) keys.remove(keys.first())
    }

    private fun prefs(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
}
