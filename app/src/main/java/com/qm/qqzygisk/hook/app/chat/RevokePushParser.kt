package com.qm.qqzygisk.hook.app.chat

import java.io.ByteArrayOutputStream

/**
 * 识别并剔除 QQ NT 撤回通知的 protobuf 解析器，只按字段号精确匹配。
 *
 * 输入是 `IQQNTWrapperSession` 的 native 入口参数：`KMsgServlet` 已剥掉 4 字节长度头，
 * 这里拿到的就是纯 protobuf。字段结构按 QQ NT `libkernel.so` 核对：
 *
 *   Message        { RoutingHead routing_head = 1, ContentHead content_head = 2, MessageBody body = 3 }
 *   RoutingHead    { from_uid = 2, to_uid = 6, Group group = 8 { group_code = 1 } }
 *   ContentHead    { type = 1, sub_type = 2 }
 *   MessageBody    { msg_content = 2 }
 *   C2CMsgRecall   { repeated MsgInfo msg_infos = 1 { from_uid = 1, to_uid = 2, msg_seq = 20 } }
 *   GroupMsgRecall { op_type = 1, group_code = 4,
 *                    MsgRecallInfo msg_recall = 11 { operator_uid = 1, repeated MsgInfo msg_infos = 3 { msg_seq = 1 } } }
 *
 * 撤回的 (type, sub_type)：私聊 528/138、528/139；群聊 732/17、732/16（16 要求 7 字节前缀 + op_type=7）。
 * 群撤回正文是 7 字节前缀 + GroupMsgRecall；732/17 也接受无前缀形态。
 *
 * 各命令中 Message 所在的容器路径（容器 → 节点 → Message）：
 *  - `MsgPush`：              1（单条，外层另有 ACK 字段）
 *  - `InfoSyncPush`：         群 `7 → 3 → 6`（GroupNode.3 = 群号），私聊 `8 → 4 → 8`（C2CNode.2 = peer_uid）
 *  - `GroupMsgPush`：         `3 → 6`
 *  - `C2cMsgPush`：           `3 → 7`（回退 `3 → 8`；peer_uid 在 4，回退 2）
 *  - `SsoSyncPushNotifyMsg`： `4 → 8`
 *  - `SsoGetGroupMsg`：       `3 → 6`
 *  - `SsoGetGroupSysMsg`：    `6`（rsp.3 = 群号）
 *  - `SsoGetGroupMsgBySeqs`： `4`
 *  - `SsoGetC2cMsg`：         `7`（rsp.4 = peer_uid）
 *  - `SsoGetRoamMsg`：        `7`
 *
 * 剔除只删撤回 Message 那一段字节，其余字段（游标、普通消息、自己的撤回、未知字段）原样保留。
 * 任何一处 wire 结构不合法都放弃改写，原包交给内核，绝不产出半截数据。
 * 只有 msg_seq 能定位原消息；msg_uid、client_seq、群包外层 field 37 都不是 msg_seq，一律不用。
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

    /** 服务端主动推送，经 `onMsfPush` 进入内核。 */
    val PUSH_COMMANDS: Set<String> =
        setOf(CMD_MSG_PUSH, CMD_INFO_SYNC_PUSH, CMD_GROUP_MSG_PUSH, CMD_C2C_MSG_PUSH)

    /** 同步与漫游回包，经 `onSendSSOReply` 进入内核。 */
    val SSO_REPLY_COMMANDS: Set<String> =
        setOf(
            CMD_SSO_SYNC_PUSH_NOTIFY_MSG,
            CMD_SSO_GET_GROUP_MSG,
            CMD_SSO_GET_GROUP_SYS_MSG,
            CMD_SSO_GET_GROUP_MSG_BY_SEQS,
            CMD_SSO_GET_C2C_MSG,
            CMD_SSO_GET_ROAM_MSG,
        )

    /** 翻看历史时的漫游拉取：仍要拦截撤回，但只为本机确有原消息的撤回插提示，避免翻旧记录刷屏。 */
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

    enum class Kind { C2C, GROUP }

    /**
     * 一次对方撤回。
     *
     * [peerUid] 是会话身份：私聊为对方 `u_` uid，群聊为群号。
     * [messageSeqs] 是能定位原消息的 msg_seq，按包内顺序去重；拿不到时为空，提示不带跳转。
     * [fingerprint] 只由 Message 字节决定：同一撤回经在线推送和离线同步各来一次时，只提示一次。
     */
    data class RecallPush(
        val kind: Kind,
        val operatorUid: String,
        val peerUid: String,
        val messageSeqs: List<Long>,
        val fingerprint: String,
    ) {
        val chatType: Int
            get() = if (kind == Kind.GROUP) NtMsgAccess.CHAT_TYPE_GROUP else NtMsgAccess.CHAT_TYPE_C2C
    }

    /** 改写后的载荷与被剔除的对方撤回。 */
    class Filtered(val payload: ByteArray, val recalls: List<RecallPush>)

    /**
     * 剔除 [proto] 中所有对方撤回；没有可剔除的撤回、命令无关或结构不合法时返回 null（原包放行）。
     *
     * [selfUid] 为空表示还不知道本机 uid：此时所有撤回都按对方撤回拦截，
     * 宁可把自己的撤回在本机多保留一次，也不漏拦对方的撤回。
     */
    fun filter(cmd: String, proto: ByteArray, selfUid: String): Filtered? {
        if (proto.isEmpty()) return null
        val recalls = ArrayList<RecallPush>()
        val payload =
            try {
                when (cmd) {
                    CMD_MSG_PUSH -> filterMsgPush(proto, selfUid, recalls)
                    CMD_INFO_SYNC_PUSH -> filterInfoSync(proto, selfUid, recalls)
                    CMD_GROUP_MSG_PUSH, CMD_SSO_GET_GROUP_MSG ->
                        filterContainer(proto, 0, proto.size, 3, NodeSpec.GROUP_NODE, selfUid, recalls)
                    CMD_C2C_MSG_PUSH ->
                        filterContainer(proto, 0, proto.size, 3, NodeSpec.C2C_PUSH_NODE, selfUid, recalls)
                    CMD_SSO_SYNC_PUSH_NOTIFY_MSG ->
                        filterContainer(proto, 0, proto.size, 4, NodeSpec.C2C_SYNC_NODE, selfUid, recalls)
                    CMD_SSO_GET_GROUP_SYS_MSG -> filterNode(proto, 0, proto.size, NodeSpec.GROUP_NODE, selfUid, recalls)
                    CMD_SSO_GET_GROUP_MSG_BY_SEQS -> filterNode(proto, 0, proto.size, NodeSpec.MSG_LIST_4, selfUid, recalls)
                    CMD_SSO_GET_C2C_MSG -> filterNode(proto, 0, proto.size, NodeSpec.C2C_ROAM_RSP, selfUid, recalls)
                    CMD_SSO_GET_ROAM_MSG -> filterNode(proto, 0, proto.size, NodeSpec.MSG_LIST_7, selfUid, recalls)
                    else -> null
                }
            } catch (_: IllegalArgumentException) {
                null
            } ?: return null
        return Filtered(payload, recalls)
    }

    /**
     * `MsgPush` 只有一条 Message。需要回执（need_ack = 3 非零且带 ack_data = 4）时保留外层回执字段，
     * 去掉 Message(1)、push_notify(5)、msg_notify_item(7)：内核照常回 `SsoPushAck`，服务端不会重推，
     * 而没有 Message 的包不会进入消息处理。不需要回执时返回空载荷，内核按空包丢弃。
     */
    private fun filterMsgPush(proto: ByteArray, selfUid: String, recalls: MutableList<RecallPush>): ByteArray? {
        var message: WireField? = null
        var needAck = false
        var hasAckData = false
        scanWire(proto, 0, proto.size) { field ->
            when {
                field.number == 1 && field.wire == 2 -> message = field
                field.number == 3 && field.wire == 0 && field.value != 0L -> needAck = true
                field.number == 4 && field.wire == 2 && field.end > field.valueStart -> hasAckData = true
            }
        }
        val raw = message ?: return null
        val recall = inspectMessage(proto, raw.valueStart, raw.end, containerGroupCode = null) ?: return null
        if (!isPeerRecall(recall, selfUid)) return null
        recalls.add(recall)
        if (!needAck || !hasAckData) return ByteArray(0)
        val out = ByteArrayOutputStream(proto.size)
        scanWire(proto, 0, proto.size) { field ->
            val stripped =
                (field.number == 1 && field.wire == 2) ||
                    (field.number == 5 && field.wire == 0) ||
                    (field.number == 7 && field.wire == 2)
            if (!stripped) out.write(proto, field.start, field.end - field.start)
        }
        return out.toByteArray()
    }

    /**
     * `InfoSyncPush` 并列携带群（7）与私聊（8）两棵子树。一棵子树结构异常只放弃这一棵，
     * 另一棵照常过滤；外层字段本身不合法则整包放行。
     */
    private fun filterInfoSync(buf: ByteArray, selfUid: String, recalls: MutableList<RecallPush>): ByteArray? {
        val out = ByteArrayOutputStream(buf.size)
        var copied = 0
        var changed = false
        scanWire(buf, 0, buf.size) { field ->
            if (field.wire != 2 || (field.number != 7 && field.number != 8)) return@scanWire
            val subtree = ArrayList<RecallPush>()
            val replacement =
                try {
                    if (field.number == 7) {
                        filterContainer(buf, field.valueStart, field.end, 3, NodeSpec.GROUP_NODE, selfUid, subtree)
                    } else {
                        filterContainer(buf, field.valueStart, field.end, 4, NodeSpec.C2C_SYNC_NODE, selfUid, subtree)
                    }
                } catch (_: IllegalArgumentException) {
                    null
                } ?: return@scanWire
            recalls.addAll(subtree)
            out.write(buf, copied, field.tagEnd - copied)
            writeVarint(out, replacement.size.toLong())
            out.write(replacement)
            copied = field.end
            changed = true
        }
        if (!changed) return null
        out.write(buf, copied, buf.size - copied)
        return out.toByteArray()
    }

    /**
     * 节点形态：Message 所在字段，以及节点自身携带的会话身份。
     * 节点给出会话身份时，只剔除属于该会话的撤回，避免把串到别的会话里的同类消息删掉。
     */
    private enum class NodeSpec(
        val msgField: Int,
        val fallbackMsgField: Int = -1,
        val groupCodeField: Int = -1,
        val peerField: Int = -1,
        val fallbackPeerField: Int = -1,
    ) {
        GROUP_NODE(msgField = 6, groupCodeField = 3),
        C2C_SYNC_NODE(msgField = 8, peerField = 2),
        C2C_PUSH_NODE(msgField = 7, fallbackMsgField = 8, peerField = 4, fallbackPeerField = 2),
        C2C_ROAM_RSP(msgField = 7, peerField = 4),
        MSG_LIST_4(msgField = 4),
        MSG_LIST_7(msgField = 7),
    }

    /** 对 [containerField] 的每个节点调用 [filterNode]，节点无改动时保留原字节。 */
    private fun filterContainer(
        buf: ByteArray,
        start: Int,
        end: Int,
        containerField: Int,
        spec: NodeSpec,
        selfUid: String,
        recalls: MutableList<RecallPush>,
    ): ByteArray? {
        val out = ByteArrayOutputStream(end - start)
        var copied = start
        var changed = false
        scanWire(buf, start, end) { field ->
            if (field.number != containerField || field.wire != 2) return@scanWire
            val replacement = filterNode(buf, field.valueStart, field.end, spec, selfUid, recalls) ?: return@scanWire
            out.write(buf, copied, field.tagEnd - copied)
            writeVarint(out, replacement.size.toLong())
            out.write(replacement)
            copied = field.end
            changed = true
        }
        if (!changed) return null
        out.write(buf, copied, end - copied)
        return out.toByteArray()
    }

    private fun filterNode(
        buf: ByteArray,
        start: Int,
        end: Int,
        spec: NodeSpec,
        selfUid: String,
        recalls: MutableList<RecallPush>,
    ): ByteArray? {
        var groupCode: Long? = null
        var peer: String? = null
        var primaryPeer = false
        scanWire(buf, start, end) { field ->
            if (field.number == spec.groupCodeField && field.wire == 0 && field.value > 0) groupCode = field.value
            val isPrimary = field.number == spec.peerField && field.wire == 2
            val isFallback = !primaryPeer && field.number == spec.fallbackPeerField && field.wire == 2
            if (isPrimary || isFallback) {
                // 临时会话的 peer_uid 可能是空串：视为节点没给会话身份，不据此跳过整个节点。
                val text = String(buf, field.valueStart, field.end - field.valueStart, Charsets.UTF_8)
                if (text.isNotEmpty()) {
                    peer = text
                    if (isPrimary) primaryPeer = true
                }
            }
        }
        val out = ByteArrayOutputStream(end - start)
        var copied = start
        var changed = false
        scanWire(buf, start, end) { field ->
            val isMsg = field.wire == 2 &&
                (field.number == spec.msgField || (spec.fallbackMsgField > 0 && field.number == spec.fallbackMsgField))
            if (!isMsg) return@scanWire
            val recall = inspectMessage(buf, field.valueStart, field.end, groupCode) ?: return@scanWire
            if (!isPeerRecall(recall, selfUid) || !belongsToNode(recall, groupCode, peer)) return@scanWire
            out.write(buf, copied, field.start - copied)
            copied = field.end
            changed = true
            recalls.add(recall)
        }
        if (!changed) return null
        out.write(buf, copied, end - copied)
        return out.toByteArray()
    }

    /** 节点给出了群号或 peer 时，撤回必须属于同一会话；节点没有会话身份时不做限制。 */
    private fun belongsToNode(recall: RecallPush, groupCode: Long?, peer: String?): Boolean {
        val nodeIdentity = groupCode?.toString() ?: peer ?: return true
        return when (recall.kind) {
            Kind.GROUP -> recall.peerUid == nodeIdentity
            // 私聊节点的 peer 是对方 uid；对方撤回时 operator 就是对方。
            Kind.C2C -> peer != null && recall.peerUid == peer && recall.operatorUid == peer
        }
    }

    /**
     * 自己的撤回放行，其余都算对方撤回。不知道本机 uid 时一律按对方撤回处理（见 [filter]）。
     * 群里机器人或系统撤回可能没有 `u_` 操作者，也算对方撤回。
     */
    internal fun isPeerRecall(recall: RecallPush, selfUid: String): Boolean =
        selfUid.isEmpty() || recall.operatorUid != selfUid

    /** 解析一条 Message，是撤回时返回其内容，否则返回 null。 */
    internal fun inspectMessage(buf: ByteArray, start: Int, end: Int, containerGroupCode: Long?): RecallPush? {
        var type: Long? = null
        var subType: Long? = null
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
                field.number == 2 && field.wire == 2 -> scanWire(buf, field.valueStart, field.end) { head ->
                    if (head.wire == 0 && head.number == 1) type = head.value
                    if (head.wire == 0 && head.number == 2) subType = head.value
                }
                field.number == 3 && field.wire == 2 -> scanWire(buf, field.valueStart, field.end) { body ->
                    if (body.number == 2 && body.wire == 2) {
                        contentStart = body.valueStart
                        contentEnd = body.end
                    }
                }
            }
        }
        if (contentStart < 0) return null
        val fingerprint = fingerprint(buf, start, end)
        return when {
            type == 528L && (subType == 138L || subType == 139L) ->
                c2cRecall(buf, contentStart, contentEnd, routingStart, routingEnd, fingerprint)
            type == 732L && (subType == 17L || subType == 16L) ->
                groupRecall(buf, contentStart, contentEnd, routingStart, routingEnd, containerGroupCode, fingerprint, subType == 16L)
            else -> null
        }
    }

    /**
     * 第一条 MsgInfo 的 from_uid 就是撤回者，它和 to_uid 共同确定会话；
     * 后续条目必须与第一条方向完全一致，seq 才算这个会话的。
     */
    private fun c2cRecall(
        buf: ByteArray,
        start: Int,
        end: Int,
        routingStart: Int,
        routingEnd: Int,
        fingerprint: String,
    ): RecallPush? {
        var from: String? = null
        var to: String? = null
        val seqs = LinkedHashSet<Long>()
        scanWire(buf, start, end) { info ->
            if (info.number != 1 || info.wire != 2) return@scanWire
            var entryFrom = ""
            var entryTo = ""
            var seq = 0L
            scanWire(buf, info.valueStart, info.end) { field ->
                when {
                    field.number == 1 && field.wire == 2 -> entryFrom = field.text(buf)
                    field.number == 2 && field.wire == 2 -> entryTo = field.text(buf)
                    field.number == 20 && field.wire == 0 -> seq = field.value
                }
            }
            if (from == null) {
                from = entryFrom
                to = entryTo
            }
            if (entryFrom == from && entryTo == to && entryFrom.isNotEmpty() && entryTo.isNotEmpty() && seq > 0) seqs.add(seq)
        }
        val operator = from?.takeIf { NtMsgAccess.isUid(it) }
            ?: routingString(buf, routingStart, routingEnd, 2)?.takeIf { NtMsgAccess.isUid(it) }
            ?: return null
        // 对方撤回：会话就是撤回者本人。自己撤回时会话是对方，但自己的撤回不会被剔除，peer 只用于对方撤回。
        return RecallPush(Kind.C2C, operator, operator, seqs.toList(), fingerprint)
    }

    private fun groupRecall(
        buf: ByteArray,
        start: Int,
        end: Int,
        routingStart: Int,
        routingEnd: Int,
        containerGroupCode: Long?,
        fingerprint: String,
        strict: Boolean,
    ): RecallPush? {
        val body =
            (if (end - start > GROUP_CONTENT_PREFIX) parseGroupBody(buf, start + GROUP_CONTENT_PREFIX, end) else null)
                ?: (if (!strict) parseGroupBody(buf, start, end) else null)
                ?: return null
        val groupCode = body.groupCode
            ?: routingGroupCode(buf, routingStart, routingEnd)
            ?: containerGroupCode
            ?: return null
        return RecallPush(Kind.GROUP, body.operator, groupCode.toString(), body.seqs, fingerprint)
    }

    private class GroupBody(val groupCode: Long?, val operator: String, val seqs: List<Long>)

    /** op_type 必须是 7 且带 msg_recall；没有 `u_` 操作者时至少要有一个正的 msg_seq。 */
    private fun parseGroupBody(buf: ByteArray, start: Int, end: Int): GroupBody? {
        var op: Long? = null
        var groupCode: Long? = null
        var hasRecall = false
        var operator = ""
        val seqs = LinkedHashSet<Long>()
        try {
            scanWire(buf, start, end) { field ->
                when {
                    field.number == 1 && field.wire == 0 -> op = field.value
                    field.number == 4 && field.wire == 0 && field.value > 0 -> groupCode = field.value
                    field.number == 11 && field.wire == 2 -> {
                        hasRecall = true
                        scanWire(buf, field.valueStart, field.end) { info ->
                            if (info.number == 1 && info.wire == 2) operator = info.text(buf)
                            if (info.number == 3 && info.wire == 2) {
                                scanWire(buf, info.valueStart, info.end) { entry ->
                                    if (entry.number == 1 && entry.wire == 0 && entry.value > 0) seqs.add(entry.value)
                                }
                            }
                        }
                    }
                }
            }
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (op != GROUP_OP_TYPE_RECALL || !hasRecall) return null
        if (!NtMsgAccess.isUid(operator) && seqs.isEmpty()) return null
        return GroupBody(groupCode, operator, seqs.toList())
    }

    private fun routingString(buf: ByteArray, start: Int, end: Int, number: Int): String? {
        if (start < 0) return null
        var value: String? = null
        runCatching {
            scanWire(buf, start, end) { field -> if (field.number == number && field.wire == 2) value = field.text(buf) }
        }
        return value
    }

    /** routing_head.group(8).group_code(1)。 */
    private fun routingGroupCode(buf: ByteArray, start: Int, end: Int): Long? {
        if (start < 0) return null
        var code: Long? = null
        runCatching {
            scanWire(buf, start, end) { field ->
                if (field.number == 8 && field.wire == 2) {
                    scanWire(buf, field.valueStart, field.end) { group ->
                        if (group.number == 1 && group.wire == 0 && group.value > 0) code = group.value
                    }
                }
            }
        }
        return code
    }

    private fun fingerprint(buf: ByteArray, start: Int, end: Int): String {
        var hash = 1
        for (i in start until end) hash = 31 * hash + buf[i]
        return "${end - start}:$hash"
    }

    private class WireField(
        val number: Int,
        val wire: Int,
        val start: Int,
        val tagEnd: Int,
        val valueStart: Int,
        val end: Int,
        val value: Long,
    ) {
        fun text(buf: ByteArray): String = String(buf, valueStart, end - valueStart, Charsets.UTF_8)
    }

    /** 严格遍历 [start, end) 内的顶层字段；任何截断或非法 wire 都抛 [IllegalArgumentException]。 */
    private inline fun scanWire(buf: ByteArray, start: Int, end: Int, visit: (WireField) -> Unit) {
        var pos = start
        while (pos < end) {
            val fieldStart = pos
            val tag = readVarint(buf, pos, end)
            pos = varintEndOf(buf, pos)
            val number = tag ushr 3
            require(number in 1..0x1fffffffL) { "invalid tag" }
            val wire = (tag and 7).toInt()
            val tagEnd = pos
            var value = 0L
            val valueStart: Int
            when (wire) {
                0 -> {
                    valueStart = pos
                    value = readVarint(buf, pos, end)
                    pos = varintEndOf(buf, pos)
                }
                1, 5 -> {
                    valueStart = pos
                    val size = if (wire == 1) 8 else 4
                    require(end - pos >= size) { "truncated fixed field" }
                    pos += size
                }
                2 -> {
                    val length = readVarint(buf, pos, end)
                    pos = varintEndOf(buf, pos)
                    require(length in 0..(end - pos).toLong()) { "invalid length" }
                    valueStart = pos
                    pos += length.toInt()
                }
                else -> throw IllegalArgumentException("unsupported wire type")
            }
            visit(WireField(number.toInt(), wire, fieldStart, tagEnd, valueStart, pos, value))
        }
    }

    /** 读取 [start] 处的 varint；截断或超过 64 位时抛 [IllegalArgumentException]。 */
    private fun readVarint(buf: ByteArray, start: Int, end: Int): Long {
        var value = 0L
        for (index in 0..9) {
            val pos = start + index
            require(pos < end) { "truncated varint" }
            val byte = buf[pos].toInt() and 0xff
            require(index < 9 || byte <= 1) { "varint overflow" }
            value = value or ((byte and 0x7f).toLong() shl (index * 7))
            if (byte and 0x80 == 0) return value
        }
        throw IllegalArgumentException("varint overflow")
    }

    /** [start] 处 varint 之后的位置；只在 [readVarint] 已校验过同一位置后调用。 */
    private fun varintEndOf(buf: ByteArray, start: Int): Int {
        var pos = start
        while (buf[pos].toInt() and 0x80 != 0) pos++
        return pos + 1
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var n = value
        while (n >= 0x80) {
            out.write(((n and 0x7f) or 0x80).toInt())
            n = n ushr 7
        }
        out.write(n.toInt())
    }
}
