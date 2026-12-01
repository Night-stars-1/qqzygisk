package com.qm.qqzygisk.hook.app.chat

import java.io.ByteArrayOutputStream

/**
 * Reads and filters QQ NT MSF recall pushes and offline/roam sync responses by exact field number.
 *
 * Verified against QQ NT `libkernel.so`:
 *
 *   MsgPush          { Message message = 1, uint32 svr_flag = 2, uint32 need_ack = 3,
 *                      bytes ack_data = 4, uint32 push_notify = 5, bytes msg_notify_item = 7 }
 *   Message          { RoutingHead routing_head = 1, ContentHead content_head = 2, MessageBody body = 3 }
 *   RoutingHead      { from_uin = 1, from_uid = 2, to_uin = 5, to_uid = 6, Group group = 8 }
 *   Group            { group_code = 1 }
 *   ContentHead      { type = 1, sub_type = 2 }
 *   MessageBody      { msg_content = 2 }
 *   C2CMsgRecall     { repeated MsgInfo msg_infos = 1
 *                        { from_uid = 1, to_uid = 2, client_seq = 3, msg_uid = 4, msg_seq = 20 } }
 *   GroupMsgRecall   { op_type = 1, group_code = 4,
 *                      MsgRecallInfo msg_recall = 11 { operator_uid = 1,
 *                        repeated MsgInfo msg_infos = 3 { msg_seq = 1 } } }
 *
 * Recall `(type, sub_type)` pairs handled by NT `IsRecallMsgNotifyByMsgBody` / `msg_recall_mgr`:
 *  - C2C recall:   `528/138` (`0x210/0x8a`) and `528/139` (`0x210/0x8b`)
 *  - Group recall: `732/17`  (`0x2dc/0x11`) and `732/16`  (`0x2dc/0x10`, strictly requiring
 *                  7-byte header + `op_type == 7` + `msg_recall` field 11)
 *
 * Offline push & sync/roam container paths verified from NT `MsgSyncWorker` / roam workers:
 *  - `InfoSyncPush`:         Group `7 -> 3 -> 6` (`GroupNode.3 = group_code`),
 *                            C2C   `8 -> 4 -> 8` (`C2CNode.2 = peer_uid`)
 *  - `GroupMsgPush`:         `3 -> 6` (`GroupNode.3 = group_code`)
 *  - `C2cMsgPush`:           `3 -> 7` (fallback `3 -> 8`, `C2CNode.4` / `2 = peer_uid`)
 *  - `SsoSyncPushNotifyMsg`: `4 -> 8` (`PeerMsgs.2 = peer_uid`)
 *  - `SsoGetGroupMsg`:       `3 -> 6` (`GroupNode.3 = group_code`)
 *  - `SsoGetGroupSysMsg`:    `6` (`rsp.3 = group_code`)
 *  - `SsoGetGroupMsgBySeqs`: `4`
 *  - `SsoGetC2cMsg`:         `7` (`rsp.4 = peer_uid`)
 *  - `SsoGetRoamMsg`:        `7`
 *
 * Only those `msg_seq` fields can locate the original message. `msg_uid`/`client_seq` and
 * the group packet's outer field 37 hold different numbers and are never used;
 * navigating with them opens the conversation at the wrong message.
 */
internal object RevokePushParser {
    const val CMD_MSG_PUSH = "trpc.msg.olpush.OlPushService.MsgPush"
    const val CMD_INFO_SYNC_PUSH = "trpc.msg.register_proxy.RegisterProxy.InfoSyncPush"
    const val CMD_GROUP_MSG_PUSH = "trpc.msg.register_proxy.RegisterProxy.GroupMsgPush"
    const val CMD_C2C_MSG_PUSH = "trpc.msg.register_proxy.RegisterProxy.C2cMsgPush"
    const val CMD_SSO_SYNC_PUSH_NOTIFY_MSG = "trpc.msg.register_proxy.RegisterProxy.SsoSyncPushNotifyMsg"
    const val CMD_SSO_GET_GROUP_MSG = "trpc.msg.register_proxy.RegisterProxy.SsoGetGroupMsg"
    const val CMD_SSO_GET_GROUP_SYS_MSG = "trpc.msg.register_proxy.RegisterProxy.SsoGetGroupSysMsg"
    const val CMD_SSO_GET_GROUP_MSG_BY_SEQS = "trpc.msg.register_proxy.RegisterProxy.SsoGetGroupMsgBySeqs"
    const val CMD_SSO_GET_C2C_MSG = "trpc.msg.register_proxy.RegisterProxy.SsoGetC2cMsg"
    const val CMD_SSO_GET_ROAM_MSG = "trpc.msg.register_proxy.RegisterProxy.SsoGetRoamMsg"

    /** 服务端主动推送命令集合（同时经由 `MsgRespHandler` 与 `onMsfPush`）。 */
    val PUSH_COMMANDS: Set<String> =
        setOf(
            CMD_MSG_PUSH,
            CMD_INFO_SYNC_PUSH,
            CMD_GROUP_MSG_PUSH,
            CMD_C2C_MSG_PUSH,
        )

    /** 会携带离线/漫游撤回通知的 SSO 回包命令集合（经由 `MsgRespHandler` 与 `onSendSSOReply`）。 */
    val SSO_REPLY_COMMANDS: Set<String> =
        setOf(
            CMD_SSO_SYNC_PUSH_NOTIFY_MSG,
            CMD_SSO_GET_GROUP_MSG,
            CMD_SSO_GET_GROUP_SYS_MSG,
            CMD_SSO_GET_GROUP_MSG_BY_SEQS,
            CMD_SSO_GET_C2C_MSG,
            CMD_SSO_GET_ROAM_MSG,
        )

