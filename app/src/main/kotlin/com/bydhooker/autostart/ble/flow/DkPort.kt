package com.bydhooker.autostart.ble.flow

import com.bydhooker.autostart.ble.BleCalibration
import com.bydhooker.autostart.ble.BleFrameCodec
import com.bydhooker.autostart.ble.BleSessionManager
import com.bydhooker.autostart.ble.Gear
import com.bydhooker.autostart.ble.Tri
import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.core.EventLog

/**
 * DK 族端口（6.1.31 docs/113 方案 B）。
 *
 * 包装 [BleSessionManager] / [BleStatusStore]，向 [BleFlow] 暴露与会话/车况/动作原语：
 * 认证、建链、造帧、状态解码留在 DK 引擎；闸门、云端兜底、重连闭环、门窗口/上电、
 * 离车落锁链、岛/通知全部走 [BleFlow]（与 legacy 同一份业务编排）。
 *
 * 注意：DK **无实车**。本实现只到编译/离线级，所有行为以 legacy 实车口径对齐，不能称已验证。
 */
class DkPort(
    private val mgr: BleSessionManager,
    private val now: () -> Long,
    private val onAddress: (String?) -> Unit,
) : FamilyPort {

    override val family: String = "dk"
    override val logTag: String = "BLE_DK"
    override val caps = FamilyPort.Caps(
        hasLockStateTruth32 = true,
        hasGearFromStatus = true,
        localPowerOn = false,
        probeDrivesControllers = false,
        supportsWarm = true,
        // 6.1.33：DK 接入连接态 RSSI 三帧递减离开确认（与 legacy 同一份 LeaveCheckFlow/LeaveTrend）；
        // 连接态 RSSI 轮询（BleLink 500ms 节流）由 BleSessionManager 默认开启。
        supportsLeaveCheck = true,
    )

    /** 最近一次广播地址（DK 用常规 BleLinkAndroid.open，地址由 BleDirect 持有）。 */
    @Volatile
    private var address: String? = null

    /**
     * 6.1.33：会话内「解锁指令真的发出过」——常驻离开检查的前置条件（同 legacy 探针 `unlockDispatched`）。
     * 本地解锁帧入队（onActionSent）/ 云端兜底受理重连（reconnectCloud）→ true；
     * 新预热会话 / 会话关闭 → false。
     */
    @Volatile
    private var unlockDispatched = false

    /** 6.3.11（docs/136）：LINK_ONLY 云端受理拆旧重建中 —— onSessionClosed 不清 unlockDispatched。 */
    @Volatile
    private var cloudRebuildPending = false

    /** 6.3.12（docs/137）：最近一次会话关闭时刻（断连冷却 60 s 的起点；0=无）。 */
    @Volatile
    private var lastClosedAt = 0L
    private var lastCoolLogAt = 0L

    override fun isUnlockDispatched(): Boolean = unlockDispatched

    /** 6.3.12：连接态 RSSI 命中判定用（DK 状态对齐 legacy 相位集合）。 */
    override fun canHitByLink(): Boolean = try {
        when (mgr.state) {
            BleSessionManager.State.AUTHING,
            BleSessionManager.State.SETTLING,
            BleSessionManager.State.READY,
            BleSessionManager.State.LINK_ONLY,
            -> true
            else -> false
        }
    } catch (_: Throwable) {
        false
    }

    override fun currentAddress(): String? = address

    init {
        mgr.onActionSent = { req ->
            if (req.action == BleFrameCodec.Cmd.UNLOCK) {
                unlockDispatched = true
                BleFlow.onLocalUnlockSent(now())
            }
        }
        // 6.1.33：连接态 RSSI 与 legacy 同口径（BleSessionManager tick 里 500ms 节流轮询）
        // → BleFlow：常驻滚动喂趋势缓冲 + 已解锁且跌破 B 自动拉起 LEAVE_CHECK。
        mgr.onLinkRssi = { rssi, at -> BleFlow.onDkLinkRssi(rssi, at) }
        mgr.onSessionClosed = { reason, at ->
            val rebuilding = cloudRebuildPending
            if (!cloudRebuildPending) unlockDispatched = false
            cloudRebuildPending = false
            // 6.3.12：断连冷却起点（LINK_ONLY 结束走预热抑制、拆旧重建立即重开均不计冷却，同 legacy）
            if (!mgr.lastCloseWasLinkOnly && !rebuilding) lastClosedAt = at
            BleFlow.onDkSessionClosed(reason, at)
        }
        // 6.3.7：LINK_ONLY 结束（超时/踢链）且云端未受理 → 预热抑制（与 legacy 同口径）
        mgr.onLinkOnlyEnded = { why -> BleFlow.suppressWarm(why) }
        // 6.3.12：离开确认冷启动会话（Source.BLE_LEAVE）认证通过 → 拉起 LEAVE_CHECK（同 legacy Intent.LEAVE）
        mgr.onLeaveSessionReady = { at -> BleFlow.onDkLeaveSessionReady(at) }
    }

    /** 6.3.12：断连冷却 60 s（只挡 WARM / LEAVE；CLOUD/COMMAND 不受限，同 legacy）。 */
    private fun inCooldown(now: Long, intent: String): Boolean {
        val start = lastClosedAt
        if (start <= 0L) return false
        val cd = BridgeContract.DEF_BLE_WARM_COOLDOWN_SEC * 1000L
        val since = now - start
        if (since >= cd) return false
        if (now - lastCoolLogAt >= 10_000L) {
            lastCoolLogAt = now
            EventLog.info(
                TAG,
                "断连冷却中（还剩 " + ((cd - since) / 1000) + "s）→ 暂不建连|intent=$intent",
            )
        }
        return true
    }

    private fun updateAddress(addr: String?) {
        if (addr.isNullOrEmpty()) return
        address = addr
        try {
            onAddress(addr)
        } catch (_: Throwable) {
        }
    }

    override fun reset() {
        try {
            if (mgr.isBusy || mgr.queueSize > 0) mgr.close(now(), "teardown")
        } catch (_: Throwable) {
        }
        unlockDispatched = false
        lastClosedAt = 0L
        lastCoolLogAt = 0L
    }

    override fun tick(now: Long) = mgr.tick(now)

    override fun isBusy(): Boolean = mgr.isBusy || mgr.queueSize > 0

    override fun describe(): String = try {
        "dk|state=" + mgr.state + "|queue=" + mgr.queueSize +
            "|auth=" + mgr.isAuthenticated + "|addr=" + (address ?: "-") +
            "|链路RSSI=" + (if (mgr.lastLinkRssi == Int.MIN_VALUE) "-" else mgr.lastLinkRssi.toString()) +
            "|" + mgr.snapshot(now()).summary()
    } catch (t: Throwable) {
        "dk|描述异常：" + t.javaClass.simpleName
    }

    override fun isUsable(now: Long): Boolean = try {
        mgr.isUsable
    } catch (_: Throwable) {
        false
    }

    override fun isLocalUsable(now: Long): Boolean = try {
        mgr.isLocalUsable
    } catch (_: Throwable) {
        false
    }

    override fun stateBrief(): String = try {
        val snap = mgr.snapshot(now())
        "state=" + mgr.state + ",auth=" + mgr.isAuthenticated + ",queue=" + mgr.queueSize +
            "," + snap.summary()
    } catch (t: Throwable) {
        "state=" + mgr.state + ",描述异常=" + t.javaClass.simpleName
    }

    override fun phaseName(): String? = try {
        mgr.state.name
    } catch (_: Throwable) {
        null
    }

    override fun requestUnlock(now: Long, addr: String?): Boolean {
        updateAddress(addr)
        val accepted = mgr.request(BleFrameCodec.Cmd.UNLOCK, BleSessionManager.Source.BLE_NEAR, now) { r ->
            BleFlow.onLocalActionResult(
                BleFrameCodec.Cmd.UNLOCK, r.ok, r.sent, r.evidence, this.now(),
            )
        }
        if (accepted) EventLog.info(TAG, "靠近命中 → DK 本地解锁请求已受理|addr=" + (address ?: "-"))
        return accepted
    }

    override fun warm(now: Long, addr: String?): Boolean {
        updateAddress(addr)
        if (inCooldown(now, "WARM")) return false
        if (mgr.state != BleSessionManager.State.IDLE || mgr.isBusy) return false
        val ok = mgr.open(now, BleSessionManager.Source.BLE_NEAR, BridgeContract.BLE_WARM_WINDOW_MS)
        if (ok) {
            // 新预热会话：等同 legacy 新探针 unlockDispatched=false（没发过解锁不自动落锁）
            unlockDispatched = false
            EventLog.info(
                TAG,
                "WARMING 建连|addr=" + (address ?: "-") + "|窗口=" +
                    (BridgeContract.BLE_WARM_WINDOW_MS / 1000) + "s",
            )
        }
        return ok
    }

    /**
     * 6.1.33：DK 的离开确认由 BleFlow 的共享 LeaveCheckFlow 驱动（`beginDkLeaveCheck`），
     * 这里只做会话资格判定：已认证且链路就绪（等价 legacy `authOk && link.isReady`）。
     */
    override fun canBeginLeaveCheck(now: Long): Boolean = try {
        // 6.4.9（docs/150）：离开确认不要求握手成功 —— 链路就绪可读连接态 RSSI 即算可进入 LEAVE_CHECK
        mgr.isLinkReady
    } catch (_: Throwable) {
        false
    }

    /**
     * 6.3.12（docs/137）：无可用会话时新建「离开确认」会话（对齐 legacy `Intent.LEAVE` 冷启动）：
     * 认证通过由 `mgr.onLeaveSessionReady` 回调拉起 LEAVE_CHECK；冷却 60 s 约束同 legacy。
     */
    override fun beginLeaveCheck(now: Long, addr: String?): Boolean {
        updateAddress(addr)
        if (inCooldown(now, "LEAVE")) return false
        if (mgr.state != BleSessionManager.State.IDLE || mgr.isBusy) return false
        val ok = mgr.open(now, BleSessionManager.Source.BLE_LEAVE, BridgeContract.BLE_WARM_WINDOW_MS)
        if (ok) {
            // 新离开确认会话：等同 legacy Intent.LEAVE attach 重置（没发过解锁）
            unlockDispatched = false
            EventLog.info(TAG, "离开确认建连（无已认证会话）|addr=" + (address ?: "-"))
        }
        return ok
    }

    override fun startLeaveLock(now: Long, wantOff: Boolean): Boolean = false

    override fun reconnectCloud(now: Long, addr: String?, windowDeadline: Long): Boolean {
        updateAddress(addr)
        // 云端已发解锁 ⇒ 等同 legacy Intent.CLOUD 的 unlockDispatched=true（常驻离开检查生效）
        unlockDispatched = true
        // 云端兜底重连：重置断连冷却起点（同 legacy reconnectAfterCloudUnlock）
        lastClosedAt = 0L
        // 正在退避重连的旧会话让位给云端重连
        mgr.cancelRelink()
        val st = mgr.state
        // 6.3.12（docs/137）：已认证（READY/SETTLING）→ 复用现有连接进门窗口（对齐 legacy adoptCloudUnlock）
        if (st == BleSessionManager.State.READY || st == BleSessionManager.State.SETTLING) {
            if (mgr.adoptCloudUnlock(now, windowDeadline)) {
                EventLog.info(
                    TAG,
                    "云端解锁已受理 → 复用已认证本地会话进窗口（不拆链）|state=" + st +
                        "|addr=" + (address ?: "-"),
                )
                return true
            }
        }
        // 6.3.11/6.3.12（docs/136/137）：LINK_ONLY / AUTHING / LINKING / ACTING → 拆旧重建（对齐 legacy）
        if (st != BleSessionManager.State.IDLE) {
            cloudRebuildPending = true
            val ok = mgr.rebuildForCloud(now, windowDeadline)
            if (!ok) cloudRebuildPending = false
            if (ok) {
                EventLog.info(
                    TAG,
                    (if (st == BleSessionManager.State.LINK_ONLY) "云端解锁已受理 → LINK_ONLY 原连接不可信"
                    else "云端解锁已受理 → 会话未就绪（$st）") +
                        " → 拆旧重建（新建 CLOUD 会话认证）|addr=" + (address ?: "-"),
                )
            }
            return ok
        }
        val hold = if (windowDeadline > now) windowDeadline - now else BridgeContract.BLE_WARM_WINDOW_MS
        val ok = mgr.open(now, BleSessionManager.Source.CLOUD, hold)
        if (ok) {
            EventLog.info(
                TAG,
                "云端兜底解锁已受理 → 重置重连次数并本地重连（只负责获取车门状态）|addr=" +
                    (address ?: "-") + "|retries=0|intent=CLOUD",
            )
        }
        return ok
    }

    override fun hasActiveLocalSession(): Boolean =
        mgr.state != BleSessionManager.State.IDLE || mgr.isBusy || mgr.isRelinking

    /** 6.3.12：与 legacy `UNLOCKED` 对齐的时刻 = 已认证且链路就绪（SETTLING 即算进门窗口）。 */
    override fun isCloudWindowEntered(now: Long): Boolean = try {
        mgr.isAuthenticated && mgr.isLinkReady
    } catch (_: Throwable) {
        false
    }

    override fun abandonUnfinishedSession(now: Long): String? {
        val st = mgr.state
        if (st == BleSessionManager.State.IDLE) return null
        try {
            mgr.close(now, "云端兜底门窗口到期")
        } catch (_: Throwable) {
        }
        return st.name
    }

    override fun dropLocalAfterCloudUnlock(why: String) {
        try {
            if (mgr.state != BleSessionManager.State.IDLE || mgr.isBusy) {
                mgr.close(now(), "云端兜底解锁后拆旧会话")
            }
        } catch (_: Throwable) {
        }
        EventLog.info(TAG, "云端兜底解锁已受理（自动上电未开）→ 拆旧会话、不重连|" + why)
    }

    override fun onCloudPowerSent(now: Long, why: String) {
        // 6.3.7：M2 云端上电已发出 → LINK_ONLY 保持连接顺延到上电复核截止
        try {
            mgr.extendLinkOnly(now + DoorPowerFlow.POWER_CONFIRM_TIMEOUT_MS)
        } catch (_: Throwable) {
        }
        EventLog.info(TAG, "云端上电已发出（M2 云端兜底）→ 本地复核 powerGear=3|" + why)
    }

    override fun onCloudPowerFailed(why: String) {
        EventLog.info(TAG, "云端上电未受理（M2 云端兜底）→ 取消本地复核|" + why)
    }

    override fun doorOpen(now: Long): Boolean? = try {
        mgr.snapshot(now).driverDoorOpen
    } catch (_: Throwable) {
        null
    }

    /** 统一电源挡位口径（与 legacy 0x23 powerGear 对齐）：3=上电，1=下电，-1=未知。 */
    override fun powerGear(now: Long): Int = try {
        when (mgr.snapshot(now).power) {
            Tri.ON -> 3
            Tri.OFF -> 1
            Tri.UNKNOWN -> -1
        }
    } catch (_: Throwable) {
        -1
    }

    /** 统一档位口径：1=P 2=R 3=N 4=D，-1=未知。 */
    override fun gear(now: Long): Int = try {
        when (mgr.snapshot(now).gear) {
            Gear.P -> 1
            Gear.R -> 2
            Gear.N -> 3
            Gear.D -> 4
            else -> -1
        }
    } catch (_: Throwable) {
        -1
    }

    override fun sendLocalAction(
        action: Int,
        tag: String,
        now: Long,
        onDone: ((FamilyPort.ActionResult) -> Unit)?,
    ): Boolean {
        val accepted = mgr.request(action, BleSessionManager.Source.BLE_NEAR, now) { r ->
            try {
                onDone?.invoke(FamilyPort.ActionResult(action, r.ok, r.sent, r.evidence))
            } catch (t: Throwable) {
                EventLog.warn(TAG, "动作回调异常|" + tag + "|" + t.javaClass.simpleName)
            }
        }
        if (!accepted) EventLog.warn(TAG, "本地动作被拒（队列满/会话不可用）|" + tag +
            "|action=" + FamilyPort.actionName(action))
        return accepted
    }

    override fun lastStateFrameAt(now: Long): Long = try {
        val snap = mgr.snapshot(now)
        var max = -1L
        for (t in intArrayOf(0x23, 0x28, 0x32, 0x36)) {
            val at = snap.lastAt[t] ?: continue
            if (at > max) max = at
        }
        max
    } catch (_: Throwable) {
        -1L
    }

    override fun closeLocal(now: Long, why: String) {
        try {
            if (mgr.state != BleSessionManager.State.IDLE || mgr.isBusy) mgr.close(now, why)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "BLE_DK"
    }
}
