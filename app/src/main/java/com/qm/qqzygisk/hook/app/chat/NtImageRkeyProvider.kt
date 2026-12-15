package com.qm.qqzygisk.hook.app.chat

import android.os.SystemClock
import androidx.core.net.toUri
import com.highcapable.kavaref.KavaRef.Companion.resolve
import com.qm.qqzygisk.hook.app.data.HostData.appClassLoader
import com.qm.qqzygisk.hook.utils.Log
import io.github.nightstars1.hookbridge.hook
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

internal object NtImageRkeyProvider {
    private const val RKEY_SERVICE_COMMAND = "OidbSvcTrpcTcp.0x9067_202"

    private const val HOST = "multimedia.nt.qq.com.cn"
    private const val PRIVATE = 10
    private const val GROUP = 20
    private const val DEFAULT_TTL_SECONDS = 25 * 60L

    private class Ticket(val parameter: String, val expiresAt: Long, val owner: String?)
    private val tickets = ConcurrentHashMap<Int, Ticket>()
    private var lastResponse = WeakReference<Any>(null)
    private var hooked = false

    @Synchronized
    fun installHook() {
        if (hooked || currentProcessName().contains(':')) return

        val fromType = Class.forName(
            "com.tencent.qphone.base.remote.FromServiceMsg",
            false,
            appClassLoader,
        )
        fromType.resolve().firstMethod { name = "getServiceCmd" }.hook {
            after {
                if (result != RKEY_SERVICE_COMMAND) return@after
                val fromServiceMsg = instance ?: return@after
                runCatching { applyFromServiceMsg(fromServiceMsg) }.onFailure {
                    Log.error("捕获 NT 图片 rkey 失败", it)
                }
            }
        }
        hooked = true
        Log.debug("已挂钩 FromServiceMsg.getServiceCmd process=${currentProcessName()}")
    }

    private fun originalUrl(origin: String): String? = when {
        origin.startsWith("https://") || origin.startsWith("http://") -> origin
        origin.startsWith("/download") -> "https://$HOST$origin"
        origin.startsWith("/") -> "https://gchat.qpic.cn$origin"
        else -> null
    }

    /** 仅替换 QQ 图片下载地址的授权字段，保留 fileid 等参数的原始编码。 */
    fun url(origin: String): String? {
        val original = originalUrl(origin) ?: return null
        val uri = original.toUri()
        if (uri.scheme != "https" || uri.encodedAuthority != HOST || uri.path != "/download") return original
        val type = when (uri.getQueryParameter("appid")) {
            "1406" -> PRIVATE
            "1407" -> GROUP
            else -> return original
        }
        val query = uri.encodedQuery.orEmpty().split('&').filter { it.isNotEmpty() }
        val ticket = tickets[type]
        if (ticket == null || ticket.expiresAt <= SystemClock.elapsedRealtime() ||
            (ticket.owner != null && ticket.owner != NtMsgAccess.selfUin())
        ) {
            // 消息也可能自带新的授权。缺少授权或只有已失效的旧值时，交给 QQ 按消息下载。
            val embedded = query.firstOrNull { it.startsWith("rkey=") && it.length > 5 }
            return original.takeIf { embedded != null && embedded != ticket?.parameter }
        }
        val updated = query.filterNot { it.substringBefore('=') == "rkey" } + ticket.parameter
        return uri.buildUpon().encodedQuery(updated.joinToString("&")).build().toString()
    }

