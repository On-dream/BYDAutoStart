package com.bydhooker.autostart.ble.flow

import com.bydhooker.autostart.island.IslandEvent

/**
 * **离车落锁链**共享业务状态机（6.1.32，docs/113 Phase 4）。
 *
 * 从 `LegacyDirectProbe.startLeaveLock / stepLeaveChain / sendLeaveLock / resolveLockAck`
 * 与 `BleFlow` 的 DK 落锁链段合并而来 —— 两族共用这一份：
 *
 * `0x08` 下电 → 新状态帧 `powerGear==1`（≤3s，超时兜底）→ `0x07` 落锁 →
 * `0x24` 回执/3s 超时定论 → 1s 后 `0x0c` 关窗；岛 `LOCK_SEND/LOCK_OK/LOCK_FAIL/LOCK_REPORT`。
 *
 * 帧/回执由 [Host] 提供（legacy=`writeCmd` + onNotify 0x24；DK=`BleSessionManager` 动作回调）。
 */
class LeaveLockFlow(private val host: Host) {

    interface Host {
        fun powerGear(now: Long): Int
        /** 最近一条本地状态帧时刻（判「下电帧之后的新帧」）。 */
        fun lastStateFrameAt(now: Long): Long
        fun sendOff(now: Long): Boolean
        /**
         * 发落锁帧。返回 false = 帧没写出去（立即交云端兜底）；
         * 返回 true = 已写出/已入队，结果由 [onResult] 异步或同步回调（ok,result,evidence,at）。
         */
        fun sendLock(
            now: Long,
            onResult: (ok: Boolean, result: Int, evidence: String, at: Long) -> Unit,
        ): Boolean
        fun sendCloseWindow(now: Long)
        fun scheduleClose(now: Long, delayMs: Long)
        fun markAttempted(why: String)
        fun onLocked()
        fun notifyLeaveCloud(why: String)
        fun log(msg: String)
    }

    @Volatile var active = false
        private set
    @Volatile var wantOff = false
        private set
    @Volatile var powerSentAt = 0L
        private set
    @Volatile var powerDone = true
        private set
    @Volatile var powerConfirmed = false
        private set
    @Volatile var lockSent = false
        private set
    @Volatile var lockAckPending = false
        private set
    @Volatile var lockAckDeadline = 0L
        private set

    @Volatile private var lockSentWall = 0L
    @Volatile private var closeWindowAt = 0L

    val isChainWaitingLock: Boolean get() = active && !lockSent

    fun reset() {
        active = false
        wantOff = false
        powerSentAt = 0L
        powerDone = true
        powerConfirmed = false
        lockSent = false
        lockAckPending = false
        lockAckDeadline = 0L
        lockSentWall = 0L
        closeWindowAt = 0L
    }

    /** 探针 detach：只清链状态，不做出结论/回调（旧 detach 同口径）。 */
    fun clearOnDetach() {
        active = false
        lockAckPending = false
        lockAckDeadline = 0L
        powerDone = true
    }

    fun cancelCloseWindow() {
        closeWindowAt = 0L
    }

    /**
     * 离开落锁统一入口。
     * @return true = 已开始执行（帧已发出或已进入链）
     */
    fun start(now: Long, wantOff: Boolean): Boolean {
        if (active || lockAckPending) return false
        val mode = if (wantOff) IslandEvent.LM_LOCK_POWER else IslandEvent.LM_LOCK
        BleIslands.reportLock(IslandEvent.TYPE_LOCK_SEND, mode, null, 0L)
        host.log(
            "离开落锁链开始|mode=" + (if (wantOff) "lockpower" else "lock") +
                "|顺序=" + (if (wantOff) "下电→等powerGear=1→落锁→关窗" else "落锁"),
        )
        try {
            host.onLocked()
        } catch (_: Throwable) {
        }
        active = true
        this.wantOff = wantOff
        lockSent = false
        powerDone = !wantOff
        powerConfirmed = false
        lockAckPending = false
        lockAckDeadline = 0L
        if (wantOff) {
            val okOff = host.sendOff(now)
            if (!okOff) {
                active = false
                host.log("下电帧没写出去 → 本地落锁链中止，交云端兜底")
                BleIslands.publishLockOutcome(false, mode, IslandEvent.FK_LOCK, 0L)
                host.notifyLeaveCloud("离开确认：下电帧没写出去")
                host.scheduleClose(now, 1_200L)
                return false
            }
            powerSentAt = now
            // 等 powerGear=1 上限 + 落锁回执上限 + 关窗余量
            host.scheduleClose(now, LEAVE_POWER_WAIT_MS + LOCK_ACK_TIMEOUT_MS + 1_500L)
            return true
        }
        return sendLock(now)
    }

    /** 时钟推进：下电后等 PG=1（超时兜底）→ 落锁 → 回执超时 → 关窗。 */
    fun tick(now: Long) {
        if (active && !powerDone) {
            val pg = host.powerGear(now)
            // 必须是下电帧发出之后收到的状态帧（stateFrameAt 更新过）才算确认
            val fresh = host.lastStateFrameAt(now) >= powerSentAt
            if (fresh && pg == 1) {
                powerDone = true
                powerConfirmed = true
                host.log(
                    "下电确认|本地 powerGear=1（" + (now - powerSentAt) +
                        "ms）→ 下发落锁（0x07）",
                )
                sendLock(now)
            } else if (now - powerSentAt >= LEAVE_POWER_WAIT_MS) {
                powerDone = true
                powerConfirmed = false
                host.log(
                    "下电未确认|等 powerGear=1 超时 " + LEAVE_POWER_WAIT_MS +
                        "ms（当前=" + pg + "）→ 仍补发落锁（0x07，兜底）",
                )
                sendLock(now)
            }
        }
        if (lockAckPending && lockAckDeadline > 0L && now >= lockAckDeadline) {
            resolveAck(false, -1, "", now)
        }
        if (closeWindowAt > 0L && now >= closeWindowAt) {
            closeWindowAt = 0L
            host.log(
                "落锁后 " + (WINDOW_CLOSE_DELAY_MS / 1000) + "s → 下发关窗 cmd=0x0c",
            )
            host.sendCloseWindow(now)
        }
    }

