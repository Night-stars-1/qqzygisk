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
        val online = RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, bytes(1, otherRecall), self)!!
        assertEquals(RevokePushParser.Kind.GROUP, online.kind)
        assertEquals(other, online.operatorUid)
        assertEquals(listOf(42L), online.messageSeqs)

        val normal = cat(bytes(2, cat(number(1, 166), number(2, 0))), bytes(3, bytes(2, "hello".toByteArray())))
        val bodyPrefix = cat(bytes(2, "123456".toByteArray()), fixed32(25), bytes(19, byteArrayOf(0x80.toByte())))
        val bodySuffix = cat(number(17, 9), fixed64(26))
        fun body(vararg messages: ByteArray) = cat(bodyPrefix, *messages.map { bytes(8, it) }.toTypedArray(), bodySuffix)
        val untouchedBody = body(normal, ownRecall)
        val mixedBody = body(normal, otherRecall, ownRecall, otherRecall)
        val expectedBody = body(normal, ownRecall)
        val privateBody = cat(bytes(2, other.toByteArray()), bytes(8, otherRecall))
        val mismatchedBody = cat(bytes(2, "999999".toByteArray()), bytes(8, otherRecall))
        val syncPrefix = cat(bytes(3, number(1, 101)), bytes(12, byteArrayOf(1, 2, 3)))
        val syncSuffix = cat(bytes(5, number(1, 102)), fixed32(30))
        fun sync(body: ByteArray) = cat(syncPrefix, bytes(4, untouchedBody), bytes(4, privateBody), bytes(4, mismatchedBody), bytes(4, body), syncSuffix)
        val outerPrefix = cat(number(1, 77), bytes(7, byteArrayOf(0x80.toByte())), fixed64(22))
        val outerSuffix = cat(bytes(9, byteArrayOf(3, 2, 1)), number(10, 8))
        fun packet(body: ByteArray) = cat(outerPrefix, bytes(8, sync(body)), outerSuffix)
        val original = packet(mixedBody)
        val filtered = RevokePushParser.filterInfoSync(original, self)!!
        assertArrayEquals(packet(expectedBody), filtered.payload)
        assertEquals(2, filtered.recalls.size)
        assertEquals(listOf(other, other), filtered.recalls.map { it.operatorUid })
        assertEquals(listOf(listOf(42L), listOf(42L)), filtered.recalls.map { it.messageSeqs })
        assertEquals(listOf("123456"), filtered.recalls.first().peerCandidates)
        assertEquals(online.fingerprint, filtered.recalls.first().fingerprint)
        assertNull(RevokePushParser.filterInfoSync(filtered.payload, self))
        assertNull(RevokePushParser.filterInfoSync(original, ""))
        assertNull(RevokePushParser.filterInfoSync(original, "unknown"))
        assertNull(RevokePushParser.filterInfoSync(original.copyOf(original.size - 1), self))
        assertNull(RevokePushParser.filterInfoSync(cat(original, byteArrayOf(0x80.toByte())), self))
        assertNull(RevokePushParser.filterInfoSync(cat(original, byteArrayOf(0x0b)), self))
    }

    @Test
    fun `a batch containing only recalls retains its empty body and sync cursors`() {
        val bodyPrefix = bytes(2, "123456".toByteArray())
        val cursorStart = bytes(3, number(1, 100))
        val cursorEnd = bytes(5, number(1, 200))
        fun packet(body: ByteArray) = bytes(8, cat(cursorStart, bytes(4, body), cursorEnd))
        val filtered = RevokePushParser.filterInfoSync(
            packet(cat(bodyPrefix, bytes(8, recall(other, 123456, 12)))), self,
        )!!
        assertArrayEquals(packet(bodyPrefix), filtered.payload)
        assertEquals(listOf(12L), filtered.recalls.single().messageSeqs)
        assertNull(RevokePushParser.filterInfoSync(filtered.payload, self))
    }

    @Test
    fun `offline InfoSyncPush filters peer C2C recalls and works with packet selfUid fallback`() {
        val peerC2c = c2cRecall(fromUid = other, toUid = self, seq = 501, routingToUid = self)
        val ownC2c = c2cRecall(fromUid = self, toUid = other, seq = 502, routingToUid = self)
        val normal = cat(bytes(2, cat(number(1, 166), number(2, 0))), bytes(3, bytes(2, "hi".toByteArray())))
        val bodyPrefix = cat(bytes(2, other.toByteArray()), fixed32(25))
        fun c2cBody(vararg messages: ByteArray) = cat(bodyPrefix, *messages.map { bytes(8, it) }.toTypedArray())
        val mismatchedC2cBody = cat(bytes(2, "u_another99".toByteArray()), bytes(8, peerC2c))
        val syncPrefix = bytes(3, number(1, 300))
        val syncSuffix = bytes(5, number(1, 301))
        fun packet(body: ByteArray) = bytes(8, cat(syncPrefix, bytes(4, mismatchedC2cBody), bytes(4, body), syncSuffix))

        val original = packet(c2cBody(normal, peerC2c, ownC2c))
        val expected = packet(c2cBody(normal, ownC2c))

        // 正常运行期（带 runtime selfUid）过滤对方私聊离线撤回，保留自己撤回与普通消息
        val filtered = RevokePushParser.filterInfoSync(original, self)!!
        assertArrayEquals(expected, filtered.payload)
        assertEquals(1, filtered.recalls.size)
        val recall = filtered.recalls.single()
        assertEquals(RevokePushParser.Kind.C2C, recall.kind)
        assertEquals(NtMsgAccess.CHAT_TYPE_C2C, recall.chatType)
        assertEquals(other, recall.operatorUid)
        assertEquals(listOf(other), recall.peerCandidates)
        assertEquals(listOf(501L), recall.messageSeqs)

        // 冷启动初期 runtime selfUid 为空时，也能借助包内 routing_head.to_uid 精准拦截对方撤回并放行自己撤回
        val filteredWithoutRuntimeSelf = RevokePushParser.filterInfoSync(original, "")!!
        assertArrayEquals(expected, filteredWithoutRuntimeSelf.payload)
        assertEquals(listOf(501L), filteredWithoutRuntimeSelf.recalls.single().messageSeqs)

        // 过滤后的载荷不再重复命中
        assertNull(RevokePushParser.filterInfoSync(filtered.payload, self))
    }

    @Test
    fun `unwrapped group recall payload without 7-byte prefix is recognized while non-recall op is rejected`() {
        val info = cat(bytes(1, other.toByteArray()), bytes(3, number(1, 88)))
        val unwrappedBody = cat(number(1, 7), number(4, 234567), bytes(11, info))
        val unwrappedMsg = cat(
            bytes(1, bytes(6, self.toByteArray())),
            bytes(2, cat(number(1, 732), number(2, 17))),
            bytes(3, bytes(2, unwrappedBody)),
        )
        val online = RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, bytes(1, unwrappedMsg), self)!!
        assertEquals(RevokePushParser.Kind.GROUP, online.kind)
        assertEquals(other, online.operatorUid)
        assertEquals("234567", online.peerCandidates.first())
        assertEquals(listOf(88L), online.messageSeqs)
        assertEquals(self, online.packetSelfUid)

        // 离线 InfoSyncPush 中的无前缀群撤回同样能被识别与过滤
        val syncPacket = bytes(8, bytes(4, cat(bytes(2, "234567".toByteArray()), bytes(8, unwrappedMsg))))
        val filtered = RevokePushParser.filterInfoSync(syncPacket, "")!!
        assertEquals(listOf(88L), filtered.recalls.single().messageSeqs)

        // op_type != 7 的 732/17 非撤回通知必须拒绝
        val nonRecallBody = cat(number(1, 3), number(4, 234567), bytes(11, info))
        val nonRecallMsg = cat(
            bytes(2, cat(number(1, 732), number(2, 17))),
            bytes(3, bytes(2, nonRecallBody)),
        )
        assertNull(RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, bytes(1, nonRecallMsg), self))
    }

    @Test
    fun `printable ASCII nested protobuf submessage is never shadowed as plain string`() {
        // 构造一个字段字节全部落入可打印 ASCII（32..126）区间的合法嵌套子消息：
        // routing_head 含 field 6 = "u_self12345" -> tag=0x32('2'), len=11? 改为 32 字节长使 tag/len/内容全为可打印 ASCII
        val asciiPadUid = "u_self_printable_uid_01234567890" // 32 bytes (0x20 = ' ')
        val routingPayload = bytes(6, asciiPadUid.toByteArray()) // [0x32, 0x20, ...ASCII...] -> 100% printable ASCII!
        assertTrue(
            "precondition: routing bytes must all be printable ASCII",
            routingPayload.all { it.toInt() in 32..126 },
        )

        val peerUid = "u_peer_printable_uid_01234567890" // 32 bytes (0x20 = ' ')
        // MsgInfo: field 1 (0x0a) 非可打印，但 routing_head 全为可打印 ASCII；同时测试 RoutingHead.group (field 8 = 0x42)
        // Group { group_code = 48 } -> [0x08, 0x30]；为了构造 100% 可打印 ASCII 子消息，
        // 令外层 routingPayload 为全可打印 ASCII 并验证 routing.string(6) 被准确提取为 packetSelfUid。
        val msg = cat(
            bytes(1, routingPayload),
            bytes(2, cat(number(1, 528), number(2, 138))),
            bytes(3, bytes(2, bytes(1, cat(bytes(1, peerUid.toByteArray()), bytes(2, asciiPadUid.toByteArray()), number(20, 777))))),
        )
        val parsed = RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, bytes(1, msg), "")!!
        assertEquals(asciiPadUid, parsed.packetSelfUid)
        assertEquals(peerUid, parsed.operatorUid)
        assertEquals(listOf(peerUid), parsed.peerCandidates)
        assertEquals(listOf(777L), parsed.messageSeqs)
    }

    @Test
    fun `WUP 4-byte length prefix unwrap and rewrap preserve framing contract`() {
        val payload = byteArrayOf(0x0a, 0x03, 0x01, 0x02, 0x03)
        val total = payload.size + 4
        val framed = byteArrayOf(
            (total ushr 24).toByte(),
            (total ushr 16).toByte(),
            (total ushr 8).toByte(),
            total.toByte(),
        ) + payload

        val unwrapped = RevokePushParser.unwrapWupBuffer(framed)!!
        assertArrayEquals(payload, unwrapped)

        val shorter = byteArrayOf(0x0a, 0x01, 0x7f)
        val rewrapped = RevokePushParser.rewrapWupBuffer(framed, shorter)
        assertEquals(shorter.size + 4, rewrapped.size)
        assertEquals(shorter.size + 4, rewrapped[3].toInt() and 0xff)
        assertArrayEquals(shorter, rewrapped.copyOfRange(4, rewrapped.size))

        // 无长度前缀的裸载荷 unwrap 与 rewrap 均保持裸载荷形态
        assertArrayEquals(payload, RevokePushParser.unwrapWupBuffer(payload))
        assertArrayEquals(shorter, RevokePushParser.rewrapWupBuffer(payload, shorter))
        assertNull(RevokePushParser.unwrapWupBuffer(null))
        assertNull(RevokePushParser.unwrapWupBuffer(ByteArray(0)))
    }

    @Test
    fun `InfoSyncPush filters Group FirstView subtree 7-3-6 alongside C2C 8-4-8 and isolates corrupt subtrees`() {
        val groupRecall = recall(other, 654321, 901)
        val groupOwnRecall = recall(self, 654321, 902)
        // 群撤回体省略 group_code 时应回退使用外层 GroupNode.3 的群号
        val noGroupCodeInfo = cat(bytes(1, other.toByteArray()), bytes(3, number(1, 903)))
        val groupRecallUsingContainerCode = cat(
            bytes(2, cat(number(1, 732), number(2, 17))),
            bytes(3, bytes(2, cat(ByteArray(7), number(1, 7), bytes(11, noGroupCodeInfo)))),
        )
        val normal = cat(bytes(2, cat(number(1, 82), number(2, 0))), bytes(3, bytes(2, "hi".toByteArray())))
        fun groupNode(code: Long, vararg msgs: ByteArray) =
            cat(number(3, code), *msgs.map { bytes(6, it) }.toTypedArray(), number(9, 1))
        val groupSyncOriginal = bytes(
            7,
            cat(
                bytes(1, number(1, 11)),
                bytes(3, groupNode(654321, normal, groupRecall, groupOwnRecall, groupRecallUsingContainerCode)),
                bytes(3, groupNode(999999, groupRecall)),
            ),
        )
        val groupSyncExpected = bytes(
            7,
            cat(
                bytes(1, number(1, 11)),
                bytes(3, groupNode(654321, normal, groupOwnRecall)),
                bytes(3, groupNode(999999, groupRecall)),
            ),
        )

        val peerC2c = c2cRecall(fromUid = other, toUid = self, seq = 904, routingToUid = self)
        val c2cSyncOriginal = bytes(8, bytes(4, cat(bytes(2, other.toByteArray()), bytes(8, normal), bytes(8, peerC2c))))
        val c2cSyncExpected = bytes(8, bytes(4, cat(bytes(2, other.toByteArray()), bytes(8, normal))))

        val combined = cat(number(1, 5), groupSyncOriginal, c2cSyncOriginal)
        val expected = cat(number(1, 5), groupSyncExpected, c2cSyncExpected)
        val filtered = RevokePushParser.filterInfoSync(combined, self)!!
        assertArrayEquals(expected, filtered.payload)
        assertEquals(3, filtered.recalls.size)
        assertEquals(listOf(901L, 903L, 904L), filtered.recalls.flatMap { it.messageSeqs })
        assertEquals("654321", filtered.recalls[1].peerCandidates.single())
        assertNull(RevokePushParser.filterInfoSync(filtered.payload, self))

        // 若 field 7 中第一个节点合法、第二个节点截断损坏，整个 field 7 必须回滚且不向 recalls 泄漏孤立提示
        val partiallyCorruptField7 = bytes(
            7,
            cat(bytes(3, groupNode(654321, groupRecall)), byteArrayOf(0x1a, 0x7f)),
        )
        val isolated = RevokePushParser.filterInfoSync(cat(partiallyCorruptField7, c2cSyncOriginal), self)!!
        assertArrayEquals(cat(partiallyCorruptField7, c2cSyncExpected), isolated.payload)
        assertEquals(listOf(904L), isolated.recalls.flatMap { it.messageSeqs })
    }

    @Test
    fun `GroupMsgPush and C2cMsgPush filter offline recalls including empty temp-chat peer_uid`() {
        val groupRecall = recall(other, 333444, 111)
        val normal = cat(bytes(2, cat(number(1, 82), number(2, 0))), bytes(3, bytes(2, "ok".toByteArray())))
        val groupPush = bytes(3, cat(number(3, 333444), bytes(6, normal), bytes(6, groupRecall)))
        val groupExpected = bytes(3, cat(number(3, 333444), bytes(6, normal)))
        val filteredGroup = RevokePushParser.filterSyncBatch(RevokePushParser.CMD_GROUP_MSG_PUSH, groupPush, self)!!
        assertArrayEquals(groupExpected, filteredGroup.payload)
        assertEquals(listOf(111L), filteredGroup.recalls.single().messageSeqs)

        val peerC2c = c2cRecall(fromUid = other, toUid = self, seq = 222, routingToUid = self)
        val ownC2c = c2cRecall(fromUid = self, toUid = other, seq = 223, routingToUid = self)
        // 标准 C2cMsgPush：peer_uid 在 field 4，msgs 在 field 7
        val c2cPush = bytes(3, cat(bytes(2, "987654".toByteArray()), bytes(4, other.toByteArray()), bytes(7, normal), bytes(7, peerC2c), bytes(7, ownC2c)))
        val c2cExpected = bytes(3, cat(bytes(2, "987654".toByteArray()), bytes(4, other.toByteArray()), bytes(7, normal), bytes(7, ownC2c)))
        val filteredC2c = RevokePushParser.filterSyncBatch(RevokePushParser.CMD_C2C_MSG_PUSH, c2cPush, self)!!
        assertArrayEquals(c2cExpected, filteredC2c.payload)
        assertEquals(listOf(222L), filteredC2c.recalls.single().messageSeqs)

        // 临时会话 peer_uid 为空字符串 "" 时不得阻断该节点的过滤
        val tempC2cPush = bytes(3, cat(bytes(4, ByteArray(0)), bytes(7, normal), bytes(7, peerC2c)))
        val tempC2cExpected = bytes(3, cat(bytes(4, ByteArray(0)), bytes(7, normal)))
        val filteredTemp = RevokePushParser.filterSyncBatch(RevokePushParser.CMD_C2C_MSG_PUSH, tempC2cPush, self)!!
        assertArrayEquals(tempC2cExpected, filteredTemp.payload)
        assertEquals(listOf(222L), filteredTemp.recalls.single().messageSeqs)
    }

    @Test
    fun `SSO sync and roam reply commands filter peer recalls on all verified container paths`() {
        val normal = cat(bytes(2, cat(number(1, 166), number(2, 0))), bytes(3, bytes(2, "msg".toByteArray())))
        val groupRecall = recall(other, 555666, 301)
        val peerC2c = c2cRecall(fromUid = other, toUid = self, seq = 302, routingToUid = self)

        // 1. SsoSyncPushNotifyMsg: 4 -> 8 (PeerMsgs.2 = peer_uid)
        val syncNotify = bytes(4, cat(bytes(2, other.toByteArray()), bytes(8, normal), bytes(8, peerC2c)))
        val syncNotifyExpected = bytes(4, cat(bytes(2, other.toByteArray()), bytes(8, normal)))
        assertArrayEquals(
            syncNotifyExpected,
            RevokePushParser.filterSyncBatch(RevokePushParser.CMD_SSO_SYNC_PUSH_NOTIFY_MSG, syncNotify, self)!!.payload,
        )

        // 2. SsoGetGroupMsg: 3 -> 6 (GroupNode.3 = group_code)
        val getGroupMsg = bytes(3, cat(number(3, 555666), bytes(6, normal), bytes(6, groupRecall)))
        val getGroupMsgExpected = bytes(3, cat(number(3, 555666), bytes(6, normal)))
        assertArrayEquals(
            getGroupMsgExpected,
            RevokePushParser.filterSyncBatch(RevokePushParser.CMD_SSO_GET_GROUP_MSG, getGroupMsg, self)!!.payload,
        )

        // 3. SsoGetGroupSysMsg: 6 (rsp.3 = group_code)
        val getGroupSys = cat(number(3, 555666), bytes(6, normal), bytes(6, groupRecall))
        val getGroupSysExpected = cat(number(3, 555666), bytes(6, normal))
        assertArrayEquals(
            getGroupSysExpected,
            RevokePushParser.filterSyncBatch(RevokePushParser.CMD_SSO_GET_GROUP_SYS_MSG, getGroupSys, self)!!.payload,
        )

        // 4. SsoGetGroupMsgBySeqs: 4
        val getGroupBySeqs = cat(number(1, 0), bytes(4, normal), bytes(4, groupRecall))
        val getGroupBySeqsExpected = cat(number(1, 0), bytes(4, normal))
        assertArrayEquals(
            getGroupBySeqsExpected,
            RevokePushParser.filterSyncBatch(RevokePushParser.CMD_SSO_GET_GROUP_MSG_BY_SEQS, getGroupBySeqs, self)!!.payload,
        )

        // 5. SsoGetC2cMsg: 7 (rsp.4 = peer_uid)
        val getC2c = cat(bytes(4, other.toByteArray()), bytes(7, normal), bytes(7, peerC2c))
        val getC2cExpected = cat(bytes(4, other.toByteArray()), bytes(7, normal))
        assertArrayEquals(
            getC2cExpected,
            RevokePushParser.filterSyncBatch(RevokePushParser.CMD_SSO_GET_C2C_MSG, getC2c, self)!!.payload,
        )

        // 6. SsoGetRoamMsg: 7
        val getRoam = cat(number(1, 0), bytes(7, normal), bytes(7, peerC2c), bytes(7, groupRecall))
        val getRoamExpected = cat(number(1, 0), bytes(7, normal))
        val roamFiltered = RevokePushParser.filterSyncBatch(RevokePushParser.CMD_SSO_GET_ROAM_MSG, getRoam, self)!!
        assertArrayEquals(getRoamExpected, roamFiltered.payload)
        assertEquals(listOf(302L, 301L), roamFiltered.recalls.flatMap { it.messageSeqs })
    }

    @Test
    fun `recognizes C2C 528-139, strict Group 732-16, and bot or system group recalls without u_ operator`() {
        // C2C 528/139
        val c2c139Info = cat(bytes(1, other.toByteArray()), bytes(2, self.toByteArray()), number(20, 401))
        val c2c139Msg = cat(
            bytes(1, bytes(6, self.toByteArray())),
            bytes(2, cat(number(1, 528), number(2, 139))),
            bytes(3, bytes(2, bytes(1, c2c139Info))),
        )
        val parsed139 = RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, bytes(1, c2c139Msg), self)!!
        assertEquals(RevokePushParser.Kind.C2C, parsed139.kind)
        assertEquals(listOf(401L), parsed139.messageSeqs)

        // Group 732/16（严格要求 7 字节头 + op_type=7 + field 11）
        val recallBlock = cat(bytes(1, other.toByteArray()), bytes(3, number(1, 402)))
        val valid732_16 = cat(
            bytes(2, cat(number(1, 732), number(2, 16))),
            bytes(3, bytes(2, cat(ByteArray(7), number(1, 7), number(4, 777888), bytes(11, recallBlock)))),
        )
        val parsed732_16 = RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, bytes(1, valid732_16), self)!!
        assertEquals(RevokePushParser.Kind.GROUP, parsed732_16.kind)
        assertEquals(listOf(402L), parsed732_16.messageSeqs)
        assertEquals("777888", parsed732_16.peerCandidates.first())

        // 732/16 缺 7 字节前缀、op_type != 7、或缺少 field 11 必须严格拒绝（避免误拦非撤回群系统通知）
        val unwrapped732_16 = cat(
            bytes(2, cat(number(1, 732), number(2, 16))),
            bytes(3, bytes(2, cat(number(1, 7), number(4, 777888), bytes(11, recallBlock)))),
        )
        val wrongOp732_16 = cat(
            bytes(2, cat(number(1, 732), number(2, 16))),
            bytes(3, bytes(2, cat(ByteArray(7), number(1, 1), number(4, 777888), bytes(11, recallBlock)))),
        )
        val missingBlock732_16 = cat(
            bytes(2, cat(number(1, 732), number(2, 16))),
            bytes(3, bytes(2, cat(ByteArray(7), number(1, 7), number(4, 777888)))),
        )
        assertNull(RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, bytes(1, unwrapped732_16), self))
        assertNull(RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, bytes(1, wrongOp732_16), self))
        assertNull(RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, bytes(1, missingBlock732_16), self))

        // 机器人/系统群撤回（operator 非 u_ 前缀或为空，但具备 op_type=7 + field 11 + 正向 msg_seq）
        val botRecallBlock = cat(bytes(3, number(1, 403)))
        val botGroupRecall = cat(
            bytes(2, cat(number(1, 732), number(2, 17))),
            bytes(3, bytes(2, cat(ByteArray(7), number(1, 7), number(4, 777888), bytes(11, botRecallBlock)))),
        )
        val parsedBot = RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, bytes(1, botGroupRecall), self)!!
        assertEquals("", parsedBot.operatorUid)
        assertEquals(listOf(403L), parsedBot.messageSeqs)
        val botSync = bytes(7, bytes(3, cat(number(3, 777888), bytes(6, botGroupRecall))))
        val filteredBotSync = RevokePushParser.filterInfoSync(botSync, self)!!
        assertEquals(listOf(403L), filteredBotSync.recalls.single().messageSeqs)
    }

    @Test
    fun `neutralizeMsgPushForAck preserves ACK envelope, prevents double inspect, and aligns online and offline fingerprints`() {
        val groupRecallMsg = recall(other, 123456, 808)
        val ackData = byteArrayOf(0x11, 0x22, 0x33, 0x44)
        val onlineWithAck = cat(
            bytes(1, groupRecallMsg),
            number(2, 99),
            number(3, 1),
            bytes(4, ackData),
            number(5, 1),
            bytes(7, byteArrayOf(0x0a, 0x01, 0x02)),
        )
        val online = RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, onlineWithAck, self)!!
        val syncPacket = bytes(7, bytes(3, cat(number(3, 123456), bytes(6, groupRecallMsg))))
        val offline = RevokePushParser.filterInfoSync(syncPacket, self)!!.recalls.single()
        // 带外层 field 2/3/4/5/7 的在线 MsgPush 与离线同步必须产出完全相同的 canonical 指纹
        assertEquals(online.fingerprint, offline.fingerprint)

        // neutralizeMsgPushForAck 剥离 field 1/5/7，保留 field 2/3/4
        val neutralized = RevokePushParser.neutralizeMsgPushForAck(onlineWithAck)!!
        assertArrayEquals(cat(number(2, 99), number(3, 1), bytes(4, ackData)), neutralized)
        // 剥离后再经过 onMsfPush inspect 必须返回 null，不会二次处理或发重复灰条
        assertNull(RevokePushParser.inspect(RevokePushParser.CMD_MSG_PUSH, neutralized, self))

        // need_ack == 0 或缺少 ack_data 时返回 null（由调用方直接丢弃）
        val noAckFlag = cat(bytes(1, groupRecallMsg), number(3, 0), bytes(4, ackData))
        val noAckData = cat(bytes(1, groupRecallMsg), number(3, 1))
        assertNull(RevokePushParser.neutralizeMsgPushForAck(noAckFlag))
        assertNull(RevokePushParser.neutralizeMsgPushForAck(noAckData))
        assertNull(RevokePushParser.neutralizeMsgPushForAck(bytes(1, groupRecallMsg)))
    }

    private fun c2cRecall(fromUid: String, toUid: String, seq: Long, routingToUid: String? = null): ByteArray {
        val info = cat(bytes(1, fromUid.toByteArray()), bytes(2, toUid.toByteArray()), number(20, seq))
        val routing = routingToUid?.let { bytes(1, bytes(6, it.toByteArray())) } ?: ByteArray(0)
        return cat(
            routing,
            bytes(2, cat(number(1, 528), number(2, 138))),
            bytes(3, bytes(2, bytes(1, info))),
        )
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
