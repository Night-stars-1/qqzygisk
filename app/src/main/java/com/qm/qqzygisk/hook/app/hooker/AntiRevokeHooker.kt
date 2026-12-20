package com.qm.qqzygisk.hook.app.hooker

import android.content.Context
import com.qm.qqzygisk.hook.app.base.BaseHooker
import com.qm.qqzygisk.hook.app.chat.NtMsgAccess
import com.qm.qqzygisk.hook.app.chat.RecalledMessages
import com.qm.qqzygisk.hook.app.chat.RevokePushParser
import com.qm.qqzygisk.hook.app.chat.RevokeTip
import com.qm.qqzygisk.hook.app.data.HostData.toAppClass
import com.qm.qqzygisk.hook.utils.HookSettings
import com.qm.qqzygisk.hook.utils.Log
import io.github.nightstars1.hookbridge.hook
import io.github.nightstars1.hookbridge.intercept
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 保留对方撤回的消息（私聊和群聊），自己撤回不受影响。
 *
 * NT 内核收消息只有两个入口，都是 `IQQNTWrapperSession$CppProxy` 的 native 方法：
 *  - `native_onMsfPush(long, String cmd, byte[] pb, PushExtraInfo)`：在线推送与离线同步推送；
 *  - `native_onSendSSOReply(long, long, String cmd, int, String, MsfRspInfo)`：同步与漫游拉取的回包。
 * 上层所有分发路径都汇入这两处；native 方法不会被 ART 内联进调用方，挂在这里不需要任何去优化。
 * 撤回通知在进入内核前从 protobuf 中剔除，原消息因此不会被删除；之后插一条本地灰条说明被撤回。
 *
 * 本机 uid 取自内核会话初始化 `native_init(long, InitSessionConfig, …)` 的 `selfUid`：
 * 会话初始化早于任何消息入口，冷启动第一批同步包也能区分自己的撤回。
 */
object AntiRevokeHooker : BaseHooker() {
    override val key = "anti_revoke"
    override val name = "消息防撤回"
    override val description = "保留本机已收到的对方撤回消息；未收到正文时明确提示。支持私聊和群聊，自己撤回不受影响。"
    override val defaultEnabled = false

    private const val SESSION_PROXY = "com.tencent.qqnt.kernel.nativeinterface.IQQNTWrapperSession\$CppProxy"
    private const val SESSION_CONFIG = "com.tencent.qqnt.kernel.nativeinterface.InitSessionConfig"
    private const val RSP_INFO = "com.tencent.qqnt.kernel.nativeinterface.MsfRspInfo"

    /** 已挂钩的 CppProxy 类；宿主换了 ClassLoader 得到另一份类时需要重新挂钩。 */
    @Volatile
    private var hookedProxy: Class<*>? = null

    @Volatile
    private var selfUid = ""

    override fun initOnce() {
        install()
    }

    /**
     * 宿主 Context 就绪（Application 与每个 Activity）时调用：载入已撤回标记，
     * 并在宿主替换 ClassLoader 后把 hook 补挂到新的类副本上。
     */
    fun onHostContextReady(context: Context) {
        runCatching { RecalledMessages.initialize(context.applicationContext ?: context) }
            .onFailure { Log.warn("载入已撤回标记失败", it) }
        ensureInstalled()
    }

    /** 已挂钩的类与当前宿主 ClassLoader 解析出的类不同时重新挂钩。 */
    fun ensureInstalled() {
        runCatching { install() }.onFailure { Log.warn("防撤回挂钩失败", it) }
    }

