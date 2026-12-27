package com.bydhooker.autostart.ble.flow

import android.os.SystemClock
import com.bydhooker.autostart.ble.BleFrameCodec
import com.bydhooker.autostart.ble.BleLink
import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.core.BleConfig
import com.bydhooker.autostart.core.BleHitDetector
import com.bydhooker.autostart.core.CloudLockGuard
import com.bydhooker.autostart.core.EventLog
import com.bydhooker.autostart.hook.ble.BleAutoLock
import com.bydhooker.autostart.hook.ble.BleCarBt
import com.bydhooker.autostart.hook.ble.BleEnv
import com.bydhooker.autostart.hook.ble.BleLocalExec
import com.bydhooker.autostart.hook.ble.BleStatusCache
import com.bydhooker.autostart.hook.ble.LeaveExitFallback
import com.bydhooker.autostart.island.IslandEvent

/**
 * **族无关业务编排**（6.1.31 起，docs/113 方案 B；6.1.32 Phase 4 补齐）。
 *
 * 这里只做业务决策 / 流程编排：
 * - 解锁 / 落锁闸门（[BleGates]，含 `BleStatusCache` 单次不唤醒基线）；
 * - 本地失效 → 云端兜底（`BleLocalExec.unlockViaCloud`）与云端受理回调分流；
 * - 云端兜底后的 pending 重连闭环（定时重试 ≤3 次 / 广播认车重连 / 窗口到期拆会话收岛）；
 * - 门窗口 / 门开上电 / 本地复核 → [DoorPowerFlow]（legacy 探针与 DK 共用同一份）；
 * - 离车落锁链（下电→等 PG=1→落锁→回执→关窗）→ [LeaveLockFlow]（legacy 与 DK 共用同一份）；
 * - 岛 / 通知 → [BleIslands]。
 *
 * 协议细节（认证、建链、造帧、状态解码、能力差异）全部经 [FamilyPort]：
 * legacy = [LegacyPort]，DK = [DkPort]。
 */
object BleFlow {

    private const val TAG = "BLE_FLOW"
    private const val TAG_FLOW = "BLE_FLOW"
    private const val TAG_DIRECT = "BLE_DIRECT"
    private const val CLOUD_PENDING_RETRY_GAP_MS = 2_000L
    private const val CLOUD_PENDING_MAX_TRIES = 3

    @Volatile
    private var port: FamilyPort? = null

    @Volatile
    private var onNeedTick: (() -> Unit)? = null

    fun bind(p: FamilyPort, needTick: () -> Unit) {
        onNeedTick = needTick
        if (port === p) return
        clearFlowState()
        port = p
        EventLog.info(TAG, "业务编排绑定端口|family=" + p.family + "|caps=" + p.caps)
    }

    fun detach() {
        port = null
        onNeedTick = null
        clearFlowState()
    }

    fun hasPort(): Boolean = port != null

    private fun needTick() {
        try {
            onNeedTick?.invoke()
        } catch (_: Throwable) {
        }
    }

    // ───────────── 共享业务控制器（DK 这一侧；legacy 探针内部各持一个同款实例）─────────────

    @Volatile private var dkCloseAt = 0L
    @Volatile private var dkPendingCloudPowerAt = 0L

    private val doorDk = DoorPowerFlow(object : DoorPowerFlow.Host {
        override fun powerGear(now: Long): Int = port?.powerGear(now) ?: -1
        override fun doorOpen(now: Long): Boolean? = port?.doorOpen(now)
        override fun doorRawText(): String = when (port?.doorOpen(SystemClock.elapsedRealtime())) {
            true -> "开"
            false -> "关"
            null -> "未知"
        }

        override fun btConnected(): Boolean = try {
            BleCarBt.connected()
        } catch (_: Throwable) {
            false
        }

        override fun hasPowerExecutor(): Boolean = true
        override fun requestCloudPower(why: String, onAccepted: (Boolean) -> Unit) {
            BleLocalExec.cloudPowerOn(why) { accepted -> onAccepted(accepted) }
        }

        override fun scheduleClose(now: Long, delayMs: Long) {
            dkCloseAt = now + delayMs
        }

        override fun closeNow(now: Long) {
            dkCloseAt = 0L
            port?.closeLocal(now, "门窗口期到")
        }

        override fun log(msg: String) {
            EventLog.info(TAG_FLOW, msg)
        }
    })

