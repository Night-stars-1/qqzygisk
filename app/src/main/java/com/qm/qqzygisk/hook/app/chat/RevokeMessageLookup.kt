package com.qm.qqzygisk.hook.app.chat

import com.qm.qqzygisk.hook.app.data.HostData.appClassLoader
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Queries the kernel once, without changing or retaining any message record. */
internal object RevokeMessageLookup {
    enum class Status { PRESENT, MISSING, UNKNOWN }

    /**
     * 查询结果。[chatType] 是命中记录所在会话的类型，只在 [Status.PRESENT] 时有值：
     * 私聊撤回通知不区分好友私聊（1）与群临时会话（100），灰条和撤回标记必须落到原消息实际所在的会话。
     * [returned] 是内核返回的记录条数，-1 表示没有拿到结果。
     */
    data class Match(val status: Status, val chatType: Int? = null, val returned: Int = -1)

    private val queryMethods = ConcurrentHashMap<Class<*>, Method>()
    private val recordReaders = ConcurrentHashMap<Class<*>, RecalledRecordReader>()

    fun lookup(account: String, chatType: Int, peer: String, seq: Long?): Match {
        if (account.isEmpty() || peer.isEmpty() || seq == null || seq <= 0) return Match(Status.UNKNOWN)
        return runCatching {
            val service = NtMsgAccess.kernelMsgService() ?: return Match(Status.UNKNOWN)
            val contact = NtMsgAccess.createContact(chatType, peer) ?: return Match(Status.UNKNOWN)
            lookup(service, contact, RecalledMessageKey(account, chatType, peer, seq))
        }.getOrDefault(Match(Status.UNKNOWN))
    }

    /**
     * `getSingleMsg(contact, seq)` 返回的记录中，账号、对方、序号都一致且是普通消息才算原消息存在。
     * 一对一会话按私聊查询时，内核也会返回群临时会话（chatType 100）的记录：两者视为同一会话。
     */
    internal fun lookup(service: Any, contact: Any, key: RecalledMessageKey, timeoutMs: Long = 2_000L): Match =
        runCatching {
            val method = queryMethods[service.javaClass] ?: service.javaClass.methods.firstOrNull {
                val p = it.parameterTypes
                it.name == "getSingleMsg" && p.size == 3 && p[0].isInstance(contact) &&
                    p[1] == Long::class.javaPrimitiveType && p[2].isInterface
            }?.apply { isAccessible = true }?.also { queryMethods[service.javaClass] = it }
                ?: return Match(Status.UNKNOWN)
            val done = CountDownLatch(1)
            val result = AtomicReference(Match(Status.UNKNOWN))
            val callbackType = method.parameterTypes[2]
            val callback = Proxy.newProxyInstance(callbackType.classLoader ?: appClassLoader, arrayOf(callbackType)) { proxy, called, args ->
                when (called.name) {
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "RevokeMessageLookupCallback"
                    "onResult" -> {
                        val code = (args?.getOrNull(0) as? Number)?.toInt()
                        val records = args?.getOrNull(2) as? List<*>
                        result.set(if (code == 0 && records != null) match(records, key) else Match(Status.UNKNOWN))
                        done.countDown()
                        null
                    }
                    else -> null
                }
            }
            method.invoke(service, contact, key.msgSeq, callback)
            if (done.await(timeoutMs, TimeUnit.MILLISECONDS)) result.get() else Match(Status.UNKNOWN)
        }.getOrDefault(Match(Status.UNKNOWN))

    private fun match(records: List<*>, key: RecalledMessageKey): Match {
        var status = Status.MISSING
        for (record in records) {
            if (record == null) continue
            val reader = recordReaders.computeIfAbsent(record.javaClass) { RecalledRecordReader(it) }
            if (reader.unavailable != null) {
                status = Status.UNKNOWN
                continue
            }
            val found = reader.keyOf(record, key.accountUin) ?: continue
            if (sameMessage(found, key)) return Match(Status.PRESENT, found.chatType, records.size)
        }
        return Match(status, returned = records.size)
    }

    private fun sameMessage(found: RecalledMessageKey, key: RecalledMessageKey): Boolean =
        found.peerUid == key.peerUid &&
            found.msgSeq == key.msgSeq &&
            found.accountUin == key.accountUin &&
            (found.chatType == key.chatType || (NtMsgAccess.isOneToOne(found.chatType) && NtMsgAccess.isOneToOne(key.chatType)))
}
