package com.qm.qqzygisk.hook.app.chat

import android.graphics.Rect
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
import kotlin.math.roundToInt

/** 只在当前聊天列表的相邻行之间分组。消息绑定顺序与屏幕顺序不一定相同。 */
internal object TelegramMessageGroups {
    private val scheduled = WeakHashMap<ViewTreeObserver, PendingGroups>()
    private val lastGroups = WeakHashMap<View, Grouping>()
    private var warned = false

    // 同一条消息重绑时复用分组和额外行距，不持有消息对象或视图。
    private data class Grouping(
        val peer: String, val messageId: Long, val before: Boolean, val after: Boolean, val extraTop: Int,
    )

    fun bind(row: View, bubble: View, item: Any, outgoing: Boolean, onGroup: (Boolean, Boolean) -> Unit) {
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
        // 9.3.90 更换了资源 ID，并在头像前新增一个容器。两版收发模板中，
        // 顶部提示和时间条仍在最前面，头像、昵称仍紧邻已识别的气泡。
        val bubbleIndex = row.indexOfChild(bubble)
        if (bubbleIndex !in 5..6) return
        val topTip = row.getChildAt(0) as? FrameLayout ?: return
        val timestamp = row.getChildAt(1) as? FrameLayout ?: return
        val avatar = row.getChildAt(bubbleIndex - 2) as? FrameLayout ?: return
        val name = row.getChildAt(bubbleIndex - 1) as? FrameLayout ?: return
        val messageId = NtMsgAccess.asLong(NtMsgAccess.invokeNoArg(item, "getMsgId")) ?: 0L
        val state = Row(row, topTip, timestamp, avatar, name, bubble, type, record, messageId, outgoing, onGroup)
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

    /** RecyclerView 重绑时行可能临时没有 parent，等这一轮布局结束再取所属列表。 */
    private fun schedule(row: View) {
        val observer = row.viewTreeObserver
        val pending = scheduled.getOrPut(observer) {
            PendingGroups().also { batch ->
                observer.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                    private var remeasuring = false

                    override fun onPreDraw(): Boolean {
                        // 首次进入或相邻消息发生变化时，昵称和收发行距可能改变整行高度。
                        // 只在这种情况下等一次重新布局，避免把错误的列表位置画到屏幕上。
                        val resized = batch.apply()
                        if (resized && !remeasuring) {
                            remeasuring = true
                            return false
                        }
                        remeasuring = false
                        // RecyclerView 滚动时只移动子项，不一定触发重新绑定或布局。
                        if (batch.alignAvatars()) return true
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
        private val visible = Rect()

        fun apply(): Boolean {
            if (rows.isEmpty()) return false
            for (row in rows) (row.parent as? ViewGroup)?.let(lists::add)
            rows.clear()
            if (!TelegramChatHooker.enabled()) {
                lists.clear()
                return false
            }
            var resized = false
            for (list in lists) if (list.isAttachedToWindow && updateGroups(list)) resized = true
            return resized
        }

        // 滚动帧只读列表可见范围和已分好的组，不重复排序、反射或调整行高。
        fun alignAvatars(): Boolean {
            val iterator = lists.iterator()
            while (iterator.hasNext()) {
                val list = iterator.next()
                if (!list.isAttachedToWindow || !alignAvatars(list)) iterator.remove()
            }
            return lists.isNotEmpty()
        }

        private fun alignAvatars(list: ViewGroup): Boolean = runCatching {
            val bottom = list.scrollY + list.height - list.paddingBottom
            val edge = if (list.getLocalVisibleRect(visible)) minOf(visible.bottom, bottom) else bottom
            var tracking = false
            for (i in 0 until list.childCount) {
                val state = list.getChildAt(i).state() ?: continue
                if (state.alignAvatar(list, edge)) tracking = true
            }
            tracking
        }.getOrElse(::warn)
    }

    private fun updateGroups(list: ViewGroup): Boolean =
        runCatching {
            // 保留灰条、其他未接管行作为间隔，不能把它们两侧的同一发送者误合并。
            val views = (0 until list.childCount).map { list.getChildAt(it) }.sortedBy { it.top }
            var before = false
            var first = 0
            var resized = false
            for (i in views.indices) {
                val current = views[i].state()
                if (!before) first = i
                val after = current != null && current.joins(views.getOrNull(i + 1)?.state())
                if (current != null) {
                    // 上一行刚滚出屏幕时保留已知行距，避免列表在滚动中重新定位。
                    val gap = if (i == 0) current.extraTop else current.gapAfter(views[i - 1].state())
                    if (current.applyGroup(before, after, gap, views[first].state())) resized = true
                    if (!after) {
                        // 下一行已出现时以实际分组为准。仅因滚出屏幕丢失组尾时，保留已知的贴底间距。
                        if (i < views.lastIndex) current.continuationGap = null
                        if (before) {
                            val gap = current.continuationGap ?: current.avatarGap
                            for (j in first until i) views[j].state()?.continuationGap = gap
                        }
                    }
                }
                before = after
            }
            resized
        }.getOrElse(::warn)

    private fun warn(error: Throwable): Boolean {
        if (!warned) {
            warned = true
            Log.warn("聊天连续消息分组失败", error)
        }
        return false
    }

    private class Row(
        val row: ViewGroup,
        private val topTip: View,
        private val timestamp: View,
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
            get() = timestamp.shown() || topTip.shown()

        private fun View.shown() = visibility == View.VISIBLE && height > 0
        private val originalAvatar = avatar.visibility
        private val originalWidth = avatar.layoutParams.width
        private val originalHeight = avatar.layoutParams.height
        private val originalOffset = avatar.translationY
        private val originalName = name.visibility
        private val originalBubbleTop = (bubble.layoutParams as? ViewGroup.MarginLayoutParams)?.topMargin
        private val maxGap = 8f * row.resources.displayMetrics.density
        private val showAvatar = group && !outgoing && originalAvatar == View.VISIBLE
        private val showName = group && !outgoing && originalName == View.VISIBLE
        private var previous: Boolean? = null
        private var following = false
        var extraTop = 0
            private set
        private var groupTop = 0
        var continuationGap: Float? = null
        private val avatarEnd get() = originalOffset + maxOf(avatar.bottom, bubble.bottom)
        val avatarGap get() = (row.height - avatarEnd).coerceIn(0f, maxGap)
        private var overflow: TelegramAvatarOverflow? = null
        private val position: Int
            get() = NtMsgAccess.asInt(NtMsgAccess.invokeNoArg(row.layoutParams, "getViewLayoutPosition")) ?: -1

        fun joins(next: Row?): Boolean {
            if (next == null || outgoing != next.outgoing ||
                time <= 0L || next.time - time !in 0L..300L
            ) return false
            if (!outgoing && (sender == null || sender != next.sender)) return false
            return adjacent(next)
        }

        private fun adjacent(next: Row): Boolean {
            if (type != next.type || next.divider) return false
            // 设备会话从本地恢复时可能缺少账号字段。同一列表里，发出的消息都来自自己。
            if (NtMsgAccess.isSupportedChat(type) && (peer == null || peer != next.peer)) return false
            // QQ 恢复聊天时 Adapter 可能尚未就绪，按当前屏幕的布局位置判断相邻关系。
            val current = position
            val other = next.position
            if (current >= 0 && other >= 0) return abs(other - current) == 1
            return row.isLaidOut && next.row.isLaidOut && row.height > 0 && next.row.height > 0 &&
                row.bottom + next.extraTop == next.row.top
        }

        // 只在收发方向切换处补足留白。群昵称、短消息下方和宿主已有的边距都计入。
        fun gapAfter(above: Row?): Int {
            if (above == null || above.outgoing == outgoing || !above.adjacent(this)) return 0
            val leading = if (showName) minOf(name.top, bubble.top) else bubble.top
            val trailing = (above.row.height - above.bubble.bottom).coerceAtLeast(0)
            val margins = (row.top - above.row.bottom - extraTop).coerceAtLeast(0)
            val minimum = (10f * row.resources.displayMetrics.density).roundToInt()
            return (minimum - leading - trailing - margins).coerceAtLeast(0)
        }

        private fun spaceAbove(gap: Int) {
            if (gap == extraTop) return
            val params = row.layoutParams as? ViewGroup.MarginLayoutParams ?: return
            params.topMargin += gap - extraTop
            extraTop = gap
            row.requestLayout()
        }

        fun prepare() {
            // QQ 入场动画后会重复绑定可见行。首轮测量就使用同一消息的已知分组。
            val last = lastGroups.remove(row)?.takeIf { it.peer == peer && it.messageId == messageId }
            applyGroup(last?.before == true, last?.after == true, last?.extraTop ?: 0)
        }

        fun applyGroup(before: Boolean, after: Boolean, gap: Int, first: Row? = null): Boolean {
            // 首行可能已被回收，即使末行的相邻关系没变，也要更新组顶相对末行的位置。
            groupTop = if (first != null) first.row.top - row.top + first.avatar.top else avatar.top
            if (previous == before && following == after && extraTop == gap) return false
            val resized = (showName && previous != before) || (showAvatar && following != after) || extraTop != gap
            previous = before
            following = after
            spaceAbove(gap)
            if (messageId != 0L && peer != null && (before || after || extraTop > 0)) {
                lastGroups[row] = Grouping(peer, messageId, before, after, extraTop)
            } else {
                lastGroups.remove(row)
            }
            // 发送方和私聊仅留下原有边距。ConstraintLayout 的 0 表示 match-constraint，使用 1px 收起。
            if (originalAvatar != View.GONE) {
                // 组内非末行保留头像占位宽度，去掉其高度，避免短气泡下面多出一截空白。
                sizeAvatar(if (showAvatar) originalWidth else 1, if (showAvatar && !after) originalHeight else 1)
                avatar.visibility = if (showAvatar && !after) View.VISIBLE else View.INVISIBLE
            }
            val visibleName = showName && !before
            name.visibility = if (visibleName) View.VISIBLE else View.GONE
            spaceBelowName(visibleName)
            if (after) clearOverflow()
            onGroup(before, after)
            return resized && row.isLayoutRequested
        }

        // 昵称与气泡是相邻的两个槽位。只给显示昵称的组首留间距，保留宿主已有的较大间距。
        private fun spaceBelowName(visible: Boolean) {
            if (!showName) return
            val original = originalBubbleTop ?: return
            val params = bubble.layoutParams as? ViewGroup.MarginLayoutParams ?: return
            val top = if (visible) maxOf(original, (4f * row.resources.displayMetrics.density).roundToInt()) else original
            if (params.topMargin == top) return
            params.topMargin = top
            bubble.requestLayout()
        }

        private fun sizeAvatar(width: Int, height: Int) {
            val params = avatar.layoutParams
            if (params.width == width && params.height == height) return
            params.width = width
            params.height = height
            avatar.requestLayout()
        }

        fun alignAvatar(list: ViewGroup, edge: Int): Boolean {
            if (!showAvatar || following) return false
            if (avatar.height <= 0 || avatar.visibility != View.VISIBLE) {
                clearOverflow()
                return true
            }
            // 组尾在屏外时，临时显示头像的行可能带有表态栏，不能让它的气泡提前将头像顶起。
            val room = edge - row.y
            val gap = continuationGap
            val end = if (gap != null && room < row.height) room - gap else minOf(avatarEnd, room - avatarGap)
            val bottom = end.coerceAtLeast(groupTop + originalOffset + avatar.height)
            val offset = bottom - avatar.bottom
            if (avatar.translationY != offset) avatar.translationY = offset

            // 即使列表允许子项越界，带内边距的消息行也可能单独裁掉上方的头像。
            val clipTop = if (row.clipToPadding) row.paddingTop else 0
            if (avatar.y < clipTop && (list.clipChildren || row.clipsToPadding())) {
                val extra = overflow ?: TelegramAvatarOverflow(list, row, avatar).also { overflow = it }
                extra.update(minOf(edge.toFloat(), row.y + clipTop))
            } else {
                clearOverflow()
            }
            return true
        }

        private fun ViewGroup.clipsToPadding() = clipToPadding &&
            (paddingTop != 0 || paddingBottom != 0 || paddingLeft != 0 || paddingRight != 0)

        private fun clearOverflow() {
            overflow?.remove()
            overflow = null
        }

        fun restore() {
            clearOverflow()
            spaceAbove(0)
            avatar.visibility = originalAvatar
            avatar.translationY = originalOffset
            if (originalAvatar != View.GONE) sizeAvatar(originalWidth, originalHeight)
            name.visibility = originalName
            spaceBelowName(false)
        }

        override fun onViewAttachedToWindow(v: View) = schedule(row)
        override fun onViewDetachedFromWindow(v: View) {
            clearOverflow()
            schedule(row)
        }

        override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, oldL: Int, oldT: Int, oldR: Int, oldB: Int) {
            // 同位置重绑也会重新创建气泡背景，仍须在显示前恢复分组。
            if (v.isAttachedToWindow) schedule(row)
        }
    }

    private fun id(record: Any, uid: String, uin: String): String? =
        (NtMsgAccess.invokeNoArg(record, uid) as? String)?.takeIf { it.isNotBlank() && it != "0" }
            ?: NtMsgAccess.asLong(NtMsgAccess.invokeNoArg(record, uin))?.takeIf { it > 0 }?.toString()
}