    /** 历史漫游拉取命令：拦截撤回以防覆盖本地已存消息，但仅当原消息确在本机存在时才插灰条，避免翻旧记录刷屏。 */
    val ROAM_PULL_COMMANDS: Set<String> =
        setOf(
            CMD_SSO_GET_GROUP_MSG,
            CMD_SSO_GET_GROUP_SYS_MSG,
            CMD_SSO_GET_GROUP_MSG_BY_SEQS,
            CMD_SSO_GET_C2C_MSG,
            CMD_SSO_GET_ROAM_MSG,
        )

    private const val GROUP_CONTENT_PREFIX = 7
    private const val GROUP_OP_TYPE_RECALL = 7L
    private const val MAX_PROTO_RECURSION_DEPTH = 8

    data class FilteredSync(val payload: ByteArray, val recalls: List<RecallPush>)

    /**
     * 剥离 MSF `FromServiceMsg.getWupBuffer()` 可能携带的 4 字节大端总长度头。
     *
     * 当首 4 字节大端整数恰好等于数组总长度时视为长度前缀并剥离，否则原样返回。
     */
    fun unwrapWupBuffer(raw: ByteArray?): ByteArray? {
        if (raw == null || raw.isEmpty()) return null
        return if (hasWupLengthPrefix(raw)) {
            if (raw.size == 4) ByteArray(0) else raw.copyOfRange(4, raw.size)
        } else {
            raw
        }
    }

    /** 按原始 WUP 缓冲是否带 4 字节长度头，对修改后的 protobuf 载荷重新封包。 */
    fun rewrapWupBuffer(original: ByteArray, payload: ByteArray): ByteArray {
        if (!hasWupLengthPrefix(original)) return payload
        val total = payload.size + 4
        val wrapped = ByteArray(total)
        wrapped[0] = (total ushr 24).toByte()
        wrapped[1] = (total ushr 16).toByte()
        wrapped[2] = (total ushr 8).toByte()
        wrapped[3] = total.toByte()
        System.arraycopy(payload, 0, wrapped, 4, payload.size)
        return wrapped
    }

    private fun hasWupLengthPrefix(buf: ByteArray): Boolean {
        if (buf.size < 4) return false
        val declared =
            ((buf[0].toInt() and 0xff) shl 24) or
                ((buf[1].toInt() and 0xff) shl 16) or
                ((buf[2].toInt() and 0xff) shl 8) or
                (buf[3].toInt() and 0xff)
        return declared == buf.size
    }