    private val leaveDk = LeaveLockFlow(object : LeaveLockFlow.Host {
        override fun powerGear(now: Long): Int = port?.powerGear(now) ?: -1
        override fun lastStateFrameAt(now: Long): Long = port?.lastStateFrameAt(now) ?: -1L
        override fun sendOff(now: Long): Boolean {
            val p = port ?: return false
            return p.sendLocalAction(BleFrameCodec.Cmd.AC_OFF, "leave-off", now) { res ->
                if (!res.ok) {
                    EventLog.warn(
                        TAG_FLOW,
                        "下电帧结果未确认|" + res.evidence + "（继续等 powerGear=1 / 超时补发落锁）",
                    )
                }
            }
        }

        override fun sendLock(
            now: Long,
            onResult: (ok: Boolean, result: Int, evidence: String, at: Long) -> Unit,
        ): Boolean {
            val p = port ?: return false
            return p.sendLocalAction(BleFrameCodec.Cmd.LOCK, "leave-lock", now) { res ->
                onResult(res.ok, if (res.ok) 1 else 0, res.evidence, SystemClock.elapsedRealtime())
            }
        }

        override fun sendCloseWindow(now: Long) {
            port?.sendLocalAction(BleFrameCodec.Cmd.CLOSE_WINDOW, "leave-window", now) { res ->
                EventLog.info(TAG_FLOW, "关窗结果|ok=" + res.ok + "|" + res.evidence)
            }
        }

        override fun scheduleClose(now: Long, delayMs: Long) {
            dkCloseAt = now + delayMs
        }

        override fun markAttempted(why: String) {
            try {
                BleAutoLock.markAttempted(why)
            } catch (_: Throwable) {
            }
        }

        override fun onLocked() {
            try {
                BleHitDetector.onLocked()
            } catch (_: Throwable) {
            }
        }

        override fun notifyLeaveCloud(why: String) {
            try {
                BleLocalExec.lockViaCloud(why)
            } catch (t: Throwable) {
                EventLog.warn(TAG_FLOW, "云端兜底投递失败：" + t.javaClass.simpleName)
            }
        }

        override fun log(msg: String) {
            EventLog.info(TAG_FLOW, msg)
        }
    })

    /**
     * 6.1.33：DK 侧离开确认（连接态 RSSI 三帧递减）共享控制器 —— 与 legacy 探针内实例同一份
     * [LeaveCheckFlow]（窗口 / 趋势 / 安静期 / 门禁 / 落锁链 / 云端兜底一次通知）。
     */
    private val leaveCheckDk = LeaveCheckFlow(object : LeaveCheckFlow.Host {
        override fun log(msg: String) {
            EventLog.info(TAG_FLOW, msg)
        }

        override fun localPowerGear(now: Long): Int = port?.powerGear(now) ?: -1

        override fun leaveB(): Int? = currentLeaveB()

        override fun trendTolDb(): Int = BridgeContract.BLE_LEAVE_TREND_TOLERANCE_DB

        override fun startLeaveLock(now: Long, wantOff: Boolean): Boolean = leaveDk.start(now, wantOff)

        override fun scheduleClose(now: Long, delayMs: Long) {
            dkCloseAt = now + delayMs
        }

        override fun closeNow(now: Long) {
            dkCloseAt = 0L
            port?.closeLocal(now, "离开确认窗口到期")
        }

        override fun notifyLeaveCloud(why: String) {
            try {
                BleLocalExec.lockViaCloud(why)
            } catch (t: Throwable) {
                EventLog.warn(TAG_FLOW, "云端兜底投递失败：" + t.javaClass.simpleName)
            }
        }
    })

    // ───────────── 入口：靠近 / 预热 / 离开确认 / 离车 ─────────────

    fun onApproach(now: Long, wallNow: Long, address: String?): Boolean {
        return try {
            val p = port ?: return false
            // 新一轮靠近：清落锁基线槽（ONCE_LOCK）。原来只在广播命中 BLE_HIT 时清，
            // 连接口径/云端命中不经过 BLE_HIT ⇒ 前一轮落锁 consume 成 OS_USED 后再也不清，
            // 落锁前 beginOnceNoWake 直接 false（无日志）→ powerGear/车速永远未知、按 U4 放行。
            BleStatusCache.resetOnce(BleStatusCache.ONCE_LOCK, "新命中（靠近）")
            // ── 解锁闸门（6.1.27 用户口径：档位判据换成车速/上电状态）──
            val g = BleGates.unlock(now, p)
            if (g.blocked) {
                try {
                    BleAutoLock.onUnlockWithheld()
                } catch (_: Throwable) {
                }
                return true
            }
            EventLog.info(
                TAG_DIRECT,
                "闸门通过|" + g.text +
                    "|pgCheck=" + ConfigStore.bleUnlockPowerCheck +
                    "|btConnected=" + BleCarBt.connected() +
                    "|本地=" + p.stateBrief(),
            )
            // ★ 6.3.7（用户拍板）：靠近命中**统一由云端下发解锁**（OPENDOOR）——
            //   车机本地解锁后 30 s 未开门会自动回锁（拔充电枪场景被误锁），云端解锁可维持 ≥1 min；
            //   本地会话保留做测距 / 状态帧（门位、电源复核、落锁）。
            //   云端未受理时由 [onCloudUnlockFailed] 回退本地 0x05（仅已认证 WARMING/READY 会话）。
            val cloudOk = try {
                BleLocalExec.unlockViaCloud(
                    wallNow,
                    "靠近命中（本地链路=" + p.stateBrief() + "）",
                    address,
                )
            } catch (t: Throwable) {
                EventLog.error(TAG_DIRECT, "云端解锁投递异常：" + t.javaClass.simpleName + "|" + t.message)
                false
            }
            if (cloudOk) {
                CloudLockGuard.clear()
                needTick()
                EventLog.info(TAG_DIRECT, "靠近命中 → 云端解锁已投递（等待受理回调）|addr=" + address)
            } else {
                EventLog.warn(TAG_DIRECT, "靠近命中 → 云端解锁未投递（原因见上一条 BLE_SKIP/BLE_DIRECT）")
            }
            return cloudOk
        } catch (t: Throwable) {
            EventLog.error(TAG_DIRECT, "onApproach 异常：" + t.javaClass.simpleName + "|" + t.message)
            false
        }
    }

