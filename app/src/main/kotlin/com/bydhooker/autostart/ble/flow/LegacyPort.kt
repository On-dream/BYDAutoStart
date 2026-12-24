package com.bydhooker.autostart.ble.flow

import com.bydhooker.autostart.ble.BleFrameCodec
import com.bydhooker.autostart.ble.BleLink
import com.bydhooker.autostart.ble.direct.LegacyNear
import com.bydhooker.autostart.ble.legacy.LegacyDirectProbe

/**
 * legacy 族端口（6.1.31 起，docs/113 方案 B；6.1.32 Phase 4 完成业务去重）。
 *
 * 纯转发 `LegacyNear` / `LegacyDirectProbe` 的协议能力；业务编排统一在 [BleFlow] +
 * [BleGates] + [DoorPowerFlow] + [LeaveLockFlow] + [BleIslands]：
 * 探针内部持有一份同款共享控制器实例（门窗口/上电/落锁链）。`caps.probeDrivesControllers = true`
 * 表示控制器 tick 由探针相位驱动（LEAVE_CHECK 连接态 RSSI 趋势属 legacy 专有信号判据）。
 */
class LegacyPort(
    private val newLink: (String) -> BleLink?,
) : FamilyPort {

    override val family: String = "legacy"
    override val logTag: String = "BLE_NEAR"
    override val caps = FamilyPort.Caps(
        hasLockStateTruth32 = false,
        hasGearFromStatus = false,
        localPowerOn = false,
        probeDrivesControllers = true,
        supportsWarm = true,
        supportsLeaveCheck = true,
    )

    override fun reset() = LegacyNear.reset()

    override fun tick(now: Long) = LegacyNear.tick(now)

    override fun isBusy(): Boolean = LegacyNear.isBusy()

    override fun describe(): String = LegacyNear.describe()

    override fun isUsable(now: Long): Boolean = LegacyNear.isUsable(now)

    override fun isLocalUsable(now: Long): Boolean = LegacyNear.isLocalUsable(now)

    override fun stateBrief(): String = LegacyNear.stateBrief()

    override fun phaseName(): String? = LegacyNear.phase()?.name

    override fun isLeaveCheckActive(): Boolean =
        LegacyNear.phase() == LegacyDirectProbe.Phase.LEAVE_CHECK

    override fun requestUnlock(now: Long, addr: String?): Boolean =
        LegacyNear.request(BleFrameCodec.Cmd.UNLOCK, now, addr, newLink)

    override fun warm(now: Long, addr: String?): Boolean = LegacyNear.warm(now, addr, newLink)

    override fun beginLeaveCheck(now: Long, addr: String?): Boolean =
        LegacyNear.beginLeaveCheck(now, addr, newLink)

    override fun startLeaveLock(now: Long, wantOff: Boolean): Boolean =
        LegacyNear.startLeaveLock(now, wantOff)

    override fun canHitByLink(): Boolean = LegacyNear.canHitByLink()

    override fun currentAddress(): String? = LegacyNear.currentAddress()

    override fun reconnectCloud(now: Long, addr: String?, windowDeadline: Long): Boolean =
        LegacyNear.reconnectAfterCloudUnlock(now, addr, newLink, windowDeadline)

    override fun hasActiveLocalSession(): Boolean = LegacyNear.hasActiveSession()

    override fun isCloudWindowEntered(now: Long): Boolean = LegacyNear.isUnlockedPhase()

    override fun abandonUnfinishedSession(now: Long): String? = LegacyNear.abandonPendingSession(now)

    override fun dropLocalAfterCloudUnlock(why: String) = LegacyNear.dropLocalAfterCloudUnlock(why)

    override fun onCloudPowerSent(now: Long, why: String) = LegacyNear.onCloudPowerSent(now, why)

    override fun onCloudPowerFailed(why: String) = LegacyNear.onCloudPowerFailed(why)

    override fun doorOpen(now: Long): Boolean? = LegacyNear.doorOpen(now)

    override fun powerGear(now: Long): Int = LegacyNear.powerGear(now)

    override fun gear(now: Long): Int = LegacyNear.gearState(now)
}
