package com.bydhooker.autostart.ble.flow

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.core.BleHitDetector
import com.bydhooker.autostart.hook.ble.BleCarBt
import com.bydhooker.autostart.hook.ble.BleStatusCache
import com.bydhooker.autostart.hook.ble.LeaveExitFallback

/**
 * **离开确认（LEAVE_CHECK）**共享业务状态机（6.1.33）。
 *
 * 从 `LegacyDirectProbe` 的 `enterLeaveCheck / checkLeaveTrend / confirmLeave / stepLeaveGate`
 * 与 `rssiRing / leaveDone / leaveGateDone / leaveGateAt / leaveDeadline / leaveCloudNotified`
 * 抽出 —— legacy 探针与 DK（[BleFlow] 的 `leaveCheckDk`）共用这一份：
 *
 * - 连接态 RSSI **常驻滚动**喂 [recordRssi]（[LeaveTrend]：末帧 < B + 3 帧逐帧递减 + 跨度 ≥2 s）；
 * - 进入离开确认开 60 s 窗口；窗口内趋势成立 → [confirmLeave]：
 *   - 安静期（命中后固定 30 s）内不落锁，收尾断开；
 *   - 落锁门禁（车速/上电状态）→ [BleGates.lockVerdict]（等 LOCK 单次基线 ≤5 s，不阻塞 tick）；
 *   - 通过 → [Host.startLeaveLock]（共享 [LeaveLockFlow]）；
 * - 窗口到期 → 断开不下发；未完成的离开确认在断链时由调用方交云端兜底（[claimCloudNotify] 防重复）。
 *
 * 族相关只留在 [Host]（断电/建链/云端投递），判定与流程只有这一份。
 * 线程：tick/recordRssi 在 BleDirect ticker 线程；云端回调在 EXEC 线程只读 `@Volatile` 标记。
 */
class LeaveCheckFlow(private val host: Host) {

    interface Host {
        fun log(msg: String)
        /** 本地状态帧电源挡位（legacy=`powerGearFresh`；DK=port.powerGear）。 */
        fun localPowerGear(now: Long): Int
        /** 连接态判离开阈值 B（legacy=探针 cfg.leaveB；DK=BleConfig.leaveBFor）。null=未知不判定。 */
        fun leaveB(): Int?
        /** 逐帧回弹容差（dB）。 */
        fun trendTolDb(): Int
        /** 落锁链入口（共享 [LeaveLockFlow]）。 */
        fun startLeaveLock(now: Long, wantOff: Boolean): Boolean
        /** 安排延迟收尾（探针写 closeAt，DK 写 dkCloseAt）。 */
        fun scheduleClose(now: Long, delayMs: Long)
        /** 窗口到期/收尾：主动断开当前会话。 */
        fun closeNow(now: Long)
        /** 云端兜底落锁（断链/落锁帧没写出去）。 */
        fun notifyLeaveCloud(why: String)
    }

    @Volatile var active = false
        private set

    /** 6.1.26：本次离开确认是否已处理过（防重复下发 / closeAt 后移）。 */
    @Volatile var done = false
        private set

    /** 6.1.27：离开确认的落锁门禁判定是否已完成（等 LOCK 单次基线，不阻塞 ticker）。 */
    @Volatile var gateDone = false
        private set

    /** 6.1.26：已通过 onLeaveLinkLost 显式交过云端兜底（防断链/重复触发再通知一次）。 */
    @Volatile var cloudNotified = false
        private set

    /** 离开确认窗口截止（elapsedRealtime；0=未设）。 */
    @Volatile private var deadline = 0L

    /** 6.1.27：离开门禁等待起点（elapsedRealtime）；超时按未知。 */
    @Volatile private var gateAt = 0L

    /** 窗口已到期（等 onClosed 收尾期间不再判趋势/门禁；begin 时复位）。 */
    @Volatile private var expired = false

    private val trend = LeaveTrend()

    /**
     * 6.4.9（docs/150）：本轮离开确认窗口内已取得的连接态 RSSI 样本数。
     * 0 = 拿不到连接态 → 回退广播态判定（见 [LeaveExitFallback]）。
     */
    @Volatile private var linkSamples = 0

    /** 未完成（还没确认离开 / 门禁还没判完）—— 断链时据此决定是否交云端兜底。 */
    val isUnfinished: Boolean get() = active && (!done || !gateDone)

    fun reset() {
        active = false
        done = false
        gateDone = false
        cloudNotified = false
        deadline = 0L
        gateAt = 0L
        expired = false
        linkSamples = 0
        trend.clear()
    }

