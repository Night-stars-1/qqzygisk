package com.qm.qqzygisk.hook.app.chat

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class RevokeSyncFlowTest {
    private val self = "u_self12345"
    private val other = "u_other1234"

    @Test
    fun `online recall and mixed offline sync preserve all unrelated wire data`() {
        val otherRecall = recall(other, 123456, 42)
        val ownRecall = recall(self, 123456, 43)
        val online = RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, bytes(1, otherRecall), self)!!
        assertEquals(0, online.payload.size)
        val onlineRecall = online.recalls.single()
        assertEquals(RevokePushParser.Kind.GROUP, onlineRecall.kind)
        assertEquals(other, onlineRecall.operatorUid)
        assertEquals("123456", onlineRecall.peerUid)
        assertEquals(listOf(42L), onlineRecall.messageSeqs)
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, bytes(1, ownRecall), self))

        val normal = cat(bytes(2, cat(number(1, 166), number(2, 0))), bytes(3, bytes(2, "hello".toByteArray())))
        fun groupNode(code: Long, vararg messages: ByteArray) =
            cat(fixed32(25), number(3, code), *messages.map { bytes(6, it) }.toTypedArray(), number(17, 9), fixed64(26))
        val syncPrefix = cat(bytes(1, number(1, 101)), bytes(12, byteArrayOf(1, 2, 3)))
        val syncSuffix = cat(bytes(5, number(1, 102)), fixed32(30))
        fun sync(vararg nodes: ByteArray) = cat(syncPrefix, *nodes.map { bytes(3, it) }.toTypedArray(), syncSuffix)
        val outerPrefix = cat(number(1, 77), bytes(9, byteArrayOf(0x80.toByte())), fixed64(22))
        val outerSuffix = cat(bytes(10, byteArrayOf(3, 2, 1)), number(11, 8))
        fun packet(vararg nodes: ByteArray) = cat(outerPrefix, bytes(7, sync(*nodes)), outerSuffix)

        val untouched = groupNode(123456, normal, ownRecall)
        val otherGroup = groupNode(999999, otherRecall)
        val original = packet(untouched, otherGroup, groupNode(123456, normal, otherRecall, ownRecall, otherRecall))
        val filtered = RevokePushParser.filter(RevokePushParser.CMD_INFO_SYNC_PUSH, original, self)!!
        // 节点群号与撤回群号不一致（999999 中的 123456 撤回）不剔除。
        assertArrayEquals(packet(untouched, otherGroup, groupNode(123456, normal, ownRecall)), filtered.payload)
        assertEquals(listOf(other, other), filtered.recalls.map { it.operatorUid })
        assertEquals(listOf(listOf(42L), listOf(42L)), filtered.recalls.map { it.messageSeqs })
        // 在线推送与离线同步的同一条撤回指纹一致，灰条只插一次。
        assertEquals(onlineRecall.fingerprint, filtered.recalls.first().fingerprint)
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_INFO_SYNC_PUSH, filtered.payload, self))
        // 结构损坏的包整包放行。
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_INFO_SYNC_PUSH, original.copyOf(original.size - 1), self))
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_INFO_SYNC_PUSH, cat(original, byteArrayOf(0x80.toByte())), self))
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_INFO_SYNC_PUSH, cat(original, byteArrayOf(0x0b)), self))
    }

    @Test
    fun `offline sync waits for the original before writing a missing tip or marking it retained`() {
        val node = number(3, 123456) + bytes(6, recall(other, 123456, 41)) + bytes(6, recall(other, 123456, 42)) +
            bytes(6, recall(other, 123456, 43))
        val filtered = RevokePushParser.filter(RevokePushParser.CMD_INFO_SYNC_PUSH, bytes(7, bytes(3, node)), self)!!
        val pending = filtered.recalls.map { it.fingerprint to it.messageSeqs.single() }
        val group = NtMsgAccess.CHAT_TYPE_GROUP
        val visible = mutableSetOf(43L)
        val deferred = mutableListOf<Pair<String, Long?>>()
        val tips = mutableListOf<Pair<Long?, RevokeMessageLookup.Status>>()
        val retained = mutableListOf<Long>()
        val handled = mutableListOf<Long?>()
        var sameAccount = true
        fun deliver(batch: List<Pair<String, Long?>>, first: Boolean) = RevokeTip.processCandidate(
            pending = batch,
            chatType = group,
            sameAccount = { sameAccount },
            lookup = { seq ->
                if (seq in visible) RevokeMessageLookup.Match(RevokeMessageLookup.Status.PRESENT, group, 1)
                else RevokeMessageLookup.Match(RevokeMessageLookup.Status.MISSING, returned = 0)
            },
            insert = { _, _, seq, status ->
                tips.add(seq to status)
                RevokeTip.Outcome.ACCEPTED
            },
            mark = { _, seq -> retained.add(seq) },
            handled = { handled.add(it) },
            deferEmpty = if (first) ({ deferred.add(it) }) else null,
        )

        deliver(pending, true)
        assertEquals(listOf(43L), handled)
        assertEquals(listOf(43L), retained)
        assertEquals(listOf(43L to RevokeMessageLookup.Status.PRESENT), tips)
        visible.add(41L)
        sameAccount = false
        assertFalse(deliver(deferred, false))
        assertEquals(listOf(43L), handled)
        sameAccount = true
        deliver(deferred, false)
        assertEquals(listOf(43L, 41L, 42L), handled)
        assertEquals(listOf(43L, 41L), retained)
        assertEquals(
            listOf(
                43L to RevokeMessageLookup.Status.PRESENT,
                41L to RevokeMessageLookup.Status.PRESENT,
                42L to RevokeMessageLookup.Status.MISSING,
            ),
            tips,
        )
    }

    @Test
    fun `roam miss does not consume the same recall on background sync and online replay`() {
        val recall = c2cRecall(fromUid = other, toUid = self, seq = 302)
        val node = bytes(2, other.toByteArray()) + bytes(8, recall)
        val handled = mutableSetOf<Long?>()
        val tips = mutableListOf<Long?>()
        val kept = mutableListOf<Long>()
        var local = false
        fun receive(cmd: String, packet: ByteArray) {
            val push = RevokePushParser.filter(cmd, packet, self)!!.recalls.single()
            RevokeTip.processCandidate(
                pending = RevokeTip.pending(push) { it in handled },
                chatType = push.chatType,
                sameAccount = { true },
                lookup = {
                    if (local) RevokeMessageLookup.Match(RevokeMessageLookup.Status.PRESENT, push.chatType, 1)
                    else RevokeMessageLookup.Match(RevokeMessageLookup.Status.MISSING, returned = 0)
                },
                insert = { _, _, seq, status ->
                    assertEquals(RevokeMessageLookup.Status.PRESENT, status)
                    tips.add(seq)
                    RevokeTip.Outcome.ACCEPTED
                },
                mark = { _, seq -> kept.add(seq) },
                handled = { handled.add(it) },
                onlyIfLocalPresent = cmd in RevokePushParser.ROAM_PULL_COMMANDS,
            )
        }
        receive(RevokePushParser.CMD_SSO_GET_C2C_MSG, bytes(4, other.toByteArray()) + bytes(7, recall))
        assertTrue(tips.isEmpty())
        local = true
        receive(RevokePushParser.CMD_INFO_SYNC_PUSH, bytes(8, bytes(4, node)))
        assertEquals(listOf(302L), tips)
        assertEquals(listOf(302L), kept)
        receive(RevokePushParser.CMD_MSG_PUSH, bytes(1, recall))
        assertEquals(listOf(302L), tips)
        assertEquals(listOf(302L), kept)
    }

    @Test
    fun `failed first tip does not lose the rest of a batch or duplicate them on replay`() {
        val group = NtMsgAccess.CHAT_TYPE_GROUP
        val push = RevokePushParser.RecallPush(RevokePushParser.Kind.GROUP, other, "123456", listOf(41L, 42L), "batch")
        val handled = mutableSetOf<Long?>()
        val retained = mutableListOf<Long>()
        val attempts = mutableListOf<Long?>()
        repeat(2) { pass ->
            RevokeTip.processCandidate(
                pending = RevokeTip.pending(push) { it in handled },
                chatType = group,
                sameAccount = { true },
                lookup = { RevokeMessageLookup.Match(RevokeMessageLookup.Status.PRESENT, group, 1) },
                insert = { _, _, seq, _ ->
                    attempts.add(seq)
                    if (pass == 0 && seq == 41L) RevokeTip.Outcome.FAILED else RevokeTip.Outcome.ACCEPTED
                },
                mark = { _, seq -> retained.add(seq) },
                handled = { handled.add(it) },
            )
        }
        assertEquals(listOf(41L, 42L, 41L), attempts)
        assertEquals(listOf(42L, 41L), retained)
    }

    @Test
    fun `unknown self uid intercepts every recall including own`() {
        val ownRecall = recall(self, 123456, 43)
        val filtered = RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, bytes(1, ownRecall), "")!!
        assertEquals(listOf(43L), filtered.recalls.single().messageSeqs)

        val ownC2c = c2cRecall(fromUid = self, toUid = other, seq = 7)
        val node = cat(bytes(2, other.toByteArray()), bytes(8, ownC2c))
        val sync = bytes(8, bytes(4, node))
        // 私聊节点 peer 是对方，自己撤回的 operator 是自己：即便 uid 未知，也不会被当成该会话的对方撤回。
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_INFO_SYNC_PUSH, sync, ""))
    }

    @Test
    fun `a batch containing only recalls retains its empty node and sync cursors`() {
        val node = number(3, 123456)
        val cursorStart = bytes(1, number(1, 100))
        val cursorEnd = bytes(5, number(1, 200))
        fun packet(node: ByteArray) = bytes(7, cat(cursorStart, bytes(3, node), cursorEnd))
        val filtered = RevokePushParser.filter(
            RevokePushParser.CMD_INFO_SYNC_PUSH,
            packet(cat(node, bytes(6, recall(other, 123456, 12)))),
            self,
        )!!
        assertArrayEquals(packet(node), filtered.payload)
        assertEquals(listOf(12L), filtered.recalls.single().messageSeqs)
    }

    @Test
    fun `offline InfoSyncPush filters peer C2C recalls and keeps own recalls`() {
        val peerC2c = c2cRecall(fromUid = other, toUid = self, seq = 501)
        val ownC2c = c2cRecall(fromUid = self, toUid = other, seq = 502)
        val normal = cat(bytes(2, cat(number(1, 166), number(2, 0))), bytes(3, bytes(2, "hi".toByteArray())))
        fun node(peer: String, vararg messages: ByteArray) =
            cat(bytes(2, peer.toByteArray()), fixed32(25), *messages.map { bytes(8, it) }.toTypedArray())
        val mismatched = node("u_another99", peerC2c)
        fun packet(vararg nodes: ByteArray) =
            bytes(8, cat(bytes(3, number(1, 300)), *nodes.map { bytes(4, it) }.toTypedArray(), bytes(5, number(1, 301))))

        val original = packet(mismatched, node(other, normal, peerC2c, ownC2c))
        val filtered = RevokePushParser.filter(RevokePushParser.CMD_INFO_SYNC_PUSH, original, self)!!
        assertArrayEquals(packet(mismatched, node(other, normal, ownC2c)), filtered.payload)
        val recall = filtered.recalls.single()
        assertEquals(RevokePushParser.Kind.C2C, recall.kind)
        assertEquals(NtMsgAccess.CHAT_TYPE_C2C, recall.chatType)
        assertEquals(other, recall.operatorUid)
        assertEquals(other, recall.peerUid)
        assertEquals(listOf(501L), recall.messageSeqs)
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_INFO_SYNC_PUSH, filtered.payload, self))
    }

    @Test
    fun `InfoSyncPush filters group subtree alongside C2C subtree and isolates a corrupt subtree`() {
        val groupRecall = recall(other, 654321, 901)
        val groupOwnRecall = recall(self, 654321, 902)
        // 群撤回体缺 group_code 时用 GroupNode.3 的群号。
        val noGroupCodeInfo = cat(bytes(1, other.toByteArray()), bytes(3, number(1, 903)))
        val groupRecallUsingContainerCode = cat(
            bytes(2, cat(number(1, 732), number(2, 17))),
            bytes(3, bytes(2, cat(ByteArray(7), number(1, 7), bytes(11, noGroupCodeInfo)))),
        )
        val normal = cat(bytes(2, cat(number(1, 82), number(2, 0))), bytes(3, bytes(2, "hi".toByteArray())))
        fun groupNode(code: Long, vararg msgs: ByteArray) =
            cat(number(3, code), *msgs.map { bytes(6, it) }.toTypedArray(), number(9, 1))
        val groupSyncOriginal = bytes(7, cat(
            bytes(1, number(1, 11)),
            bytes(3, groupNode(654321, normal, groupRecall, groupOwnRecall, groupRecallUsingContainerCode)),
            bytes(3, groupNode(999999, groupRecall)),
        ))
        val groupSyncExpected = bytes(7, cat(
            bytes(1, number(1, 11)),
            bytes(3, groupNode(654321, normal, groupOwnRecall)),
            bytes(3, groupNode(999999, groupRecall)),
        ))
        val peerC2c = c2cRecall(fromUid = other, toUid = self, seq = 904)
        val c2cSyncOriginal = bytes(8, bytes(4, cat(bytes(2, other.toByteArray()), bytes(8, normal), bytes(8, peerC2c))))
        val c2cSyncExpected = bytes(8, bytes(4, cat(bytes(2, other.toByteArray()), bytes(8, normal))))

        val filtered = RevokePushParser.filter(
            RevokePushParser.CMD_INFO_SYNC_PUSH,
            cat(number(1, 5), groupSyncOriginal, c2cSyncOriginal),
            self,
        )!!
        assertArrayEquals(cat(number(1, 5), groupSyncExpected, c2cSyncExpected), filtered.payload)
        assertEquals(listOf(901L, 903L, 904L), filtered.recalls.flatMap { it.messageSeqs })
        assertEquals("654321", filtered.recalls[1].peerUid)

        // 群子树内第二个节点截断：整棵群子树原样保留，不泄漏孤立提示；私聊子树照常过滤。
        val corruptGroupSync = bytes(7, cat(bytes(3, groupNode(654321, groupRecall)), byteArrayOf(0x1a, 0x7f)))
        val isolated = RevokePushParser.filter(
            RevokePushParser.CMD_INFO_SYNC_PUSH,
            cat(corruptGroupSync, c2cSyncOriginal),
            self,
        )!!
        assertArrayEquals(cat(corruptGroupSync, c2cSyncExpected), isolated.payload)
        assertEquals(listOf(904L), isolated.recalls.flatMap { it.messageSeqs })
    }

    @Test
    fun `GroupMsgPush and C2cMsgPush filter offline recalls including empty temp-chat peer_uid`() {
        val groupRecall = recall(other, 333444, 111)
        val normal = cat(bytes(2, cat(number(1, 82), number(2, 0))), bytes(3, bytes(2, "ok".toByteArray())))
        val groupPush = bytes(3, cat(number(3, 333444), bytes(6, normal), bytes(6, groupRecall)))
        val filteredGroup = RevokePushParser.filter(RevokePushParser.CMD_GROUP_MSG_PUSH, groupPush, self)!!
        assertArrayEquals(bytes(3, cat(number(3, 333444), bytes(6, normal))), filteredGroup.payload)
        assertEquals(listOf(111L), filteredGroup.recalls.single().messageSeqs)

        val peerC2c = c2cRecall(fromUid = other, toUid = self, seq = 222)
        val ownC2c = c2cRecall(fromUid = self, toUid = other, seq = 223)
        val c2cPush = bytes(3, cat(bytes(2, "987654".toByteArray()), bytes(4, other.toByteArray()), bytes(7, normal), bytes(7, peerC2c), bytes(7, ownC2c)))
        val c2cExpected = bytes(3, cat(bytes(2, "987654".toByteArray()), bytes(4, other.toByteArray()), bytes(7, normal), bytes(7, ownC2c)))
        val filteredC2c = RevokePushParser.filter(RevokePushParser.CMD_C2C_MSG_PUSH, c2cPush, self)!!
        assertArrayEquals(c2cExpected, filteredC2c.payload)
        assertEquals(listOf(222L), filteredC2c.recalls.single().messageSeqs)

        // 临时会话 peer_uid 为空串时视为节点没有会话身份，不阻断过滤。
        val tempC2cPush = bytes(3, cat(bytes(4, ByteArray(0)), bytes(7, normal), bytes(7, peerC2c)))
        val filteredTemp = RevokePushParser.filter(RevokePushParser.CMD_C2C_MSG_PUSH, tempC2cPush, self)!!
        assertArrayEquals(bytes(3, cat(bytes(4, ByteArray(0)), bytes(7, normal))), filteredTemp.payload)
        assertEquals(listOf(222L), filteredTemp.recalls.single().messageSeqs)
    }

    @Test
    fun `SSO sync and roam reply commands filter peer recalls on all verified container paths`() {
        val normal = cat(bytes(2, cat(number(1, 166), number(2, 0))), bytes(3, bytes(2, "msg".toByteArray())))
        val groupRecall = recall(other, 555666, 301)
        val peerC2c = c2cRecall(fromUid = other, toUid = self, seq = 302)
        fun check(cmd: String, original: ByteArray, expected: ByteArray): List<Long> {
            val filtered = RevokePushParser.filter(cmd, original, self)!!
            assertArrayEquals(cmd, expected, filtered.payload)
            return filtered.recalls.flatMap { it.messageSeqs }
        }

        check(
            RevokePushParser.CMD_SSO_SYNC_PUSH_NOTIFY_MSG,
            bytes(4, cat(bytes(2, other.toByteArray()), bytes(8, normal), bytes(8, peerC2c))),
            bytes(4, cat(bytes(2, other.toByteArray()), bytes(8, normal))),
        )
        check(
            RevokePushParser.CMD_SSO_GET_GROUP_MSG,
            bytes(3, cat(number(3, 555666), bytes(6, normal), bytes(6, groupRecall))),
            bytes(3, cat(number(3, 555666), bytes(6, normal))),
        )
        check(
            RevokePushParser.CMD_SSO_GET_GROUP_SYS_MSG,
            cat(number(3, 555666), bytes(6, normal), bytes(6, groupRecall)),
            cat(number(3, 555666), bytes(6, normal)),
        )
        check(
            RevokePushParser.CMD_SSO_GET_GROUP_MSG_BY_SEQS,
            cat(number(1, 0), bytes(4, normal), bytes(4, groupRecall)),
            cat(number(1, 0), bytes(4, normal)),
        )
        check(
            RevokePushParser.CMD_SSO_GET_C2C_MSG,
            cat(bytes(4, other.toByteArray()), bytes(7, normal), bytes(7, peerC2c)),
            cat(bytes(4, other.toByteArray()), bytes(7, normal)),
        )
        val roamSeqs = check(
            RevokePushParser.CMD_SSO_GET_ROAM_MSG,
            cat(number(1, 0), bytes(7, normal), bytes(7, peerC2c), bytes(7, groupRecall)),
            cat(number(1, 0), bytes(7, normal)),
        )
        assertEquals(listOf(302L, 301L), roamSeqs)
        assertNull(RevokePushParser.filter("unrelated.cmd", bytes(7, peerC2c), self))
    }

    @Test
    fun `recognizes C2C 528-139, strict Group 732-16, unwrapped 732-17 and operator-less group recalls`() {
        val c2c139 = cat(
            bytes(2, cat(number(1, 528), number(2, 139))),
            bytes(3, bytes(2, bytes(1, cat(bytes(1, other.toByteArray()), bytes(2, self.toByteArray()), number(20, 401))))),
        )
        val parsed139 = single(bytes(1, c2c139))
        assertEquals(RevokePushParser.Kind.C2C, parsed139.kind)
        assertEquals(listOf(401L), parsed139.messageSeqs)

        val recallBlock = cat(bytes(1, other.toByteArray()), bytes(3, number(1, 402)))
        fun group16(content: ByteArray) =
            bytes(1, cat(bytes(2, cat(number(1, 732), number(2, 16))), bytes(3, bytes(2, content))))
        val parsed16 = single(group16(cat(ByteArray(7), number(1, 7), number(4, 777888), bytes(11, recallBlock))))
        assertEquals(RevokePushParser.Kind.GROUP, parsed16.kind)
        assertEquals("777888", parsed16.peerUid)
        assertEquals(listOf(402L), parsed16.messageSeqs)
        // 732/16 缺 7 字节前缀、op_type 不是 7、缺 msg_recall 一律不是撤回。
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, group16(cat(number(1, 7), number(4, 777888), bytes(11, recallBlock))), self))
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, group16(cat(ByteArray(7), number(1, 1), number(4, 777888), bytes(11, recallBlock))), self))
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, group16(cat(ByteArray(7), number(1, 7), number(4, 777888))), self))

        // 732/17 无前缀形态；op_type 不是 7 时拒绝。
        val unwrapped = cat(
            bytes(2, cat(number(1, 732), number(2, 17))),
            bytes(3, bytes(2, cat(number(1, 7), number(4, 234567), bytes(11, cat(bytes(1, other.toByteArray()), bytes(3, number(1, 88))))))),
        )
        assertEquals(listOf(88L), single(bytes(1, unwrapped)).messageSeqs)
        val nonRecall = cat(
            bytes(2, cat(number(1, 732), number(2, 17))),
            bytes(3, bytes(2, cat(number(1, 3), number(4, 234567), bytes(11, recallBlock)))),
        )
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, bytes(1, nonRecall), self))

        // 机器人或系统撤回没有 u_ 操作者，但有 op_type=7、msg_recall 与正的 msg_seq：按对方撤回拦截。
        val bot = cat(
            bytes(2, cat(number(1, 732), number(2, 17))),
            bytes(3, bytes(2, cat(ByteArray(7), number(1, 7), number(4, 777888), bytes(11, bytes(3, number(1, 403)))))),
        )
        val parsedBot = single(bytes(1, bot))
        assertEquals("", parsedBot.operatorUid)
        assertEquals(listOf(403L), parsedBot.messageSeqs)
    }

    @Test
    fun `C2C recall links only seqs that repeat the first entry direction`() {
        val infos = bytes(1, cat(bytes(1, other.toByteArray()), bytes(2, self.toByteArray()), number(3, 77), number(4, 99001), number(20, 70101))) +
            bytes(1, cat(bytes(1, other.toByteArray()), bytes(2, self.toByteArray()), number(20, 70102))) +
            bytes(1, cat(bytes(1, other.toByteArray()), bytes(2, self.toByteArray()), number(20, 70101))) +
            bytes(1, cat(bytes(1, "u_different_peer".toByteArray()), bytes(2, self.toByteArray()), number(20, 88888)))
        val message = cat(bytes(2, cat(number(1, 528), number(2, 138))), bytes(3, bytes(2, infos)))
        val recall = single(bytes(1, message))
        assertEquals(other, recall.peerUid)
        assertEquals(listOf(70101L, 70102L), recall.messageSeqs)

        // client_seq(3) 与 msg_uid(4) 不是 msg_seq，不能当跳转目标。
        val noSeq = cat(
            bytes(2, cat(number(1, 528), number(2, 138))),
            bytes(3, bytes(2, bytes(1, cat(bytes(1, other.toByteArray()), bytes(2, self.toByteArray()), number(3, 123), number(4, 456))))),
        )
        assertTrue(single(bytes(1, noSeq)).messageSeqs.isEmpty())
    }

    @Test
    fun `MsgPush keeps the ACK envelope so the kernel still acknowledges the push`() {
        val groupRecall = recall(other, 123456, 808)
        val ackData = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val withAck = cat(bytes(1, groupRecall), number(2, 99), number(3, 1), bytes(4, ackData), number(5, 1), bytes(7, byteArrayOf(0x0a, 0x01, 0x02)))
        val filtered = RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, withAck, self)!!
        assertArrayEquals(cat(number(2, 99), number(3, 1), bytes(4, ackData)), filtered.payload)
        assertNull(RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, filtered.payload, self))
        // 同一撤回在离线同步里再出现，指纹一致。
        val offline = RevokePushParser.filter(
            RevokePushParser.CMD_INFO_SYNC_PUSH,
            bytes(7, bytes(3, cat(number(3, 123456), bytes(6, groupRecall)))),
            self,
        )!!.recalls.single()
        assertEquals(filtered.recalls.single().fingerprint, offline.fingerprint)

        // 不需要回执时剔除为空包。
        assertEquals(0, RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, cat(bytes(1, groupRecall), number(3, 0), bytes(4, ackData)), self)!!.payload.size)
        assertEquals(0, RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, cat(bytes(1, groupRecall), number(3, 1)), self)!!.payload.size)
    }

    private fun single(msgPush: ByteArray): RevokePushParser.RecallPush =
        RevokePushParser.filter(RevokePushParser.CMD_MSG_PUSH, msgPush, self)!!.recalls.single()

    private fun c2cRecall(fromUid: String, toUid: String, seq: Long): ByteArray {
        val info = cat(bytes(1, fromUid.toByteArray()), bytes(2, toUid.toByteArray()), number(20, seq))
        return cat(bytes(2, cat(number(1, 528), number(2, 138))), bytes(3, bytes(2, bytes(1, info))))
    }

    private fun recall(operator: String, group: Long, seq: Long): ByteArray {
        val info = cat(bytes(1, operator.toByteArray()), bytes(3, number(1, seq)))
        val payload = cat(ByteArray(7), number(1, 7), number(4, group), bytes(11, info))
        return cat(bytes(2, cat(number(1, 732), number(2, 17))), bytes(3, bytes(2, payload)))
    }

    private fun varint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var n = value
        while (n >= 128) {
            out.write(((n and 127) or 128).toInt())
            n = n ushr 7
        }
        out.write(n.toInt())
        return out.toByteArray()
    }

    private fun number(field: Int, value: Long) = cat(varint((field * 8).toLong()), varint(value))
    private fun bytes(field: Int, value: ByteArray) = cat(varint((field * 8 + 2).toLong()), varint(value.size.toLong()), value)
    private fun fixed32(field: Int) = cat(varint((field * 8 + 5).toLong()), byteArrayOf(1, 2, 3, 4))
    private fun fixed64(field: Int) = cat(varint((field * 8 + 1).toLong()), byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
    private fun cat(vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
        parts.forEach { out.write(it) }
    }.toByteArray()
}