    @Synchronized
    private fun install() {
        val proxy = SESSION_PROXY.toAppClass()
        if (proxy === hookedProxy) return
        val config = SESSION_CONFIG.toAppClass()
        val rspInfo = RSP_INFO.toAppClass()
        val selfUidField = config.getField("selfUid")
        val pbBufferField = rspInfo.getField("pbBuffer")
        val long = Long::class.javaPrimitiveType
        val init = proxy.method("native_init") { p -> p.size == 5 && p[0] == long && p[1] == config }
        val push = proxy.method("native_onMsfPush") { p ->
            p.size == 4 && p[0] == long && p[1] == String::class.java && p[2] == ByteArray::class.java
        }
        val reply = proxy.method("native_onSendSSOReply") { p ->
            p.size == 6 && p[0] == long && p[2] == String::class.java && p[5] == rspInfo
        }
        init.hook {
            before { captureSelfUid(args[1], selfUidField) }
        }
        // 同步包里可能同时有原消息和撤回。先把过滤后的包交给 QQ，再排队查询原消息。
        push.intercept { chain ->
            val cmd = chain.arg(1) as? String ?: return@intercept chain.proceed()
            if (cmd !in RevokePushParser.PUSH_COMMANDS || !enabled()) return@intercept chain.proceed()
            val pb = chain.arg(2) as? ByteArray ?: return@intercept chain.proceed()
            val filtered = RevokePushParser.filter(cmd, pb, selfUid) ?: return@intercept chain.proceed()
            val account = runCatching { NtMsgAccess.selfUin() }.getOrDefault("")
            // 无需 ACK 的单条撤回可直接丢弃，其余消息及 ACK 仍需送达。
            val result = if (filtered.payload.isEmpty()) null else {
                chain.proceed(arrayOf(chain.arg(0), cmd, filtered.payload, chain.arg(3)))
            }
            onFiltered(account, cmd, filtered.recalls)
            result
        }
        reply.intercept { chain ->
            val cmd = chain.arg(2) as? String ?: return@intercept chain.proceed()
            if (cmd !in RevokePushParser.SSO_REPLY_COMMANDS || !enabled()) return@intercept chain.proceed()
            val rsp = chain.arg(5) ?: return@intercept chain.proceed()
            val pb = pbBufferField.get(rsp) as? ByteArray ?: return@intercept chain.proceed()
            val filtered = RevokePushParser.filter(cmd, pb, selfUid) ?: return@intercept chain.proceed()
            val account = runCatching { NtMsgAccess.selfUin() }.getOrDefault("")
            // 回包必须送达：请求方在等这条回复，空载荷也是合法结果。
            pbBufferField.set(rsp, filtered.payload)
            val result = chain.proceed()
            onFiltered(account, cmd, filtered.recalls)
            result
        }
        hookedProxy = proxy
        Log.info("防撤回已挂钩 ${proxy.simpleName}: native_init / native_onMsfPush / native_onSendSSOReply")
    }

    private fun enabled(): Boolean = HookSettings.isEnabled(key, defaultEnabled)

    private fun captureSelfUid(config: Any?, field: Field) {
        val uid = runCatching { field.get(config) as? String }.getOrNull().orEmpty()
        if (NtMsgAccess.isUid(uid)) {
            selfUid = uid
            Log.info("防撤回已取得本机 uid")
        } else {
            Log.warn("内核会话初始化未带本机 uid，撤回将一律按对方撤回拦截")
        }
    }

    private fun onFiltered(accountUin: String, cmd: String, recalls: List<RevokePushParser.RecallPush>) {
        Log.info("防撤回剔除 ${recalls.size} 条撤回: ${cmd.substringAfterLast('.')}")
        val onlyIfLocalPresent = cmd in RevokePushParser.ROAM_PULL_COMMANDS
        // 即使提示排队失败，也不能让拦截器回退执行已丢弃的单条撤回。
        recalls.forEach { recall ->
            runCatching { RevokeTip.show(accountUin, recall, onlyIfLocalPresent) }
                .onFailure { Log.warn("防撤回提示排队失败", it) }
        }
    }

    private fun Class<*>.method(name: String, matches: (Array<Class<*>>) -> Boolean): Method =
        declaredMethods.singleOrNull { it.name == name && matches(it.parameterTypes) }
            ?: error("${this.name}.$name 签名不唯一或不存在")
}