    /**
     * 6.3.7：云端解锁未受理/未发出 → 回退本地 0x05 或回滚命中状态（由 `BleLocalExec.cloudUnlockFail` 触发）。
     *
     * 用户拍板：只有**已认证会话可用**（WARMING/READY，`isLocalUsable`）才回退本地；
     * `LINK_ONLY` / `AUTHING` 不排队等握手，直接按失败回滚。
     */
    fun onCloudUnlockFailed(now: Long, address: String?, why: String) {
        try {
            val p = port
            if (p != null && p.isLocalUsable(now)) {
                val ok = try {
                    p.requestUnlock(now, address)
                } catch (t: Throwable) {
                    EventLog.error(TAG_DIRECT, "回退本地解锁异常：" + t.javaClass.simpleName + "|" + t.message)
                    false
                }
                if (ok) {
                    CloudLockGuard.clear()
                    needTick()
                    EventLog.warn(
                        TAG_DIRECT,
                        "云端解锁未受理（" + why + "）→ 回退本地解锁已受理|addr=" + address,
                    )
                    return
                }
                EventLog.warn(
                    TAG_DIRECT,
                    "云端解锁未受理（" + why + "）→ 回退本地解锁未受理（" + p.stateBrief() + "）",
                )
            } else {
                EventLog.warn(
                    TAG_DIRECT,
                    "云端解锁未受理（" + why + "）→ 本地链路不可用（" +
                        (p?.stateBrief() ?: "无端口") + "），不回退本地",
                )
            }
            rollbackUnlockNotSent("云端解锁未受理：" + why)
        } catch (t: Throwable) {
            EventLog.error(TAG_DIRECT, "云端解锁失败处理异常：" + t.javaClass.simpleName + "|" + t.message)
        }
    }

    private var lastTriggeredWarmSkipAt = 0L

    // ───────────── 6.3.7：LINK_ONLY 结束后的预热抑制 ─────────────

    /** 预热抑制起点（墙钟；0 = 未抑制）。 */
    @Volatile private var warmSuppressAt = 0L
    private var lastWarmSuppressLogAt = 0L

    /**
     * 6.3.7：LINK_ONLY 超时断连 / 被车机踢断（且云端未受理）→ 暂停「认车即预热」，
     * 直到广播 rssi ≥ enter 或连续 [BridgeContract.BLE_WARM_SUPPRESS_FRAME_GAP_MS] 无帧。
     */
    fun suppressWarm(reason: String) {
        warmSuppressAt = System.currentTimeMillis()
        EventLog.info(
            TAG,
            "预热抑制开启（LINK_ONLY 已结束）→ 直到广播 rssi ≥ enter 或 " +
                (BridgeContract.BLE_WARM_SUPPRESS_FRAME_GAP_MS / 1000) + "s 无帧才恢复预热|" + reason,
        )
    }

    /** @return true = 当前帧仍应跳过预热建连。 */
    private fun warmSuppressed(wallNow: Long, rssi: Int): Boolean {
        if (warmSuppressAt <= 0L) return false
        val enter = try {
            BleConfig.enterFor(BleEnv.screenOn())
        } catch (_: Throwable) {
            -70
        }
        if (rssi != Int.MIN_VALUE && rssi >= enter) {
            warmSuppressAt = 0L
            EventLog.info(TAG, "预热抑制解除：广播 rssi=" + rssi + " ≥ enter=" + enter)
            return false
        }
        val gap = try {
            BleHitDetector.lastFrameGapMs()
        } catch (_: Throwable) {
            0L
        }
        if (gap >= BridgeContract.BLE_WARM_SUPPRESS_FRAME_GAP_MS) {
            warmSuppressAt = 0L
            EventLog.info(
                TAG,
                "预热抑制解除：广播已 " + (gap / 1000) + "s 无帧（≥" +
                    (BridgeContract.BLE_WARM_SUPPRESS_FRAME_GAP_MS / 1000) + "s）",
            )
            return false
        }
        if (wallNow - lastWarmSuppressLogAt >= 30_000L) {
            lastWarmSuppressLogAt = wallNow
            EventLog.info(
                TAG,
                "预热抑制中（LINK_ONLY 已结束）→ 跳过预热建连|rssi=" + rssi + "|enter=" + enter +
                    "（同类 30s 一行）",
            )
        }
        return true
    }

