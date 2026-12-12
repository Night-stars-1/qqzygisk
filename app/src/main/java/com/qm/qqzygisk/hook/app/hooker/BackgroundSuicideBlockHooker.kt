package com.qm.qqzygisk.hook.app.hooker

import com.qm.qqzygisk.hook.app.base.BaseHooker
import com.qm.qqzygisk.hook.app.data.HostData.toAppClass
import com.qm.qqzygisk.hook.utils.HookSettings
import com.qm.qqzygisk.hook.utils.Log
import io.github.nightstars1.hookbridge.hook
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 阻止 QQ 主进程在后台“自杀省内存”。
 *
 * QQ 的 `GuardManager` 每 12 秒驱动一次当前状态的 `onTick()`。主进程处于后台未守护状态
 * `BackgroundUnguard` 时，`onTick()` 先让 `GuardState.mClearTick` 自增，再在
 * `mClearTick` 达到 `GuardManager.SUICIDE_FACTOR × 50`（默认 5，云控可改为 1..9）且没有前台进程时
 * 调用 `System.exit(-1)`。K50 + QQ 9.3.75 实测为切到后台约 42 分钟后退出。MSF 进程不受影响，
 * 有新消息时会把主进程重新拉起，但再打开 QQ 会重新加载一次。
 *
 * 拦截方式：在 `BackgroundUnguard.onTick()` 执行前，把即将到达阈值的 `mClearTick` 拉回到阈值以下，
 * 原方法照常执行（计数、回调分发、日志都不变），只是永远走不到 `System.exit(-1)` 那一分支。
 * 不改 `SUICIDE_FACTOR`：其它守护回调也用它计算时机，改它会影响无关逻辑。
 * 已核对 QQ 9.3.75 与 9.3.90 两版的 `BackgroundUnguard.onTick` 结构一致。
 */
object BackgroundSuicideBlockHooker : BaseHooker() {
    override val key = "block_background_suicide"
    override val name = "阻止后台自动退出"
    override val description = "QQ 在后台约 40 分钟后会主动结束主进程以省内存，再次打开需要重新加载。开启后保持主进程常驻，会多占用一些内存。修改后需重启 QQ 生效。"
    override val defaultEnabled = false

    private const val STATE_CLASS = "com.tencent.mobileqq.app.guard.GuardState"
    private const val UNGUARD_CLASS = "com.tencent.mobileqq.app.guard.BackgroundUnguard"
    private const val MANAGER_CLASS = "com.tencent.mobileqq.app.guard.GuardManager"

    /** 每 50 个 tick 一个自杀周期，与 QQ 的 `TICK_KILL_ALL` 一致。 */
    private const val TICKS_PER_FACTOR = 50L

    private val blockedLogged = AtomicBoolean(false)

    override fun initOnce() {
        val clearTick = STATE_CLASS.toAppClass().getDeclaredField("mClearTick").apply { isAccessible = true }
        require(clearTick.type == Long::class.javaPrimitiveType) { "$STATE_CLASS.mClearTick 不是 long" }
        val suicideFactor = MANAGER_CLASS.toAppClass().getDeclaredField("SUICIDE_FACTOR").apply { isAccessible = true }
        require(suicideFactor.type == Int::class.javaPrimitiveType) { "$MANAGER_CLASS.SUICIDE_FACTOR 不是 int" }
        val onTick = UNGUARD_CLASS.toAppClass().getDeclaredMethod("onTick")
        require(onTick.returnType == Void.TYPE) { "$UNGUARD_CLASS.onTick 返回类型异常" }
        onTick.hook {
            before {
                if (!HookSettings.isEnabled(key, defaultEnabled)) return@before
                runCatching { holdBelowThreshold(instance, clearTick, suicideFactor) }
                    .onFailure { Log.warn("阻止 QQ 后台自动退出失败", it) }
            }
        }
        Log.info("已挂钩 BackgroundUnguard.onTick，可阻止 QQ 后台自动退出")
    }

    /**
     * 原方法会先把 `mClearTick` 加 1 再与 `factor × 50` 比较；只要加 1 之后仍小于 `factor × 50 - 1`
     * 就永远不会退出。这里把计数保持在一个周期以内，回调看到的仍是递增的计数。
     */
    private fun holdBelowThreshold(state: Any, clearTick: Field, suicideFactor: Field) {
        val threshold = suicideFactor.getInt(null) * TICKS_PER_FACTOR
        if (threshold <= 2) return
        val tick = clearTick.getLong(state)
        if (tick + 1 < threshold - 1) return
        clearTick.setLong(state, 0L)
        if (blockedLogged.compareAndSet(false, true)) {
            Log.info("已阻止 QQ 后台自动退出: mClearTick=$tick threshold=$threshold")
        }
    }
}