    /** 连接态 RSSI 常驻滚动喂帧（任何活着的连接都喂，跌破 B 之前的帧是趋势证据）。 */
    fun recordRssi(at: Long, rssi: Int) {
        trend.record(at, rssi)
        if (active) {
            linkSamples++
            // 6.4.9：拿到连接态 RSSI → 由 LEAVE_CHECK 判定，不再走广播回退
            try {
                LeaveExitFallback.onLinkRssi()
            } catch (_: Throwable) {
            }
        }
    }

    fun clearTrend() {
        trend.clear()
    }

    /**
     * 进入离开确认（幂等；开 60 s 窗口）。进入时清「已处理 / 已交云端」标记，
     * 但**不清趋势缓冲**（跌破 B 之前的帧正是趋势证据）；新建会话场景由 [clearTrendOnBegin] 清。
     *
     * @param clearTrend 新会话认证通过即进入 LEAVE_CHECK（Intent.LEAVE）时清缓冲，同旧探针。
     */
    fun begin(now: Long, clearTrendOnBegin: Boolean = false): Boolean {
        if (clearTrendOnBegin) trend.clear()
        if (active) return true
        active = true
        done = false
        gateDone = false
        gateAt = 0L
        cloudNotified = false
        expired = false
        linkSamples = 0
        deadline = now + BridgeContract.BLE_WARM_WINDOW_MS
        return true
    }

    /** 认领「交云端兜底」的一次机会（同一会话只通知一次）；返回 true 表示本次应通知。 */
    fun claimCloudNotify(): Boolean {
        if (cloudNotified) return false
        cloudNotified = true
        return true
    }

    fun tick(now: Long) {
        if (!active || expired) return
        if (deadline > 0L && now >= deadline) {
            deadline = 0L
            expired = true
            // 6.4.9（docs/150）：整个窗口都没拿到连接态 RSSI → 回退广播态判定（连续 2 帧 < exit）
            if (linkSamples == 0) {
                try {
                    LeaveExitFallback.onLeaveUnavailable("离开确认窗口内未取得连接态 RSSI")
                } catch (_: Throwable) {
                }
            }
            host.log(
                "离开确认窗口到（" + (BridgeContract.BLE_WARM_WINDOW_MS / 1000) +
                    "s 三条件未成立）→ 断开，不下发",
            )
            host.closeNow(now)
            return
        }
        if (!done) {
            checkTrend(now)
        } else if (!gateDone) {
            stepGate(now)
        }
    }

    /** 会话关闭（探针 onClosed / DK 会话关闭）：结束本次离开确认状态（下次 begin 重新开始）。 */
    fun onSessionClosed() {
        // 6.4.9（docs/150）：离开确认会话结束仍未取得连接态 RSSI → 回退广播态判定
        // （窗口到期已在上方 tick 里处理过，expired 防重复）
        if (active && !expired && linkSamples == 0) {
            try {
                LeaveExitFallback.onLeaveUnavailable("离开确认会话结束未取得连接态 RSSI")
            } catch (_: Throwable) {
            }
        }
        active = false
        gateDone = false
        deadline = 0L
        expired = false
        linkSamples = 0
    }

    private fun checkTrend(now: Long) {
        if (done) return
        val b = host.leaveB() ?: return
        val hit = trend.findLeave(leaveB = b, tolDb = host.trendTolDb()) ?: return
        host.log(
            "离开判定|" + hit.frames.size + " 帧 " + hit.frames.joinToString("/") +
                "（递减）|跨度=" + hit.spanMs + "ms 末帧 < B(" + b + ") → 落锁" +
                (if (ConfigStore.bleAutoLockPowerOff) "+下电" else ""),
        )
        confirmLeave(now)
    }

    private fun confirmLeave(now: Long) {
        // ★ 6.1.26：本次离开只处理一次（防重复下发 / closeAt 后移）。
        if (done) return
        done = true
        trend.clear()
        deadline = 0L
        gateDone = false
        // ★ 6.1.27：安静期（命中后固定 30 s）内不确认离开（连收尾也不做）。
        val q = try {
            BleHitDetector.quietRemainMs(System.currentTimeMillis())
        } catch (_: Throwable) {
            0L
        }
        if (q > 0L) {
            gateDone = true
            host.log("离开判定成立，但仍在安静期内（还剩 " + (q / 1000) + " s）→ 不落锁，收尾断开")
            try {
                BleHitDetector.onLocked()
            } catch (_: Throwable) {
            }
            host.scheduleClose(now, 1_200L)
            return
        }
        // 档位判据删除（6.1.27）；落锁门禁改为车速/上电状态，取 LOCK 单次基线（不唤醒）。
        // 6.4.8（docs/149）：本次离开确认是新的一轮落锁判定 —— 先清掉上一轮留下的
        // OS_USED/OS_FAILED 槽位，否则 beginOnceNoWake 直接跳过 → 车速未知 → 只锁不下电。
        try {
            BleStatusCache.resetOnceIfConsumed(BleStatusCache.ONCE_LOCK, "离开确认新起")
            BleStatusCache.beginOnceNoWake(BleStatusCache.ONCE_LOCK, "离开确认")
        } catch (_: Throwable) {
        }
        gateAt = now
        stepGate(now)
    }