    /**
     * 将需要回执（`need_ack(field 3) != 0` 且存在 `ack_data(field 4)`）的在线撤回 `MsgPush`
     * 剥离消息体（field 1）、推送通知标记（field 5）与静默通知项（field 7），仅保留回执所需外层字段。
     *
     * 这样 NT 内核会正常向服务端发送 `OlPushService.SsoPushAck`（避免服务端因未收到 ACK 反复重推或在后续同步队列中重放），
     * 并在进入消息处理时因 `msg == null` 直接安全返回，不执行任何撤回逻辑。
     * 若原包无需 ACK 或无法严格解析，则返回 null（调用方直接丢弃该推送）。
     */
    fun neutralizeMsgPushForAck(proto: ByteArray): ByteArray? {
        if (proto.isEmpty()) return null
        return try {
            var needAck = false
            var hasAckData = false
            var stripped = false
            val out = ByteArrayOutputStream(proto.size)
            scanWire(proto, 0, proto.size) { field ->
                when {
                    field.number == 1 && field.wire == 2 -> stripped = true
                    field.number == 5 && field.wire == 0 -> stripped = true
                    field.number == 7 && field.wire == 2 -> stripped = true
                    else -> {
                        if (field.number == 3 && field.wire == 0 && field.value != 0L) needAck = true
                        if (field.number == 4 && field.wire == 2 && field.end > field.valueStart) hasAckData = true
                        out.write(proto, field.start, field.end - field.start)
                    }
                }
            }
            if (needAck && hasAckData && stripped) out.toByteArray() else null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Removes positively identified peer recalls (both group and C2C) from offline InfoSyncPush. */
    fun filterInfoSync(proto: ByteArray, selfUid: String): FilteredSync? =
        filterSyncBatch(CMD_INFO_SYNC_PUSH, proto, selfUid)

    /**
     * 按命令对应的精确 protobuf 容器路径过滤批量离线推送与漫游/同步回包中的对方撤回消息，
     * 完整保留所有未改动的字段、游标、普通消息与自己的撤回。
     */
    fun filterSyncBatch(cmd: String, proto: ByteArray, selfUid: String): FilteredSync? {
        if (proto.isEmpty()) return null
        val recalls = ArrayList<RecallPush>()
        return try {
            val payload =
                when (cmd) {
                    CMD_INFO_SYNC_PUSH -> filterInfoSyncRoot(proto, selfUid, recalls)
                    CMD_GROUP_MSG_PUSH,
                    CMD_SSO_GET_GROUP_MSG,
                    -> filterRepeatedContainer(
                        buf = proto,
                        start = 0,
                        end = proto.size,
                        containerField = 3,
                        nodeSpec = NodeSpec.GROUP_NODE,
                        selfUid = selfUid,
                        recalls = recalls,
                    )

                    CMD_C2C_MSG_PUSH -> filterRepeatedContainer(
                        buf = proto,
                        start = 0,
                        end = proto.size,
                        containerField = 3,
                        nodeSpec = NodeSpec.C2C_PUSH_NODE,
                        selfUid = selfUid,
                        recalls = recalls,
                    )

                    CMD_SSO_SYNC_PUSH_NOTIFY_MSG -> filterRepeatedContainer(
                        buf = proto,
                        start = 0,
                        end = proto.size,
                        containerField = 4,
                        nodeSpec = NodeSpec.C2C_SYNC_NODE,
                        selfUid = selfUid,
                        recalls = recalls,
                    )

                    CMD_SSO_GET_GROUP_SYS_MSG -> filterLeafNode(
                        buf = proto,
                        start = 0,
                        end = proto.size,
                        spec = NodeSpec.GROUP_NODE,
                        selfUid = selfUid,
                        recalls = recalls,
                    )

                    CMD_SSO_GET_GROUP_MSG_BY_SEQS -> filterLeafNode(
                        buf = proto,
                        start = 0,
                        end = proto.size,
                        spec = NodeSpec.GROUP_SEQS_RSP,
                        selfUid = selfUid,
                        recalls = recalls,
                    )

                    CMD_SSO_GET_C2C_MSG -> filterLeafNode(
                        buf = proto,
                        start = 0,
                        end = proto.size,
                        spec = NodeSpec.C2C_ROAM_RSP,
                        selfUid = selfUid,
                        recalls = recalls,
                    )

                    CMD_SSO_GET_ROAM_MSG -> filterLeafNode(
                        buf = proto,
                        start = 0,
                        end = proto.size,
                        spec = NodeSpec.GENERIC_ROAM_RSP,
                        selfUid = selfUid,
                        recalls = recalls,
                    )

                    else -> null
                } ?: return null
            FilteredSync(payload, recalls)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * `InfoSyncPush` 同时承载两条独立离线同步子树：
     *  - `7 -> 3 -> 6`：`GroupFirstViewMsg -> repeated GroupNode -> repeated Msg`（`GroupNode.3 = group_code`）
     *  - `8 -> 4 -> 8`：`C2CFirstViewMsg -> repeated C2CNode -> repeated Msg`（`C2CNode.2 = peer_uid` 或群号）
     *
     * 顶层严格校验外层 wire 完整性；任一子树若遇到非标准/不透明内容则仅跳过该子树并原样保留字节，不阻断另一子树。
     */
    private fun filterInfoSyncRoot(
        buf: ByteArray,
        selfUid: String,
        recalls: MutableList<RecallPush>,
    ): ByteArray? {
        var output: ByteArrayOutputStream? = null
        var copied = 0
        scanWire(buf, 0, buf.size) { field ->
            if (field.wire != 2) return@scanWire
            val subtreeRecalls = ArrayList<RecallPush>()
            val replacement =
                when (field.number) {
                    7 -> runCatching {
                        filterRepeatedContainer(
                            buf = buf,
                            start = field.valueStart,
                            end = field.end,
                            containerField = 3,
                            nodeSpec = NodeSpec.GROUP_NODE,
                            selfUid = selfUid,
                            recalls = subtreeRecalls,
                        )
                    }.getOrNull()

                    8 -> runCatching {
                        filterRepeatedContainer(
                            buf = buf,
                            start = field.valueStart,
                            end = field.end,
                            containerField = 4,
                            nodeSpec = NodeSpec.C2C_SYNC_NODE,
                            selfUid = selfUid,
                            recalls = subtreeRecalls,
                        )
                    }.getOrNull()

                    else -> null
                }
            if (replacement != null) {
                recalls.addAll(subtreeRecalls)
                val out = output ?: ByteArrayOutputStream().also { output = it }
                out.write(buf, copied, field.start - copied)
                out.write(buf, field.start, field.tagEnd - field.start)
                writeWireLength(out, replacement.size)
                out.write(replacement)
                copied = field.end
            }
        }
        return output?.also { it.write(buf, copied, buf.size - copied) }?.toByteArray()
    }

    private enum class NodeSpec(
        val msgField: Int,
        val fallbackMsgField: Int = -1,
        val groupCodeVarintField: Int = -1,
        val peerStringField: Int = -1,
        val fallbackPeerStringField: Int = -1,
    ) {
        /** `GroupNode`: group_code = 3 (varint), repeated Msg = 6 */
        GROUP_NODE(msgField = 6, groupCodeVarintField = 3),

        /** `InfoSyncPush.8 -> 4` / `SsoSyncPushNotifyMsg.4`: peer = 2 (string), repeated Msg = 8 */
        C2C_SYNC_NODE(msgField = 8, peerStringField = 2),

        /** `C2cMsgPush.3`: peer_uid = 4 (fallback 2), repeated Msg = 7 (fallback 8) */
        C2C_PUSH_NODE(msgField = 7, fallbackMsgField = 8, peerStringField = 4, fallbackPeerStringField = 2),

        /** `SsoGetGroupMsgBySeqs`: repeated Msg = 4 */
        GROUP_SEQS_RSP(msgField = 4),

        /** `SsoGetC2cMsg`: peer_uid = 4 (string), repeated Msg = 7 */
        C2C_ROAM_RSP(msgField = 7, peerStringField = 4),

        /** `SsoGetRoamMsg`: repeated Msg = 7 */
        GENERIC_ROAM_RSP(msgField = 7),
    }

    private fun filterRepeatedContainer(
        buf: ByteArray,
        start: Int,
        end: Int,
        containerField: Int,
        nodeSpec: NodeSpec,
        selfUid: String,
        recalls: MutableList<RecallPush>,
    ): ByteArray? {
        var output: ByteArrayOutputStream? = null
        var copied = start
        scanWire(buf, start, end) { field ->
            if (field.number == containerField && field.wire == 2) {
                val replacement = filterLeafNode(buf, field.valueStart, field.end, nodeSpec, selfUid, recalls)
                if (replacement != null) {
                    val out = output ?: ByteArrayOutputStream().also { output = it }
                    out.write(buf, copied, field.start - copied)
                    out.write(buf, field.start, field.tagEnd - field.start)
                    writeWireLength(out, replacement.size)
                    out.write(replacement)
                    copied = field.end
                }
            }
        }
        return output?.also { it.write(buf, copied, end - copied) }?.toByteArray()
    }

    private fun filterLeafNode(
        buf: ByteArray,
        start: Int,
        end: Int,
        spec: NodeSpec,
        selfUid: String,
        recalls: MutableList<RecallPush>,
    ): ByteArray? {
        var bodyPeerRaw: String? = null
        var bodyGroup: String? = null
        var bodyC2cPeer: String? = null
        var primaryPeerSet = false

        if (spec.groupCodeVarintField > 0 || spec.peerStringField > 0) {
            scanWire(buf, start, end) { field ->
                if (spec.groupCodeVarintField > 0 && field.number == spec.groupCodeVarintField && field.wire == 0) {
                    val code = field.value
                    if (code > 0L) {
                        bodyGroup = code.toString()
                    }
                }
                val isPrimaryPeer = spec.peerStringField > 0 && field.number == spec.peerStringField && field.wire == 2
                val isFallbackPeer =
                    !primaryPeerSet &&
                        spec.fallbackPeerStringField > 0 &&
                        field.number == spec.fallbackPeerStringField &&
                        field.wire == 2
                if (isPrimaryPeer || isFallbackPeer) {
                    val peer = String(buf, field.valueStart, field.end - field.valueStart, Charsets.UTF_8)
                    // 空字符串（如临时会话尚未填充 peer_uid）视作缺失而非非法，避免误跳过整个同步节点。
                    if (peer.isNotEmpty()) {
                        if (isPrimaryPeer) primaryPeerSet = true
                        bodyPeerRaw = peer
                        if (spec.groupCodeVarintField <= 0) {
                            bodyGroup =
                                if (peer.all { it in '0'..'9' }) {
                                    peer.toLongOrNull()?.takeIf { it > 0L }?.toString()
                                } else {
                                    null
                                }
                        }
                        bodyC2cPeer = peer.takeIf { NtMsgAccess.isUid(it) }
                    }
                }
            }
            if (bodyPeerRaw != null && bodyGroup == null && bodyC2cPeer == null) return null
        }

        val containerGroupCode = bodyGroup?.toLongOrNull()
        var output: ByteArrayOutputStream? = null
        var copied = start
        scanWire(buf, start, end) { field ->
            val matchesMsgField =
                field.wire == 2 &&
                    (field.number == spec.msgField || (spec.fallbackMsgField > 0 && field.number == spec.fallbackMsgField))
            if (matchesMsgField) {
                val recall = inspectSyncMessage(buf, field.valueStart, field.end, selfUid, containerGroupCode)
                if (recall != null && shouldFilterSyncRecall(recall, selfUid, bodyPeerRaw, bodyGroup, bodyC2cPeer)) {
                    val out = output ?: ByteArrayOutputStream().also { output = it }
                    out.write(buf, copied, field.start - copied)
                    copied = field.end
                    recalls.add(recall)
                }
            }
        }
        return output?.also { it.write(buf, copied, end - copied) }?.toByteArray()
    }

    private fun shouldFilterSyncRecall(
        recall: RecallPush,
        runtimeSelfUid: String,
        bodyPeerRaw: String?,
        bodyGroup: String?,
        bodyC2cPeer: String?,
    ): Boolean {
        val effectiveSelf = resolveSelfUid(runtimeSelfUid, recall.packetSelfUid)
        if (!NtMsgAccess.isUid(effectiveSelf)) return false
        if (recall.operatorUid.isNotEmpty() && recall.operatorUid == effectiveSelf) return false
        return when (recall.kind) {
            Kind.GROUP -> {
                if (bodyGroup != null) {
                    recall.peerCandidates.singleOrNull() == bodyGroup
                } else if (bodyPeerRaw != null) {
                    false
                } else {
                    recall.peerCandidates.isNotEmpty()
                }
            }

            Kind.C2C -> {
                if (bodyPeerRaw != null) {
                    bodyC2cPeer != null &&
                        bodyC2cPeer == recall.operatorUid &&
                        bodyC2cPeer in recall.peerCandidates
                } else {
                    recall.peerCandidates.isNotEmpty()
                }
            }
        }
    }

    private data class WireField(
        val number: Int, val wire: Int, val start: Int, val tagEnd: Int,
        val valueStart: Int, val end: Int, val value: Long,
    )

    private inline fun scanWire(buf: ByteArray, start: Int, end: Int, visit: (WireField) -> Unit) {
        var pos = start
        while (pos < end) {
            val fieldStart = pos
            val tag = readStrictVarint(buf, pos, end)
            pos = tag.pos
            val number = tag.value ushr 3
            if (number == 0L || number > 0x1fffffffL) throw IllegalArgumentException("invalid tag")
            val wire = (tag.value and 7).toInt()
            val tagEnd = pos
            var value = 0L
            val valueStart: Int
            when (wire) {
                0 -> {
                    valueStart = pos
                    val item = readStrictVarint(buf, pos, end)
                    value = item.value
                    pos = item.pos
                }
                1, 5 -> {
                    valueStart = pos
                    val size = if (wire == 1) 8 else 4
                    if (end - pos < size) throw IllegalArgumentException("truncated fixed field")
                    pos += size
                }
                2 -> {
                    val length = readStrictVarint(buf, pos, end)
                    pos = length.pos
                    if (length.value < 0 || length.value > end - pos) throw IllegalArgumentException("invalid length")
                    valueStart = pos
                    pos += length.value.toInt()
                }
                else -> throw IllegalArgumentException("unsupported wire type")
            }
            visit(WireField(number.toInt(), wire, fieldStart, tagEnd, valueStart, pos, value))
        }
    }

    private fun readStrictVarint(buf: ByteArray, start: Int, end: Int): Varint {
        var value = 0L
        for (index in 0..9) {
            val pos = start + index
            if (pos >= end) throw IllegalArgumentException("truncated varint")
            val byte = buf[pos].toInt() and 0xff
            if (index == 9 && byte > 1) throw IllegalArgumentException("varint overflow")
            value = value or ((byte and 0x7f).toLong() shl (index * 7))
            if (byte and 0x80 == 0) return Varint(value, pos + 1)
        }
        throw IllegalArgumentException("varint overflow")
    }

    private fun writeWireLength(out: ByteArrayOutputStream, length: Int) {
        var value = length
        while (value >= 128) {
            out.write((value and 127) or 128)
            value = value ushr 7
        }
        out.write(value)
    }

    private fun isC2cRecallHead(type: Long?, subtype: Long?): Boolean =
        type == 528L && (subtype == 138L || subtype == 139L)

    private fun isGroupRecallHead(type: Long?, subtype: Long?): Boolean =
        type == 732L && (subtype == 17L || subtype == 16L)

    private fun inspectSyncMessage(
        buf: ByteArray,
        start: Int,
        end: Int,
        selfUid: String,
        containerGroupCode: Long? = null,
    ): RecallPush? {
        var type: Long? = null
        var subtype: Long? = null
        var routingStart = -1
        var routingEnd = -1
        var contentStart = -1
        var contentEnd = -1
        scanWire(buf, start, end) { field ->
            when {
                field.number == 1 && field.wire == 2 -> {
                    routingStart = field.valueStart
                    routingEnd = field.end
                }
                field.number == 2 && field.wire == 2 -> {
                    scanWire(buf, field.valueStart, field.end) { head ->
                        if (head.wire == 0 && head.number == 1) type = head.value
                        if (head.wire == 0 && head.number == 2) subtype = head.value
                    }
                }
                field.number == 3 && field.wire == 2 -> {
                    scanWire(buf, field.valueStart, field.end) { body ->
                        if (body.number == 2 && body.wire == 2) {
                            contentStart = body.valueStart
                            contentEnd = body.end
                        }
                    }
                }
            }
        }
        if (contentStart < 0 || contentEnd <= contentStart) return null
        val routing = if (routingStart >= 0) parse(buf, routingStart, routingEnd) else null
        val packetSelfUid = routing?.string(6)?.takeIf { NtMsgAccess.isUid(it) }.orEmpty()
        val effectiveSelfUid = resolveSelfUid(selfUid, packetSelfUid)
        val fingerprint = canonicalMsgPushFingerprint(buf, start, end)
        return when {
            isGroupRecallHead(type, subtype) ->
                inspectSyncGroupRecall(
                    buf = buf,
                    contentStart = contentStart,
                    contentEnd = contentEnd,
                    routing = routing,
                    packetSelfUid = packetSelfUid,
                    fingerprint = fingerprint,
                    allowUnwrappedFallback = subtype == 17L,
                    containerGroupCode = containerGroupCode,
                )

            isC2cRecallHead(type, subtype) -> {
                val content = buf.copyOfRange(contentStart, contentEnd)
                c2cRecall(content, routing, effectiveSelfUid, packetSelfUid, fingerprint)
            }

            else -> null
        }
    }

    private fun inspectSyncGroupRecall(
        buf: ByteArray,
        contentStart: Int,
        contentEnd: Int,
        routing: ProtoMessage?,
        packetSelfUid: String,
        fingerprint: String,
        allowUnwrappedFallback: Boolean,
        containerGroupCode: Long?,
    ): RecallPush? {
        // 标准形态：7 字节前缀 + GroupMsgRecall；732/17 允许无前缀兜底，732/16 严格要求 7 字节前缀。
        val prefixed =
            if (contentEnd - contentStart > GROUP_CONTENT_PREFIX) {
                parseSyncGroupBody(buf, contentStart + GROUP_CONTENT_PREFIX, contentEnd, routing, containerGroupCode)
            } else {
                null
            }
        val parsed =
            prefixed
                ?: (
                    if (allowUnwrappedFallback) {
                        parseSyncGroupBody(buf, contentStart, contentEnd, routing, containerGroupCode)
                    } else {
                        null
                    }
                    )
                ?: return null
        return RecallPush(
            kind = Kind.GROUP,
            chatType = NtMsgAccess.CHAT_TYPE_GROUP,
            operatorUid = parsed.operatorUid,
            peerCandidates = listOf(parsed.groupCode.toString()),
            fingerprint = fingerprint,
            messageSeqs = parsed.seqs,
            packetSelfUid = packetSelfUid,
        )
    }

    private data class SyncGroupBody(
        val groupCode: Long,
        val operatorUid: String,
        val seqs: List<Long>,
    )

    private fun parseSyncGroupBody(
        buf: ByteArray,
        start: Int,
        end: Int,
        routing: ProtoMessage?,
        containerGroupCode: Long?,
    ): SyncGroupBody? {
        var op: Long? = null
        var group: Long? = null
        var hasRecallBlock = false
        var operator: String? = null
        val seqs = LinkedHashSet<Long>()
        try {
            scanWire(buf, start, end) { field ->
                if (field.wire == 0 && field.number == 1) op = field.value
                if (field.wire == 0 && field.number == 4) group = field.value
                if (field.wire == 2 && field.number == 11) {
                    hasRecallBlock = true
                    scanWire(buf, field.valueStart, field.end) { info ->
                        if (info.number == 1 && info.wire == 2) {
                            operator = String(buf, info.valueStart, info.end - info.valueStart, Charsets.UTF_8)
                        } else if (info.number == 3 && info.wire == 2) {
                            var seq: Long? = null
                            scanWire(buf, info.valueStart, info.end) { entry ->
                                if (entry.number == 1 && entry.wire == 0) seq = entry.value
                            }
                            seq?.takeIf { it > 0 }?.let { seqs.add(it) }
                        }
                    }
                }
            }
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (op != GROUP_OP_TYPE_RECALL || !hasRecallBlock) return null
        val uid = operator?.takeIf { NtMsgAccess.isUid(it) }
        // 常规群撤回携带 u_xxx 操作者；若机器人/系统撤回未带 u_xxx，但明确存在 op_type=7 与正向 msg_seq，同样识别并拦截。
        if (uid == null && seqs.isEmpty()) return null
        val groupCode =
            group?.takeIf { it > 0 }
                ?: routing?.message(8)?.varint(1)?.takeIf { it > 0 }
                ?: routing?.varint(1)?.takeIf { it > 0 }
                ?: containerGroupCode?.takeIf { it > 0 }
                ?: return null
        return SyncGroupBody(groupCode, uid ?: operator.orEmpty(), seqs.toList())
    }

    /** Hash the canonical MsgPush field 1 tag and length followed by Message bytes. */
    private fun canonicalMsgPushFingerprint(buf: ByteArray, start: Int, end: Int): String {
        val messageSize = end - start
        var hash = 31 + 10
        var length = messageSize
        var lengthSize = 1
        while (length >= 128) {
            hash = 31 * hash + ((length and 127) or 128).toByte().toInt()
            length = length ushr 7
            lengthSize++
        }
        hash = 31 * hash + length.toByte().toInt()
        for (i in start until end) hash = 31 * hash + buf[i]
        return "${1L + lengthSize + messageSize}:$hash"
    }

    enum class Kind { C2C, GROUP }

    /**
     * [peerCandidates] is ordered by confidence: the exact protobuf field first, then
     * fallbacks in case a QQ build moves things around.
     *
     * [messageSeqs] holds the msg_seq of every revoked message that provably belongs
     * to this conversation, in packet order and without duplicates. It stays empty
     * when the push carries no usable seq, and a tip then renders without navigation.
     *
     * [packetSelfUid] carries the recipient uid from `routing_head.to_uid` when present,
     * allowing accurate self-vs-peer classification even before runtime uid lookup is ready.
     */
    data class RecallPush(
        val kind: Kind,
        val chatType: Int,
        val operatorUid: String,
        val peerCandidates: List<String>,
        val fingerprint: String,
        val messageSeqs: List<Long>,
        val packetSelfUid: String = "",
    )

    fun inspect(
        cmd: String,
        proto: ByteArray?,
        selfUid: String,
    ): RecallPush? {
        if (cmd != CMD_MSG_PUSH || proto == null || proto.isEmpty()) return null
        val outer = parse(proto, 0, proto.size)
        val messageRaw = outer.bytes(1) ?: return null
        val message = parse(messageRaw, 0, messageRaw.size)
        val head = message.message(2) ?: return null
        val msgType = head.varint(1)
        val subType = head.varint(2)
        val kind =
            when {
                isC2cRecallHead(msgType, subType) -> Kind.C2C
                isGroupRecallHead(msgType, subType) -> Kind.GROUP
                else -> return null
            }
        val routing = message.message(1)
        val packetSelfUid = routing?.string(6)?.takeIf { NtMsgAccess.isUid(it) }.orEmpty()
        val effectiveSelfUid = resolveSelfUid(selfUid, packetSelfUid)
        val content = message.message(3)?.bytes(2) ?: return null
        // 与离线同步保持一致：只对 canonical field 1 (Message) 计算指纹，
        // 避免 MsgPush 外层携带 field 2/3/4/5/7 时与 InfoSyncPush/GroupMsgPush/C2cMsgPush 产生不同指纹导致重复灰条。
        val fingerprint = canonicalMsgPushFingerprint(messageRaw, 0, messageRaw.size)
        return when (kind) {
            Kind.C2C -> c2cRecall(content, routing, effectiveSelfUid, packetSelfUid, fingerprint)
            Kind.GROUP -> groupRecall(content, routing, packetSelfUid, fingerprint, strictSubType16 = subType == 16L)
        }
    }

    internal fun resolveSelfUid(runtimeSelfUid: String, packetSelfUid: String): String =
        runtimeSelfUid.takeIf { NtMsgAccess.isUid(it) }
            ?: packetSelfUid.takeIf { NtMsgAccess.isUid(it) }
            ?: ""

    /**
     * C2CMsgRecall.msg_infos is repeated and QQ batches several revoked messages into
     * one push. `from_uid` of the first entry is always the operator, so
     * that entry decides the conversation and every later entry must repeat both
     * uids exactly before its seq may be linked.
     */
    private fun c2cRecall(
        content: ByteArray,
        routing: ProtoMessage?,
        selfUid: String,
        packetSelfUid: String,
        fingerprint: String,
    ): RecallPush? {
        val envelope = parse(content, 0, content.size)
        val infos = envelope.messages(1)
        val info = infos.firstOrNull() ?: return null
        val fromUid = info.string(1).orEmpty()
        val toUid = info.string(2).orEmpty()
        val operator =
            fromUid.takeIf { NtMsgAccess.isUid(it) }
                ?: routing?.string(2)?.takeIf { NtMsgAccess.isUid(it) }
                ?: return null
        val peers = LinkedHashSet<String>()
        if (selfUid.isNotEmpty() && selfUid == fromUid) {
            peers.add(toUid)
        } else {
            peers.add(fromUid)
        }
        peers.add(toUid)
        peers.add(fromUid)
        routing?.string(2)?.let { peers.add(it) }
        routing?.string(6)?.let { peers.add(it) }
        return RecallPush(
            kind = Kind.C2C,
            chatType = NtMsgAccess.CHAT_TYPE_C2C,
            operatorUid = operator,
            peerCandidates = peers.filter { NtMsgAccess.isUid(it) && it != selfUid },
            fingerprint = fingerprint,
            messageSeqs = c2cSeqs(infos, fromUid, toUid),
            packetSelfUid = packetSelfUid,
        )
    }

    /**
     * Only seqs whose entry repeats the first entry's from/to uid verbatim are linked.
     * An entry with a different direction belongs to another conversation, and an
     * empty uid makes the batch unattributable, so nothing is linked at all.
     */
    private fun c2cSeqs(
        infos: List<ProtoMessage>,
        fromUid: String,
        toUid: String,
    ): List<Long> {
        if (fromUid.isEmpty() || toUid.isEmpty()) return emptyList()
        val seqs = LinkedHashSet<Long>()
        infos.forEach { info ->
            if (info.string(1) != fromUid || info.string(2) != toUid) return@forEach
            val seq = info.varint(20) ?: return@forEach
            if (seq > 0) seqs.add(seq)
        }
        return seqs.toList()
    }

    /**
     * GroupMsgRecall: op_type must be 7 when present (and strictly required for 732/16),
     * group_code is field 4, operator & msg_infos in msg_recall (field 11).
     * Supports both the standard 7-byte prefixed payload and (for 732/17) an unwrapped protobuf fallback.
     */
    private fun groupRecall(
        content: ByteArray,
        routing: ProtoMessage?,
        packetSelfUid: String,
        fingerprint: String,
        strictSubType16: Boolean = false,
    ): RecallPush? {
        if (content.size > GROUP_CONTENT_PREFIX) {
            val prefixed = parseGroupRecallMessage(
                content = content,
                start = GROUP_CONTENT_PREFIX,
                end = content.size,
                routing = routing,
                packetSelfUid = packetSelfUid,
                fingerprint = fingerprint,
                strictWire = strictSubType16,
                requireOpAndBlock = strictSubType16,
            )
            if (prefixed != null) return prefixed
        }
        if (strictSubType16) return null
        return parseGroupRecallMessage(
            content = content,
            start = 0,
            end = content.size,
            routing = routing,
            packetSelfUid = packetSelfUid,
            fingerprint = fingerprint,
            strictWire = true,
            requireOpAndBlock = false,
        )
    }

    private fun parseGroupRecallMessage(
        content: ByteArray,
        start: Int,
        end: Int,
        routing: ProtoMessage?,
        packetSelfUid: String,
        fingerprint: String,
        strictWire: Boolean,
        requireOpAndBlock: Boolean,
    ): RecallPush? {
        if (end <= start) return null
        if (strictWire && !isStrictProto(content, start, end)) return null
        val recall = parse(content, start, end)
        val opType = recall.varint(1)
        if (requireOpAndBlock) {
            if (opType != GROUP_OP_TYPE_RECALL) return null
        } else if (opType != null && opType != GROUP_OP_TYPE_RECALL) {
            return null
        }
        val info = recall.message(11)
        if (requireOpAndBlock && info == null) return null
        val seqs = groupSeqs(info)
        val strictUid = info?.string(1)?.takeIf { NtMsgAccess.isUid(it) }
        val fallbackUid = if (!strictWire) recall.strings().firstOrNull { NtMsgAccess.isUid(it) } else null
        val operator =
            strictUid
                ?: fallbackUid
                ?: (if (opType == GROUP_OP_TYPE_RECALL && info != null && seqs.isNotEmpty()) info.string(1).orEmpty() else return null)
        val peers = LinkedHashSet<String>()
        recall.varint(4)?.let { peers.add(it.toString()) }
        routing?.message(8)?.varint(1)?.let { peers.add(it.toString()) }
        routing?.varint(1)?.let { peers.add(it.toString()) }
        routing?.varint(5)?.let { peers.add(it.toString()) }
        recall.rootVarints().forEach { peers.add(it.toString()) }
        val peerCandidates = peers.filter { it.length in 5..12 }
        if (requireOpAndBlock && peerCandidates.isEmpty()) return null
        return RecallPush(
            kind = Kind.GROUP,
            chatType = NtMsgAccess.CHAT_TYPE_GROUP,
            operatorUid = operator,
            peerCandidates = peerCandidates,
            fingerprint = fingerprint,
            messageSeqs = seqs,
            packetSelfUid = packetSelfUid,
        )
    }

    private fun isStrictProto(buf: ByteArray, start: Int, end: Int): Boolean {
        if (end <= start) return false
        var count = 0
        return try {
            scanWire(buf, start, end) { count++ }
            count > 0
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    /**
     * msgs all belong to the single recalled group, so the only condition is a
     * positive msg_seq. The group packet's outer seq (field 37) is not a msg_seq.
     */
    private fun groupSeqs(info: ProtoMessage?): List<Long> {
        val seqs = LinkedHashSet<Long>()
        info?.messages(3)?.forEach { entry ->
            val seq = entry.varint(1) ?: return@forEach
            if (seq > 0) seqs.add(seq)
        }
        return seqs.toList()
    }

    /**
     * length-delimited 字段的原始字节载体。
     *
     * 按需解码为文本或嵌套 [ProtoMessage]，两者互不排斥：即使某个嵌套子消息的字节恰好全部落在
     * 可打印 ASCII / 中文区间，也不会被误判成纯字符串而跳过子消息解析。
     */
    private class RawBytes(val bytes: ByteArray) {
        private var textResolved = false
        private var cachedText: String? = null
        private var parsedMessage: ProtoMessage? = null

        fun text(): String? {
            if (!textResolved) {
                cachedText = asText(bytes)
                textResolved = true
            }
            return cachedText
        }

        fun asMessage(): ProtoMessage {
            parsedMessage?.let { return it }
            return parse(bytes, 0, bytes.size).also { parsedMessage = it }
        }

        fun asStrictMessageOrNull(): ProtoMessage? =
            if (isStrictProto(bytes, 0, bytes.size)) asMessage() else null
    }

    private class ProtoMessage {
        private val fields = HashMap<Int, MutableList<Any>>()

        fun add(
            field: Int,
            value: Any,
        ) {
            fields.getOrPut(field) { ArrayList() }.add(value)
        }

        fun varint(field: Int): Long? = fields[field]?.firstNotNullOfOrNull { it as? Long }

        fun string(field: Int): String? =
            fields[field]?.firstNotNullOfOrNull { (it as? RawBytes)?.text() }

        fun bytes(field: Int): ByteArray? =
            fields[field]?.firstNotNullOfOrNull { (it as? RawBytes)?.bytes }

        fun message(field: Int): ProtoMessage? =
            fields[field]?.firstNotNullOfOrNull { (it as? RawBytes)?.asMessage() }

        fun messages(field: Int): List<ProtoMessage> =
            fields[field]?.mapNotNull { (it as? RawBytes)?.asMessage() }.orEmpty()

        private fun ordered(): List<Any> = fields.entries.sortedBy { it.key }.flatMap { it.value }

        /** Direct varint fields only, in field-number order. */
        fun rootVarints(): List<Long> = ordered().filterIsInstance<Long>()

        fun strings(depth: Int = 0): List<String> {
            if (depth >= MAX_PROTO_RECURSION_DEPTH) return emptyList()
            val out = ArrayList<String>()
            ordered().forEach { value ->
                if (value is RawBytes) {
                    value.text()?.let { out.add(it) }
                    value.asStrictMessageOrNull()?.let { out.addAll(it.strings(depth + 1)) }
                }
            }
            return out
        }
    }

    private fun parse(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): ProtoMessage {
        val message = ProtoMessage()
        var pos = start
        try {
            while (pos < end) {
                val tag = readVarint(buf, pos, end)
                pos = tag.pos
                val field = (tag.value ushr 3).toInt()
                when ((tag.value and 7L).toInt()) {
                    0 -> {
                        val number = readVarint(buf, pos, end)
                        pos = number.pos
                        message.add(field, number.value)
                    }

                    1 -> {
                        pos += 8
                    }

                    2 -> {
                        val len = readVarint(buf, pos, end)
                        pos = len.pos
                        if (len.value < 0 || len.value > (end - pos)) return message
                        val next = pos + len.value.toInt()
                        val slice = buf.copyOfRange(pos, next)
                        message.add(field, RawBytes(slice))
                        pos = next
                    }

                    5 -> {
                        pos += 4
                    }

                    else -> {
                        return message
                    }
                }
            }
        } catch (_: Throwable) {
            return message
        }
        return message
    }

    private fun asText(slice: ByteArray): String? {
        if (slice.isEmpty() || slice.size > 128) return null
        val text = runCatching { String(slice, Charsets.UTF_8) }.getOrNull() ?: return null
        val printable = text.all { ch -> ch.code in 32..126 || ch in '\u4e00'..'\u9fff' }
        return if (printable) text else null
    }

    private data class Varint(
        val value: Long,
        val pos: Int,
    )

    private fun readVarint(
        buf: ByteArray,
        start: Int,
        end: Int,
    ): Varint {
        var pos = start
        var result = 0L
        var shift = 0
        while (pos < end) {
            val byte = buf[pos].toInt() and 0xff
            pos++
            result = result or ((byte and 0x7f).toLong() shl shift)
            if (byte and 0x80 == 0) return Varint(result, pos)
            shift += 7
            if (shift > 63) break
        }
        throw IllegalArgumentException("truncated varint")
    }
}
