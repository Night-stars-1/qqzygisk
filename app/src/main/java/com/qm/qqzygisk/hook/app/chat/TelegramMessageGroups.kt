package com.qm.qqzygisk.hook.app.chat

import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import com.qm.qqzygisk.R
import com.qm.qqzygisk.hook.app.hooker.TelegramChatHooker
import com.qm.qqzygisk.hook.utils.Log
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

/** 只在当前聊天列表的相邻行之间分组。消息绑定顺序与屏幕顺序不一定相同。 */
internal object TelegramMessageGroups {
    // QQ 9.3.75 的收、发 TemplateLayout 共用这些槽位。只操作原生外层，不替换头像及昵称的触摸目标。
    private const val AVATAR = 0x7f0a4d67
    private const val NAME = 0x7f0a4ffb
    private const val BUBBLE = 0x7f0a17de
    private const val TIMESTAMP = 0x7f0a4da4
    private const val TOP_TIP = 0x7f0a4da6
    private val scheduled = WeakHashMap<ViewTreeObserver, PendingGroups>()
    private val lastGroups = WeakHashMap<View, Grouping>()
    private var warned = false

    // 仅记住这一行上次显示的群消息身份和两个相邻状态，不持有消息对象或视图。
    private data class Grouping(val peer: String, val messageId: Long, val before: Boolean, val after: Boolean)

    fun bind(row: View, item: Any, outgoing: Boolean, onGroup: (Boolean, Boolean) -> Unit) {
        clear(row)
        if (!TelegramChatHooker.enabled()) return
        if (row !is ViewGroup || row.javaClass.name != "com.tencent.qqnt.aio.holder.template.TemplateLayout") return
        val record = NtMsgAccess.invokeNoArg(item, "getMsgRecord") ?: return
        val type = NtMsgAccess.asInt(NtMsgAccess.invokeNoArg(record, "getChatType")) ?: return
        if (!TelegramChatHooker.supports(type)) return
        val elements = NtMsgAccess.invokeNoArg(record, "getElements") as? List<*> ?: return
        if (elements.isEmpty()) return
        for (element in elements) {
            val kind = NtMsgAccess.invokeNoArg(element ?: return, "getElementType") ?: return
            if (kind == 8) return // QQ 系统提示不参与分组。
        }
        val avatar = row.slot(AVATAR) as? FrameLayout ?: return
        val name = row.slot(NAME) as? FrameLayout ?: return
        val bubble = row.slot(BUBBLE) ?: return
        if (bubble.javaClass.simpleName != "BubbleLayoutCompatPress") return
        val messageId = if (!outgoing && type == NtMsgAccess.CHAT_TYPE_GROUP) {
            NtMsgAccess.asLong(NtMsgAccess.invokeNoArg(item, "getMsgId")) ?: 0L
        } else 0L
        val state = Row(row, avatar, name, bubble, type, record, messageId, outgoing, onGroup)
        row.setTag(R.id.qqz_telegram_group, state)
        row.addOnAttachStateChangeListener(state)
        row.addOnLayoutChangeListener(state)
        state.prepare()
        if (row.isAttachedToWindow) schedule(row)
    }

    fun clear(row: View) {
        val state = row.state() ?: return
        row.setTag(R.id.qqz_telegram_group, null)
        row.removeOnAttachStateChangeListener(state)
        row.removeOnLayoutChangeListener(state)
        state.restore()
        if (row.isAttachedToWindow) schedule(row)
    }

    private fun View.state() = getTag(R.id.qqz_telegram_group) as? Row

    private fun ViewGroup.slot(id: Int): View? {
        for (i in 0 until childCount) getChildAt(i).let { if (it.id == id) return it }
        return null
    }