    /** 广播帧认出车机（未达命中阈值）→ 云端兜底 pending 重连 / 预热建连。 */
    fun onSighting(now: Long, wallNow: Long, address: String?, rssi: Int = Int.MIN_VALUE): Boolean {
        return try {
            val p = port ?: return false
            if (!ConfigStore.bleEnabled) return false
            if (address.isNullOrEmpty()) return false
            // 云端兜底解锁后本地还没闭环时，广播认车就重新发起重连（A2）。
            if (tryReconnectPendingCloud(now, address)) {
                needTick()
                return true
            }
            // 已解锁态（TRIGGERED）不预热（等离开确认再建连）。
            if (BleHitDetector.currentState() == BleHitDetector.State.TRIGGERED) {
                if (wallNow - lastTriggeredWarmSkipAt >= 60_000L) {
                    lastTriggeredWarmSkipAt = wallNow
                    EventLog.debug(
                        TAG_DIRECT,
                        "已解锁态（TRIGGERED）跳过预热建连｜等广播 RSSI < A 的离开确认再建连" +
                            "（同类 1 分钟一行）",
                    )
                }
                return false
            }
            if (warmSuppressed(wallNow, rssi)) return false
            if (!p.caps.supportsWarm) return false
            val ok = p.warm(now, address)
            if (ok) needTick()
            ok
        } catch (t: Throwable) {
            EventLog.error(TAG_DIRECT, "onSighting 异常：" + t.javaClass.simpleName + "|" + t.message)
            false
        }
    }

    private var lastCloudLockSkipLogAt = 0L

    /** 广播帧跌破 A（人可能正在走开）→ 离开确认（两族统一：legacy 探针相位 / DK 共享 LeaveCheckFlow）。 */
    fun onLeaving(now: Long, address: String?): Boolean {
        return try {
            val p = port ?: return false
            if (!ConfigStore.bleEnabled || !ConfigStore.bleAutoLock) return false
            if (!p.caps.supportsLeaveCheck) return false
            // ★ 6.3.5（docs/130）：云端落锁已受理/复核成功后 60 s 内不再拉起 LEAVE_CHECK 建连
            //   —— 车已经锁上，人继续走远时的弱帧只是背景噪声；省掉一次建链+握手。
            val suppress = CloudLockGuard.remainMs()
            if (suppress > 0L) {
                val wall = System.currentTimeMillis()
                if (wall - lastCloudLockSkipLogAt >= 30_000L) {
                    lastCloudLockSkipLogAt = wall
                    EventLog.info(
                        TAG,
                        "云端落锁抑制窗口内（还剩 " + (suppress / 1000) + " s）→ 跳过离开确认建连|addr=" +
                            (address ?: "-") + "（同类 30 s 一行）",
                    )
                }
                return false
            }
            val ok = if (p.caps.probeDrivesControllers) {
                p.beginLeaveCheck(now, address)
            } else {
                beginDkLeaveCheck(now, address)
            }
            if (ok) needTick()
            ok
        } catch (t: Throwable) {
            EventLog.error(TAG_DIRECT, "onLeaving 异常：" + t.javaClass.simpleName + "|" + t.message)
            false
        }
    }

    /** 6.1.33：DK 进入离开确认（会话资格判定 + 共享控制器开局；趋势缓冲常驻滚动不清）。 */
    private fun beginDkLeaveCheck(now: Long, address: String?): Boolean {
        val p = port ?: return false
        if (leaveCheckDk.active) return true
        if (p.canBeginLeaveCheck(now)) {
            leaveCheckDk.begin(now, clearTrendOnBegin = false)
            EventLog.info(
                TAG_FLOW,
                "进入 LEAVE_CHECK（末帧<B + 3 帧递减 + 跨度 ≥2s，窗口 " +
                    (BridgeContract.BLE_WARM_WINDOW_MS / 1000) + "s）",
            )
            return true
        }
        // 6.3.12（docs/137）：没有已认证会话 → 新建 LEAVE 会话（对齐 legacy Intent.LEAVE 冷启动）
        val opened = try {
            p.beginLeaveCheck(now, address)
        } catch (t: Throwable) {
            EventLog.warn(TAG_FLOW, "离开确认冷启动建连异常：" + t.javaClass.simpleName)
            false
        }
        if (opened) {
            EventLog.info(TAG_FLOW, "离开确认冷启动建连（无已认证会话）|addr=" + (address ?: "-"))
        }
        return opened
    }

    /** 6.3.12：DK 离开确认冷启动会话认证通过（Source.BLE_LEAVE）→ 拉起共享 LEAVE_CHECK。 */
    fun onDkLeaveSessionReady(at: Long) {
        try {
            val p = port ?: return
            if (p.caps.probeDrivesControllers) return
            if (leaveCheckDk.active) return
            leaveCheckDk.begin(at, clearTrendOnBegin = true)
            EventLog.info(
                TAG_FLOW,
                "离开确认就绪（链路就绪，不要求握手成功）→ LEAVE_CHECK（3 帧递减 + 跨度 ≥2s，窗口 " +
                    (BridgeContract.BLE_WARM_WINDOW_MS / 1000) + "s）",
            )
            needTick()
        } catch (t: Throwable) {
            EventLog.warn(TAG_FLOW, "离开确认会话就绪处理异常：" + t.javaClass.simpleName)
        }
    }

    /**
     * 6.1.33：DK 连接态 RSSI 回调（BleSessionManager 每 500 ms 节流轮询）——
     * 与 legacy 探针 onRssi 同口径：常驻滚动喂趋势缓冲；已解锁且跌破 B 自动拉起离开确认；
     * 6.3.12：连接态 RSSI 达 enter 也走命中解锁（对齐 legacy `handleLinkSignal`）。
     */
    fun onDkLinkRssi(rssi: Int, at: Long) {
        try {
            val p = port ?: return
            if (p.caps.probeDrivesControllers) return
            leaveCheckDk.recordRssi(at, rssi)
            // 6.3.12：先做连接态命中判定（与 bleAutoLock 无关，legacy onRssi 同口径）
            handleDkLinkHitSignal(rssi)
            if (!ConfigStore.bleAutoLock) return
            if (!p.isUnlockDispatched()) return
            val b = currentLeaveB()
            if (rssi < b && !leaveCheckDk.active) {
                if (beginDkLeaveCheck(at, p.currentAddress())) needTick()
            }
        } catch (t: Throwable) {
            EventLog.warn(TAG_FLOW, "DK 连接态 RSSI 处理异常：" + t.javaClass.simpleName + "|" + t.message)
        }
    }