    private fun sendLock(now: Long): Boolean {
        // 同步结果兜底：legacy 写失败/缓存已满足、DK 发送前已满足都会同步回调；
        // 先捕获，等链状态置位后再统一收敛。
        var returned = false
        var sync: Triple<Boolean, Int, String>? = null
        var syncAt = 0L
        val ok = host.sendLock(now) { ok2, result, evidence, at ->
            if (!returned) {
                sync = Triple(ok2, result, evidence)
                syncAt = at
            } else {
                resolveAck(ok2, result, evidence, at)
            }
        }
        returned = true
        val mode = if (wantOff) IslandEvent.LM_LOCK_POWER else IslandEvent.LM_LOCK
        if (!ok) {
            lockSent = false
            lockAckPending = false
            lockAckDeadline = 0L
            host.log("落锁帧没写出去 → 交云端兜底")
            val fk = if (!wantOff) {
                IslandEvent.FK_LOCK
            } else if (powerConfirmed) {
                IslandEvent.FK_LOCK_POWER_OK
            } else {
                IslandEvent.FK_BOTH
            }
            BleIslands.publishLockOutcome(false, mode, fk, 0L)
            host.notifyLeaveCloud("离开确认：落锁帧没写出去")
            host.scheduleClose(now, 1_200L)
            return false
        }
        lockSent = true
        lockSentWall = System.currentTimeMillis()
        lockAckPending = true
        lockAckDeadline = now + LOCK_ACK_TIMEOUT_MS
        // 本地落锁已发 ⇒ 登记「本会话已尝试」，收尾/断链时不再补发云端 LOCKDOOR
        try {
            host.markAttempted("本地落锁帧已发")
        } catch (_: Throwable) {
        }
        if (wantOff) {
            closeWindowAt = now + WINDOW_CLOSE_DELAY_MS
        }
        host.scheduleClose(now, LOCK_ACK_TIMEOUT_MS + 1_500L)
        host.log(
            "落锁帧已发|下电=" + wantOff + "|等 0x24 回执（≤" +
                (LOCK_ACK_TIMEOUT_MS / 1000) + "s）" + (if (wantOff) "，随后关窗" else ""),
        )
        val s = sync
        if (s != null) resolveAck(s.first, s.second, s.third, syncAt)
        return true
    }

    /**
     * 落锁回执定论：成功 → 岛 LOCK_OK + 留存通知；失败/超时 → LOCK_FAIL。
     * 本地 0x24 只代表车机受理，不代表真实锁态 —— 按车机受理/证据结果报。
     */
    private fun resolveAck(ok: Boolean, result: Int, evidence: String, now: Long) {
        if (!lockAckPending) return
        lockAckPending = false
        lockAckDeadline = 0L
        val el = if (lockSentWall > 0L) {
            (System.currentTimeMillis() - lockSentWall).coerceAtLeast(0L)
        } else {
            0L
        }
        val mode = if (wantOff) IslandEvent.LM_LOCK_POWER else IslandEvent.LM_LOCK
        if (ok) {
            host.log(
                "本地落锁回执 结果=1（车机受理成功）|耗时=" + el + "ms → 岛 LOCK_OK + 留存通知" +
                    (if (evidence.isNotEmpty()) "|" + evidence else ""),
            )
            BleIslands.publishLockOutcome(true, mode, null, el)
        } else {
            val fk = if (!wantOff) {
                IslandEvent.FK_LOCK
            } else if (powerConfirmed) {
                IslandEvent.FK_LOCK_POWER_OK
            } else {
                IslandEvent.FK_BOTH
            }
            val detail = when {
                evidence.isNotEmpty() -> evidence
                result < 0 -> "3s 内无 0x24 回执"
                else -> "回执 结果=" + result
            }
            host.log(
                "本地落锁失败|" + detail + " → 岛 LOCK_FAIL(" + fk + ")+ 留存通知",
            )
            BleIslands.publishLockOutcome(false, mode, fk, el)
        }
        // 回执已定论：若有待发关窗就等它发完再收尾，否则尽快断开
        host.scheduleClose(now, if (closeWindowAt > 0L) {
            (closeWindowAt - now).coerceAtLeast(0L) + 1_200L
        } else {
            1_200L
        })
    }

    /**
     * 会话关闭（探针 onClosed / DK 收尾）：返回「链在跑但落锁帧还没发出」。
     * 与旧 `onClosed` 同口径：待回执 → 按失败落岛；链状态清掉。
     */
    fun onSessionClosed(now: Long): Boolean {
        val chainWaitingLock = active && !lockSent
        if (lockAckPending) resolveAck(false, -1, "", now)
        active = false
        powerDone = true
        return chainWaitingLock
    }

    companion object {
        /** 下电后等本地 `powerGear==1` 的上限；超时仍补发落锁（兜底）。 */
        const val LEAVE_POWER_WAIT_MS = 3_000L
        /** 本地落锁 `0x24` 回执等待上限。 */
        const val LOCK_ACK_TIMEOUT_MS = 3_000L
        /** 落锁后关窗延迟（6.1.30 起落锁后 1s 发 0x0c）。 */
        const val WINDOW_CLOSE_DELAY_MS = 1_000L
    }
}