    /** RecyclerView 重绑时行可能临时没有 parent，等这一轮布局结束再取所属列表。 */
    private fun schedule(row: View) {
        val observer = row.viewTreeObserver
        val pending = scheduled.getOrPut(observer) {
            PendingGroups().also { batch ->
                observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    private var remeasuring = false

                    override fun onPreDraw(): Boolean {
                        // 首次进入或相邻消息发生变化时，昵称的显隐可能改变整行高度。
                        // 只在这种情况下等一次重新布局，避免把错误的列表位置画到屏幕上。
                        val resized = TelegramChatHooker.enabled() && batch.apply()
                        if (resized && !remeasuring) {
                            remeasuring = true
                            return false
                        }
                        if (observer.isAlive) observer.removeOnPreDrawListener(this)
                        scheduled.remove(observer)
                        return true
                    }
                })
            }
        }
        (row.parent as? ViewGroup)?.let { pending.lists.add(it) }
        pending.rows.add(row)
    }

    private class PendingGroups {
        val rows: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())
        val lists: MutableSet<ViewGroup> = Collections.newSetFromMap(WeakHashMap())

        fun apply(): Boolean {
            for (row in rows) (row.parent as? ViewGroup)?.let(lists::add)
            var resized = false
            for (list in lists) if (list.isAttachedToWindow && updateGroups(list)) resized = true
            return resized
        }
    }

    private fun updateGroups(list: ViewGroup): Boolean =
        runCatching {
            // 保留灰条、其他未接管行作为间隔，不能把它们两侧的同一发送者误合并。
            val views = (0 until list.childCount).map { list.getChildAt(it) }.sortedBy { it.top }
            var before = false
            var resized = false
            for (i in views.indices) {
                val current = views[i].state()
                val after = current != null && current.joins(views.getOrNull(i + 1)?.state())
                if (current?.applyGroup(before, after) == true) resized = true
                before = after
            }
            resized
        }.getOrElse {
            if (!warned) {
                warned = true
                Log.warn("聊天连续消息分组失败", it)
            }
            false
        }

    private class Row(
        val row: ViewGroup,
        val avatar: FrameLayout,
        val name: FrameLayout,
        val bubble: View,
        val type: Int,
        record: Any,
        private val messageId: Long,
        val outgoing: Boolean,
        val onGroup: (Boolean, Boolean) -> Unit,
    ) : View.OnAttachStateChangeListener, View.OnLayoutChangeListener {
        private val group = type == NtMsgAccess.CHAT_TYPE_GROUP
        private val peer = id(record, "getPeerUid", "getPeerUin")
        private val sender = id(record, "getSenderUid", "getSenderUin")
        private val time = NtMsgAccess.asLong(NtMsgAccess.invokeNoArg(record, "getMsgTime"))
            ?.let { if (it > 100_000_000_000L) it / 1000 else it } ?: 0L
        private val divider: Boolean
            get() = row.slot(TIMESTAMP).shown() || row.slot(TOP_TIP).shown()

        private fun View?.shown() = this != null && visibility == View.VISIBLE && height > 0
        private val originalAvatar = avatar.visibility
        private val originalWidth = avatar.layoutParams.width
        private val originalHeight = avatar.layoutParams.height
        private val originalOffset = avatar.translationY
        private val originalName = name.visibility
        private val showAvatar = group && !outgoing && originalAvatar == View.VISIBLE
        private val showName = group && !outgoing && originalName == View.VISIBLE
        private var previous: Boolean? = null
        private var following = false
        private val position: Int
            get() = NtMsgAccess.asInt(NtMsgAccess.invokeNoArg(row.layoutParams, "getViewLayoutPosition")) ?: -1

        fun joins(next: Row?): Boolean {
            if (next == null || type != next.type || outgoing != next.outgoing ||
                time <= 0L || next.time - time !in 0L..300L || next.divider
            ) return false
            // 设备会话从本地恢复时可能缺少账号字段。同一列表里，发出的消息都来自自己。
            if (NtMsgAccess.isSupportedChat(type) && (peer == null || peer != next.peer)) return false
            if (!outgoing && (sender == null || sender != next.sender)) return false
            // QQ 恢复聊天时 Adapter 可能尚未就绪，按当前屏幕的布局位置判断相邻关系。
            val current = position
            val other = next.position
            if (current >= 0 && other >= 0) return abs(other - current) == 1
            return row.isLaidOut && next.row.isLaidOut && row.height > 0 && next.row.height > 0 &&
                row.bottom == next.row.top
        }

        fun prepare() {
            // QQ 入场动画后会重复绑定可见行。首轮测量就使用同一消息的已知分组。
            val last = lastGroups.remove(row)?.takeIf { it.peer == peer && it.messageId == messageId }
            applyGroup(last?.before == true, last?.after == true)
        }

        fun applyGroup(before: Boolean, after: Boolean): Boolean {
            if (previous == before && following == after) return false
            val resized = (showName && previous != before) || (showAvatar && following != after)
            previous = before
            following = after
            if (messageId != 0L && peer != null && (before || after)) {
                lastGroups[row] = Grouping(peer, messageId, before, after)
            } else {
                lastGroups.remove(row)
            }
            // 发送方和私聊仅留下原有边距。ConstraintLayout 的 0 表示 match-constraint，使用 1px 收起。
            if (originalAvatar != View.GONE) {
                // 组内非末行保留头像占位宽度，去掉其高度，避免短气泡下面多出一截空白。
                sizeAvatar(if (showAvatar) originalWidth else 1, if (showAvatar && !after) originalHeight else 1)
                avatar.visibility = if (showAvatar && !after) View.VISIBLE else View.INVISIBLE
            }
            name.visibility = if (showName && !before) View.VISIBLE else View.GONE
            alignAvatar()
            onGroup(before, after)
            return resized && row.isLayoutRequested
        }

        private fun sizeAvatar(width: Int, height: Int) {
            val params = avatar.layoutParams
            if (params.width == width && params.height == height) return
            params.width = width
            params.height = height
            avatar.requestLayout()
        }

        private fun alignAvatar() {
            if (showAvatar && !following && avatar.height > 0) {
                avatar.translationY = originalOffset + (bubble.bottom - avatar.bottom).coerceAtLeast(0)
            }
        }

        fun restore() {
            avatar.visibility = originalAvatar
            avatar.translationY = originalOffset
            if (originalAvatar != View.GONE) sizeAvatar(originalWidth, originalHeight)
            name.visibility = originalName
        }

        override fun onViewAttachedToWindow(v: View) = schedule(row)
        override fun onViewDetachedFromWindow(v: View) = schedule(row)

        override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, oldL: Int, oldT: Int, oldR: Int, oldB: Int) {
            alignAvatar()
            // 同位置重绑也会重新创建气泡背景，仍须在显示前恢复分组。
            if (v.isAttachedToWindow) schedule(row)
        }
    }

    private fun id(record: Any, uid: String, uin: String): String? =
        (NtMsgAccess.invokeNoArg(record, uid) as? String)?.takeIf { it.isNotBlank() && it != "0" }
            ?: NtMsgAccess.asLong(NtMsgAccess.invokeNoArg(record, uin))?.takeIf { it > 0 }?.toString()
}