    private var lastDkHitSkipWhy = ""
    private var lastDkHitSkipAt = 0L

    /**
     * 6.3.12（docs/137）：DK 连接态 RSSI 命中解锁 —— 与 `LegacyNear.handleLinkSignal` 逐句同构：
     * 预热/握手/LINK_ONLY 期间车机停播广播、只剩连接态 RSSI，达标也须能触发命中走云端解锁。
     */
    private fun handleDkLinkHitSignal(rssi: Int) {
        val p = port ?: return
        if (p.caps.probeDrivesControllers) return
        // 对齐 legacy canHit 相位集合（WARMING/READY/AUTHING/LINK_ONLY）：
        // DK 的 UNLOCKED / LEAVE_CHECK / ACTING / 落锁链 不是 mgr 状态，靠共享控制器活动态排除。
        val canHit = p.canHitByLink() &&
            !doorDk.active && !leaveCheckDk.active && !leaveDk.active && !leaveDk.lockAckPending
        if (!canHit) {
            val why = "状态=" + (p.phaseName() ?: "未知") +
                (if (leaveCheckDk.active) ",离开确认中" else "") +
                (if (doorDk.active) ",门窗口期" else "") +
                (if (leaveDk.active || leaveDk.lockAckPending) ",落锁链中" else "")
            val wall = System.currentTimeMillis()
            if (why != lastDkHitSkipWhy || wall - lastDkHitSkipAt >= 60_000L) {
                lastDkHitSkipWhy = why
                lastDkHitSkipAt = wall
                EventLog.info(TAG_DIRECT, "连接态信号未接管|" + why + "|rssi=$rssi（同类 1 分钟内只记一次）")
            }
        }
        val wallNow = System.currentTimeMillis()
        val screenOn = BleEnv.screenOn()
        val enter = BleConfig.enterFor(screenOn)
        val judge = BleConfig.shouldJudge(screenOn)
        val v = BleHitDetector.onSignal(wallNow, rssi, BleHitDetector.Src.LINK, enter, judge, canHit)
        if (!v.hit) return
        EventLog.info(
            TAG_DIRECT,
            "达解锁条件|连接口径 rssi=" + rssi + "|enter=" + enter + "|phase=" + (p.phaseName() ?: "-"),
        )
        val accepted = BleLocalExec.onHit(wallNow, p.currentAddress())
        if (accepted) {
            BleAutoLock.onUnlocked()
        } else {
            EventLog.warn(TAG_DIRECT, "命中但本地未接管（见上一条 BLE_DIRECT）→ 保留落锁会话")
            BleAutoLock.onUnlockWithheld()
            try {
                BleHitDetector.onUnlockNotSent()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 6.1.33：DK 会话关闭（BleSessionManager.onClosed）—— 与 legacy 探针 onClosed 同口径：
     * 离开确认未完成/落锁链没发出落锁帧且**非主动断开** → 交云端兜底（一次）；
     * 随后清控制器状态、门窗口按断链落岛、清收尾定时。
     */
    fun onDkSessionClosed(reason: BleLink.CloseReason, at: Long) {
        try {
            val p = port ?: return
            if (p.caps.probeDrivesControllers) return
            val chainWaitingLock = leaveDk.onSessionClosed(at)
            val leaveUnfinished = leaveCheckDk.isUnfinished || chainWaitingLock
            if (leaveUnfinished && reason !is BleLink.CloseReason.Normal && !leaveCheckDk.cloudNotified) {
                EventLog.info(TAG_FLOW, "离开确认中断链 → 交云端兜底（" + reason.text + "）")
                if (leaveCheckDk.claimCloudNotify()) {
                    try {
                        BleLocalExec.lockViaCloud("离开确认中断链（" + reason.text + "）")
                    } catch (t: Throwable) {
                        EventLog.warn(TAG_FLOW, "云端兜底投递失败：" + t.javaClass.simpleName)
                    }
                }
            }
            leaveCheckDk.onSessionClosed()
            // 6.4.9（docs/150）：DK 离开确认会话结束仍未取得连接态 RSSI → 回退广播态判定（连续 2 帧 < exit）
            try {
                LeaveExitFallback.onLeaveUnavailable("DK 会话结束未取得连接态 RSSI（" + reason.text + "）")
            } catch (_: Throwable) {
            }
            doorDk.onSessionClosed(at, reason.text)
            dkCloseAt = 0L
        } catch (t: Throwable) {
            EventLog.warn(TAG_FLOW, "DK 会话关闭处理异常：" + t.javaClass.simpleName + "|" + t.message)
        }
    }

    private fun currentLeaveB(): Int = try {
        BleConfig.leaveBFor(BleConfig.enterFor(BleEnv.screenOn()))
    } catch (_: Throwable) {
        -75
    }

    /** 离车 → 落锁闸门 → 本地落锁链；没有可用本地会话 → 返回 false 由调用方走云端兜底。 */
    fun onLeave(why: String, now: Long): Boolean {
        return try {
            val p = port ?: return false
            val leaveActive = if (p.caps.probeDrivesControllers) p.isLeaveCheckActive() else leaveCheckDk.active
            if (leaveActive) {
                EventLog.info(TAG_DIRECT, "离开确认进行中 → 由连接态三帧趋势决断|why=$why")
                needTick()
                return true
            }
            if (!p.isUsable(now)) {
                EventLog.info(TAG_DIRECT, "无可用本地会话 → 交云端兜底落锁|why=$why")
                return false
            }
            // ★ 6.1.27：落锁门禁（车速/上电状态），与云端 runLockFlow 同口径
            val g = BleGates.lock(now, p, why)
            if (g.blocked) {
                try {
                    BleAutoLock.onLockBlocked()
                } catch (_: Throwable) {
                }
                return true
            }
            val ok = if (p.caps.probeDrivesControllers) {
                // legacy：探针内的 LeaveLockFlow 实例执行（同款控制器）
                p.startLeaveLock(now, g.wantOff)
            } else {
                // DK：BleFlow 持有的 LeaveLockFlow 实例执行
                leaveDk.start(now, g.wantOff)
            }
            val label = if (p.family == "legacy") "legacy" else p.family
            if (ok) {
                needTick()
                EventLog.info(
                    TAG_DIRECT,
                    "离车落锁 → $label 落锁链已开始|下电=" + g.wantOff +
                        "|顺序=" + (if (g.wantOff) "下电→等powerGear=1→落锁→关窗" else "落锁") +
                        "|why=" + why,
                )
            } else {
                EventLog.warn(
                    TAG_DIRECT,
                    "离车落锁：$label 落锁链未能开始（原因见上一条 ${p.logTag}）|why=$why",
                )
            }
            return true
        } catch (t: Throwable) {
            EventLog.error(TAG_DIRECT, "onLeave 异常，回落云端：" + t.javaClass.simpleName + "|" + t.message)
            false
        }
    }

    // ───────────── 云端兜底回调 / pending 闭环（两族统一）─────────────

    @Volatile private var pendingCloudLink = false
    @Volatile private var cloudWindowDeadline = 0L
    @Volatile private var cloudWindowOwned = false
    @Volatile private var cloudWindowClosed = false
    @Volatile private var cloudPendingTries = 0
    @Volatile private var lastCloudRetryAt = 0L
    @Volatile private var lastCloudAddr: String? = null

    fun onCloudUnlockAccepted(now: Long, reconnect: Boolean, address: String?, why: String) {
        try {
            val p = port ?: return
            // 6.3.5（docs/130）：云端解锁受理 → 车要重新解锁了，解除落锁建连抑制
            CloudLockGuard.clear()
            // 6.3.7：云端已受理 → 解除 LINK_ONLY 结束后的预热抑制
            warmSuppressAt = 0L
            if (!reconnect) {
                clearCloudState()
                p.dropLocalAfterCloudUnlock(why)
                return
            }
            if (!address.isNullOrEmpty()) lastCloudAddr = address
            cloudPendingTries = 0
            lastCloudRetryAt = now
            cloudWindowOwned = false
            cloudWindowClosed = false
            val m1 = isM1()
            cloudWindowDeadline = if (m1) now + doorWindowMs() else 0L
            pendingCloudLink = true
            val ok = p.reconnectCloud(now, address, cloudWindowDeadline)
            if (ok) {
                needTick()
                EventLog.info(
                    TAG_DIRECT,
                    "云端解锁已受理 → 本地会话已处理（复用已认证会话 / LINK_ONLY 重启握手 / 拆旧重建）|addr=" +
                        (address ?: "-") + "|" + why +
                        (if (m1) "|门窗口计时自受理起 " + (doorWindowMs() / 1000) + "s" else ""),
                )
            } else {
                EventLog.warn(TAG_DIRECT, "云端解锁受理后本地会话处理未成功（原因见上一条 ${p.logTag}）|" + why)
            }
        } catch (t: Throwable) {
            EventLog.error(TAG_DIRECT, "云端兜底解锁后重连入口异常：" + t.javaClass.simpleName + "|" + t.message)
        }
    }

    fun onCloudPowerSent(now: Long, why: String) {
        try {
            val p = port ?: return
            if (p.caps.probeDrivesControllers) {
                p.onCloudPowerSent(now, why)
                return
            }
            if (doorDk.active) {
                doorDk.markCloudPowerSent(now)
                needTick()
            } else {
                dkPendingCloudPowerAt = now
                EventLog.info(TAG_FLOW, "云端上电已发出（M2 云端兜底）→ 等本地重连会话建立后复核 powerGear=3|" + why)
            }
        } catch (t: Throwable) {
            EventLog.warn(TAG_FLOW, "云端上电本地复核登记异常：" + t.javaClass.simpleName)
        }
    }

    fun onCloudPowerFailed(now: Long, why: String) {
        try {
            val p = port ?: return
            if (p.caps.probeDrivesControllers) {
                p.onCloudPowerFailed(why)
                return
            }
            dkPendingCloudPowerAt = 0L
            doorDk.clearCloudPowerSent(why)
        } catch (_: Throwable) {
        }
    }

    private fun tryReconnectPendingCloud(now: Long, address: String?): Boolean {
        val p = port ?: return false
        if (!pendingCloudLink || cloudWindowOwned) return false
        if (cloudWindowDeadline > 0L && now >= cloudWindowDeadline) return false
        if (p.hasActiveLocalSession()) return false
        if (now - lastCloudRetryAt < CLOUD_PENDING_RETRY_GAP_MS) return false
        if (cloudPendingTries >= CLOUD_PENDING_MAX_TRIES) return false
        if (!address.isNullOrEmpty()) lastCloudAddr = address
        lastCloudRetryAt = now
        cloudPendingTries++
        val ok = p.reconnectCloud(now, lastCloudAddr, cloudWindowDeadline)
        if (ok) {
            EventLog.info(
                TAG_FLOW,
                "云端兜底解锁待闭环（尚未拿到车门状态）→ 本地重连第 " + cloudPendingTries +
                    "/" + CLOUD_PENDING_MAX_TRIES + " 次|intent=CLOUD|addr=" + (lastCloudAddr ?: "-"),
            )
        }
        return ok
    }

    private fun stepCloudPending(now: Long, p: FamilyPort) {
        // 已进入门窗口 / 本地会话就绪 → 闭环成立
        if (pendingCloudLink && !cloudWindowOwned && p.isCloudWindowEntered(now)) {
            pendingCloudLink = false
            val deadline = cloudWindowDeadline
            val m1 = isM1()
            if (deadline > 0L) {
                cloudWindowOwned = true
                cloudWindowDeadline = 0L
                EventLog.info(TAG_FLOW, "云端兜底本地闭环已建立（认证通过 → 门窗口，后续门位/电源走本地状态帧）")
            }
            if (!p.caps.probeDrivesControllers) {
                // DK：由共享 DoorPowerFlow 开门窗口 / 等云端上电复核（legacy 探针在 enterUnlocked 已开）
                if (deadline > 0L && m1) {
                    doorDk.start(now, cloudM1 = true, deadlineOverride = deadline, skipDoorPower = false)
                } else {
                    doorDk.start(now, cloudM1 = false, deadlineOverride = 0L, skipDoorPower = true)
                }
                val pps = dkPendingCloudPowerAt
                if (pps > 0L) {
                    dkPendingCloudPowerAt = 0L
                    doorDk.markCloudPowerSent(pps)
                }
                needTick()
            }
            return
        }
        // 门窗口到期仍未闭环：放弃待办、拆未完成会话、收一次岛 CLOSE
        if (cloudWindowDeadline > 0L && !cloudWindowOwned && now >= cloudWindowDeadline) {
            cloudWindowDeadline = 0L
            if (pendingCloudLink) {
                pendingCloudLink = false
                EventLog.warn(TAG_FLOW, "云端兜底门窗口到期（本地重连仍未拿到车门状态）→ 放弃等待本地门位")
            }
            val ph = p.abandonUnfinishedSession(now)
            if (ph != null) {
                EventLog.info(TAG_FLOW, "云端兜底门窗口到期 → 拆掉未完成的本地重连会话（phase=$ph）")
            }
            if (!cloudWindowClosed) {
                cloudWindowClosed = true
                BleIslands.report(IslandEvent.TYPE_CLOSE)
                EventLog.info(TAG_FLOW, "云端兜底门窗口到期 → 岛 CLOSE（计时自云端解锁受理起）")
            }
            return
        }
        // 待闭环期间定时重连（2s 节流、≤3 次）
        if (pendingCloudLink && !cloudWindowOwned && !p.hasActiveLocalSession()) {
            if (now - lastCloudRetryAt >= CLOUD_PENDING_RETRY_GAP_MS &&
                cloudPendingTries < CLOUD_PENDING_MAX_TRIES &&
                (cloudWindowDeadline <= 0L || now < cloudWindowDeadline)
            ) {
                lastCloudRetryAt = now
                cloudPendingTries++
                val ok = p.reconnectCloud(now, lastCloudAddr, cloudWindowDeadline)
                if (ok) {
                    EventLog.info(
                        TAG_FLOW,
                        "云端兜底解锁待闭环（尚未拿到车门状态）→ 本地重连第 " + cloudPendingTries +
                            "/" + CLOUD_PENDING_MAX_TRIES + " 次|intent=CLOUD|addr=" + (lastCloudAddr ?: "-"),
                    )
                    needTick()
                }
            }
        }
    }

    // ───────────── DK 本地解锁结果收敛 ─────────────

    @Volatile private var dkUnlockSentWall = 0L

    fun onLocalUnlockSent(now: Long) {
        try {
            val p = port ?: return
            if (p.caps.probeDrivesControllers) return
            dkUnlockSentWall = System.currentTimeMillis()
            BleIslands.report(IslandEvent.TYPE_UNLOCK_SEND)
            EventLog.info(TAG_FLOW, "本地解锁已发出（UNLOCK_SEND）")
        } catch (t: Throwable) {
            EventLog.warn(TAG_FLOW, "解锁已发出上报异常：" + t.javaClass.simpleName)
        }
    }

    fun onLocalActionResult(action: Int, ok: Boolean, sent: Boolean, evidence: String, now: Long) {
        if (action != BleFrameCodec.Cmd.UNLOCK) return
        try {
            val p = port ?: return
            if (p.caps.probeDrivesControllers) return
            val wall = System.currentTimeMillis()
            if (ok) {
                val el = if (dkUnlockSentWall > 0L) (wall - dkUnlockSentWall).coerceAtLeast(0L) else 0L
                dkUnlockSentWall = 0L
                BleIslands.report(IslandEvent.TYPE_UNLOCK_OK, elapsedMs = el)
                EventLog.info(TAG_FLOW, "本地解锁已确认|" + evidence + "|耗时=" + el + "ms")
                if (!ConfigStore.bleAutoPower) {
                    EventLog.info(TAG_FLOW, "自动上电未开 → 解锁后立即断连（门窗口无意义）")
                    doorDk.clearDeadline()
                    dkCloseAt = now + 300L
                } else {
                    doorDk.start(now, cloudM1 = false, deadlineOverride = 0L, skipDoorPower = false)
                    // M2 解锁上电：等解锁确认再投云端上电（与 legacy 探针同口径）
                    if (ConfigStore.blePowerMode.equals("M2", ignoreCase = true) && !doorDk.powerSent) {
                        doorDk.requestPower("解锁上电", now)
                    }
                }
                needTick()
            } else {
                dkUnlockSentWall = 0L
                BleIslands.report(IslandEvent.TYPE_UNLOCK_FAIL)
                EventLog.warn(TAG_FLOW, "本地解锁未确认|sent=" + sent + "|" + evidence)
                if (!sent) {
                    rollbackUnlockNotSent("DK 本地解锁未发出：" + evidence)
                }
            }
        } catch (t: Throwable) {
            EventLog.warn(TAG_FLOW, "本地解锁结果处理异常：" + t.javaClass.simpleName)
        }
    }

    private fun rollbackUnlockNotSent(why: String) {
        try {
            BleHitDetector.onUnlockNotSent()
        } catch (_: Throwable) {
        }
        try {
            BleAutoLock.reset()
        } catch (_: Throwable) {
        }
        EventLog.warn(TAG_FLOW, "解锁未发出 → 回滚命中状态并清落锁会话|" + why)
    }

    // ───────────── 时钟 ─────────────

    fun tick(now: Long) {
        try {
            val p = port ?: return
            p.tick(now)
            // 云端兜底 pending 闭环：两族统一在这里推进（legacy 探针的解锁/门窗口由 enterUnlocked 接管）
            stepCloudPending(now, p)
            if (p.caps.probeDrivesControllers) return
            leaveDk.tick(now)
            leaveCheckDk.tick(now)
            doorDk.tick(now)
            if (dkCloseAt > 0L && now >= dkCloseAt) {
                dkCloseAt = 0L
                doorDk.onSessionClosed(now, "收尾")
                leaveDk.onSessionClosed(now)
                p.closeLocal(now, "门窗口/上电确认收尾")
            }
        } catch (t: Throwable) {
            EventLog.error(TAG_FLOW, "tick 异常：" + t.javaClass.simpleName + "|" + t.message)
        }
    }

    fun isBusy(): Boolean {
        val p = port ?: return false
        if (p.isBusy()) return true
        if (pendingCloudLink || cloudWindowDeadline > 0L) return true
        if (p.caps.probeDrivesControllers) return false
        return doorDk.active || leaveDk.active || leaveDk.lockAckPending || leaveCheckDk.active ||
            dkCloseAt > 0L || dkPendingCloudPowerAt > 0L
    }

    fun describe(): String {
        val p = port ?: return "未初始化"
        val pending = if (pendingCloudLink) "|pendingCloudLink" else ""
        return if (p.caps.probeDrivesControllers) {
            p.describe() + pending
        } else {
            p.describe() + pending +
                (if (doorDk.active) "|window" else "") +
                (if (leaveCheckDk.active) "|leaveCheck" else "") +
                (if (leaveDk.active || leaveDk.lockAckPending) "|leaveChain" else "")
        }
    }

    // ───────────── 配置 / 状态清理 ─────────────

    private fun isM1(): Boolean =
        ConfigStore.bleAutoPower && ConfigStore.blePowerMode.equals("M1", ignoreCase = true)

    private fun doorWindowMs(): Long {
        val sec = ConfigStore.windowSeconds.coerceIn(10, 300)
        return sec * 1000L
    }

    private fun clearCloudState() {
        pendingCloudLink = false
        cloudWindowDeadline = 0L
        cloudWindowOwned = false
        cloudWindowClosed = false
        cloudPendingTries = 0
        lastCloudRetryAt = 0L
        lastCloudAddr = null
        dkPendingCloudPowerAt = 0L
    }

    private fun clearFlowState() {
        clearCloudState()
        doorDk.reset()
        leaveDk.reset()
        leaveCheckDk.reset()
        dkCloseAt = 0L
        dkUnlockSentWall = 0L
        lastTriggeredWarmSkipAt = 0L
        warmSuppressAt = 0L
        lastWarmSuppressLogAt = 0L
    }
}