    /**
     * 6.1.27：离开确认的落锁门禁（不阻塞 ticker）。
     * 等 LOCK 单次基线就绪或 5 s 超时后：
     *  · 落锁下电关窗关闭 → 不校验车速，只看上电状态（BT → 本地 0x23 → 基线 pg）；pg==3 不落锁；
     *  · 落锁下电关窗开启 → 校验车速（>2 不落锁）；未知仍落锁但不下电。
     */
    private fun stepGate(now: Long) {
        if (gateDone || !done) return
        val ready = try {
            BleStatusCache.onceReady(BleStatusCache.ONCE_LOCK)
        } catch (_: Throwable) {
            true
        }
        if (!ready && now - gateAt < BridgeContract.BLE_BASELINE_FETCH_TIMEOUT_MS) return
        gateDone = true

        val powerCfg = ConfigStore.bleAutoLockPowerOff
        val bt = try {
            BleCarBt.connected()
        } catch (_: Throwable) {
            false
        }
        val localPg = if (bt) 3 else host.localPowerGear(now)
        var baselinePg = -1
        var speedVerdict = BleStatusCache.SPEED_UNKNOWN
        var speedKmh = Double.NaN
        if (!powerCfg) {
            // 6.3.7：恒校验车速 —— 下电关闭档也从同一次 LOCK 单次基线读 speed（pg 仅本地未知时兜底）
            if (!bt) {
                speedVerdict = try {
                    BleStatusCache.awaitOnceNoWake(BleStatusCache.ONCE_LOCK, 0L)
                } catch (_: Throwable) {
                    BleStatusCache.SPEED_UNKNOWN
                }
                speedKmh = try {
                    BleStatusCache.onceSpeedKmh(BleStatusCache.ONCE_LOCK)
                } catch (_: Throwable) {
                    Double.NaN
                }
                if (localPg < 0) {
                    baselinePg = try {
                        BleStatusCache.oncePowerGear(BleStatusCache.ONCE_LOCK)
                    } catch (_: Throwable) {
                        -1
                    }
                }
            }
            try {
                BleStatusCache.consumeOnce(BleStatusCache.ONCE_LOCK, "离开确认")
            } catch (_: Throwable) {
            }
        } else {
            speedVerdict = try {
                BleStatusCache.awaitOnceNoWake(BleStatusCache.ONCE_LOCK, 0L)
            } catch (_: Throwable) {
                BleStatusCache.SPEED_UNKNOWN
            }
            speedKmh = try {
                BleStatusCache.onceSpeedKmh(BleStatusCache.ONCE_LOCK)
            } catch (_: Throwable) {
                Double.NaN
            }
            try {
                BleStatusCache.consumeOnce(BleStatusCache.ONCE_LOCK, "离开确认")
            } catch (_: Throwable) {
            }
        }
        // 6.1.32：落锁门禁判定统一走 BleGates.lockVerdict（与 onLeaveCar 同口径的一份决策）。
        val v = BleGates.lockVerdict(powerCfg, bt, localPg, baselinePg, speedVerdict, speedKmh)
        if (v.block == BleGates.LockBlock.MOVING) {
            host.log("离开判定成立，但车速=" + speedKmh + " km/h > 限值（恒校验车速）→ 不落锁，收尾断开")
            try {
                BleHitDetector.onLocked()
            } catch (_: Throwable) {
            }
            host.scheduleClose(now, 1_200L)
            return
        }
        if (v.block == BleGates.LockBlock.POWERED) {
            host.log("离开判定成立，但上电状态（pg=3，落锁下电关窗=off）→ 不落锁，收尾断开")
            try {
                BleHitDetector.onLocked()
            } catch (_: Throwable) {
            }
            host.scheduleClose(now, 1_200L)
            return
        }
        // 离开落锁链由共享 LeaveLockFlow 驱动（下电 → 等 PG=1 → 落锁 → 关窗）。
        host.startLeaveLock(now, v.wantOff)
    }
}