    @Synchronized
    private fun applyFromServiceMsg(fromServiceMsg: Any) {
        // getServiceCmd 会为同一份回包调用多次，重复处理不能延长有效期。
        if (lastResponse.get() === fromServiceMsg) return
        val result = NtMsgAccess.asInt(NtMsgAccess.invokeNoArg(fromServiceMsg, "getResultCode"))
        if (result != null && result != 0 && result != 1000) return
        val buffer = NtMsgAccess.invokeNoArg(fromServiceMsg, "getWupBuffer") as? ByteArray ?: return
        if (buffer.isEmpty()) return
        val owner = NtMsgAccess.invokeNoArg(fromServiceMsg, "getUin")?.toString()
            ?.takeIf { it.isNotBlank() && it != "0" }
        val response = lengthDelimitedFields(unpackWupBuffer(buffer), 4).firstOrNull() ?: return
        val download = lengthDelimitedFields(response, 4).firstOrNull() ?: return
        val entries = lengthDelimitedFields(download, 1)
        entries.forEachIndexed { index, entry ->
            val fields = LongArray(6)
            val raw = lengthDelimitedFields(entry, 1, fields).firstOrNull() ?: return@forEachIndexed
            val value = raw.toString(Charsets.UTF_8).trimEnd('\u0000').substringAfter("rkey=", "")
                .substringBefore('&').takeIf { it.isNotBlank() } ?: return@forEachIndexed
            // 按服务端标明的类型分别更新，兼容仅返回其中一种的情况。旧版无类型时才按顺序匹配。
            val type = when (fields[5].toInt()) {
                PRIVATE, GROUP -> fields[5].toInt()
                0 -> {
                    if (entries.size != 2) return@forEachIndexed
                    if (index == 0) PRIVATE else GROUP
                }
                else -> return@forEachIndexed
            }
            val ttl = fields[2].takeIf { it in 1..604800L } ?: DEFAULT_TTL_SECONDS
            val created = fields[3].takeIf { it in 1_000_000_000L..9_999_999_999L }
                ?: fields[4].takeIf { it in 1_000_000_000L..9_999_999_999L }
            // 用签发时间扣除已消耗的有效期。之后只比较单调时钟，提前留出下载时间。
            val age = created?.let { (NtMsgAccess.serviceTimeMillis() / 1000 - it).coerceAtLeast(0) } ?: 0
            val remaining = ttl - age - 15
            Log.debug("NT 图片授权 type=$type ttl=$ttl remaining=$remaining")
            if (remaining > 0) {
                tickets[type] = Ticket("rkey=$value", SystemClock.elapsedRealtime() + remaining * 1000, owner)
            }
        }
        lastResponse = WeakReference(fromServiceMsg)
    }

    private fun currentProcessName(): String =
        runCatching { android.app.Application.getProcessName() }.getOrNull().orEmpty()

    private fun unpackWupBuffer(buffer: ByteArray): ByteArray =
        if (buffer.size >= 4 && buffer[0].toInt() == 0) {
            buffer.copyOfRange(4, buffer.size)
        } else {
            buffer
        }

    private fun lengthDelimitedFields(
        data: ByteArray,
        fieldNumber: Int,
        numbers: LongArray? = null,
    ): List<ByteArray> {
        val values = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < data.size) {
            val tag = readVarint(data, offset)
            offset = tag.nextOffset
            check(tag.value != 0L) { "无效的 protobuf tag" }

            when ((tag.value and 7).toInt()) {
                0 -> {
                    val number = readVarint(data, offset)
                    val field = (tag.value ushr 3).toInt()
                    if (numbers != null && field in numbers.indices) numbers[field] = number.value
                    offset = number.nextOffset
                }

                1 -> {
                    offset = checkedOffset(offset, 8, data.size)
                }

                2 -> {
                    val lengthValue = readVarint(data, offset)
                    offset = lengthValue.nextOffset
                    check(lengthValue.value <= Int.MAX_VALUE) { "protobuf 字段过大" }
                    val endOffset = checkedOffset(offset, lengthValue.value.toInt(), data.size)
                    if ((tag.value ushr 3).toInt() == fieldNumber) {
                        values += data.copyOfRange(offset, endOffset)
                    }
                    offset = endOffset
                }

                5 -> {
                    offset = checkedOffset(offset, 4, data.size)
                }

                else -> {
                    error("不支持的 protobuf wire type: ${tag.value and 7}")
                }
            }
        }
        return values
    }

    private fun checkedOffset(
        offset: Int,
        byteCount: Int,
        size: Int,
    ): Int {
        check(byteCount >= 0 && offset <= size - byteCount) { "protobuf 字段被截断" }
        return offset + byteCount
    }

    private fun readVarint(
        data: ByteArray,
        startOffset: Int,
    ): Varint {
        var offset = startOffset
        var value = 0L
        var shift = 0
        while (offset < data.size && shift < Long.SIZE_BITS) {
            val current = data[offset++].toInt() and 0xff
            value = value or ((current and 0x7f).toLong() shl shift)
            if (current and 0x80 == 0) return Varint(value, offset)
            shift += 7
        }
        error("无效的 protobuf varint")
    }

    private data class Varint(
        val value: Long,
        val nextOffset: Int,
    )
}
