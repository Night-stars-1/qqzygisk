package com.qm.qqzygisk.hook.app.hooker

import com.qm.qqzygisk.hook.app.chat.NtMsgAccess
import com.qm.qqzygisk.hook.app.chat.RevokeMessageLookup
import com.qm.qqzygisk.hook.app.chat.RevokePushParser
import com.qm.qqzygisk.hook.app.chat.RevokeTip
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 防撤回可靠性回归：
 * - 反射缓存查询不存在的字段/方法时不触发 ConcurrentHashMap 空值 NPE；
 * - 已知本机 uid 时只放行本人撤回，机器人等无操作者的撤回照常拦截；
 * - 灰条按记录跳过已标记的撤回，漫游拉取只为本机存在的原消息插提示。
 */
class AntiRevokeReliabilityTest {
    private class SampleTarget {
        @Suppress("unused")
        val existingField: String = "ok"

        @Suppress("unused")
        fun existingMethod(): String = "ok"
    }

    @Test
    fun `NtMsgAccess reflection cache safely caches missing fields and methods without NPE`() {
        val target = SampleTarget()
        assertNull(NtMsgAccess.findField(SampleTarget::class.java, "nonExistentField"))
        assertNull(NtMsgAccess.findField(SampleTarget::class.java, "nonExistentField"))
        assertNull(NtMsgAccess.findNoArgMethod(SampleTarget::class.java, "nonExistentMethod"))
        assertNull(NtMsgAccess.findNoArgMethod(SampleTarget::class.java, "nonExistentMethod"))
        assertEquals("ok", NtMsgAccess.read(target, "nonExistentGetter", "existingField"))
        assertEquals("ok", NtMsgAccess.invokeNoArg(target, "existingMethod"))
        assertNull(NtMsgAccess.invokeNoArg(target, "nonExistentMethod"))
    }

    @Test
    fun `known self uid passes only own recalls while operator-less recalls stay intercepted`() {
        val self = "u_self12345"
        val peer = RevokePushParser.RecallPush(RevokePushParser.Kind.GROUP, "u_other1234", "123456", listOf(10L), "fp")
        assertTrue(RevokePushParser.isPeerRecall(peer, self))
        assertFalse(RevokePushParser.isPeerRecall(peer.copy(operatorUid = self), self))
        assertTrue(RevokePushParser.isPeerRecall(peer.copy(operatorUid = ""), self))
        // 本机 uid 未知时宁可多拦，自己的撤回也按对方撤回处理。
        assertTrue(RevokePushParser.isPeerRecall(peer.copy(operatorUid = self), ""))
    }

    @Test
    fun `RevokeTip processCandidate skips already-recorded recalls and honors onlyIfLocalPresent for roam pulls`() {
        val pending = listOf("fp:1" to 1L as Long?, "fp:2" to 2L as Long?, "fp:3" to 3L as Long?)
        val lookedUp = mutableListOf<Long?>()
        val inserted = mutableListOf<Long?>()
        val marked = mutableListOf<Long>()
        val handled = mutableListOf<Long?>()

        val resolved = RevokeTip.processCandidate(
            pending = pending,
            chatType = NtMsgAccess.CHAT_TYPE_GROUP,
            sameAccount = { true },
            lookup = { seq ->
                lookedUp.add(seq)
                when (seq) {
                    2L -> RevokeMessageLookup.Match(RevokeMessageLookup.Status.MISSING)
                    3L -> RevokeMessageLookup.Match(RevokeMessageLookup.Status.PRESENT, NtMsgAccess.CHAT_TYPE_GROUP)
                    else -> RevokeMessageLookup.Match(RevokeMessageLookup.Status.UNKNOWN)
                }
            },
            insert = { _, _, seq, _ ->
                inserted.add(seq)
                RevokeTip.Outcome.ACCEPTED
            },
            mark = { _, seq -> marked.add(seq) },
            handled = { handled.add(it) },
            alreadyRecorded = { seq -> seq == 1L },
            onlyIfLocalPresent = true,
        )

        assertTrue(resolved)
        // seq=1 已记录 -> 不查询不插入；seq=2 本机不存在 -> 漫游拉取不插；seq=3 本机存在 -> 插灰条并记标记
        assertEquals(listOf<Long?>(2L, 3L), lookedUp)
        assertEquals(listOf<Long?>(3L), inserted)
        assertEquals(listOf(3L), marked)
        // 已处理过的撤回进入跨重启去重；漫游中跳过的 seq=2 不进，以后真正撤回时仍能提示。
        assertEquals(listOf<Long?>(1L, 3L), handled)
    }

    @Test
    fun `recall from a group temp chat lands its tip and mark in the temp chat`() {
        val inserted = mutableListOf<Pair<Int, Long?>>()
        val marked = mutableListOf<Pair<Int, Long>>()
        val resolved = RevokeTip.processCandidate(
            pending = listOf("fp:474" to 474L as Long?),
            // 私聊撤回通知按好友私聊处理，原消息实际在群临时会话（chatType 100）。
            chatType = NtMsgAccess.CHAT_TYPE_C2C,
            sameAccount = { true },
            lookup = { RevokeMessageLookup.Match(RevokeMessageLookup.Status.PRESENT, NtMsgAccess.CHAT_TYPE_TEMP_C2C_FROM_GROUP, 1) },
            insert = { _, chat, seq, status ->
                assertEquals(RevokeMessageLookup.Status.PRESENT, status)
                inserted.add(chat to seq)
                RevokeTip.Outcome.ACCEPTED
            },
            mark = { chat, seq -> marked.add(chat to seq) },
        )
        assertTrue(resolved)
        assertEquals(listOf<Pair<Int, Long?>>(NtMsgAccess.CHAT_TYPE_TEMP_C2C_FROM_GROUP to 474L), inserted)
        assertEquals(listOf(NtMsgAccess.CHAT_TYPE_TEMP_C2C_FROM_GROUP to 474L), marked)

        // 找不到原消息时提示仍落在撤回通知的会话类型上。
        val fallback = mutableListOf<Int>()
        RevokeTip.processCandidate(
            pending = listOf("fp:475" to 475L as Long?),
            chatType = NtMsgAccess.CHAT_TYPE_C2C,
            sameAccount = { true },
            lookup = { RevokeMessageLookup.Match(RevokeMessageLookup.Status.MISSING, returned = 0) },
            insert = { _, chat, _, _ ->
                fallback.add(chat)
                RevokeTip.Outcome.ACCEPTED
            },
            mark = { _, _ -> error("未确认原消息不能记标记") },
        )
        assertEquals(listOf(NtMsgAccess.CHAT_TYPE_C2C), fallback)
    }
}
