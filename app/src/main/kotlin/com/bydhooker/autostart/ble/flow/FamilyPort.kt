package com.bydhooker.autostart.ble.flow

import com.bydhooker.autostart.ble.BleFrameCodec

/**
 * 族无关业务编排（[BleFlow]）需要的**引擎能力端口**。
 *
 * 6.1.31（docs/113 方案 B）：
 * - legacy 族实现 = [LegacyPort]（包装 `LegacyNear` / `LegacyDirectProbe`，生产行为零变化）；
 * - DK 族实现 = [DkPort]（包装 `BleSessionManager` / `BleStatusStore`）。
 *
 * 业务编排（闸门、云端兜底、重连闭环、门窗口/上电、离车落锁链、岛/通知）只在 [BleFlow] 一份；
 * 认证、建链、造帧、状态解码、协议能力差异留在这里。
 */
interface FamilyPort {

    data class Caps(
        /** DK 有 0x32 锁态真值；legacy 无（落锁靠 0x24 回执 + 门位/电源复核）。 */
        val hasLockStateTruth32: Boolean,
        /** DK 可从 0x36/0x32 取档位（未实车）；legacy 只有电源挡位。 */
        val hasGearFromStatus: Boolean,
        /** 本地 0x02 上电能力位；统一阶段两族都只走云端 RUNENGINENODRIVE。 */
        val localPowerOn: Boolean,
        /**
         * true = 本地业务控制器（[DoorPowerFlow]/[LeaveLockFlow]）由探针 tick 驱动
         * （legacy：探针内部持有同款实例，phase 信号判据在探针）；false = 由 [BleFlow] 驱动 DK 侧实例。
         * 两边用的是同一份控制器实现，只是宿主不同。
         */
        val probeDrivesControllers: Boolean,
        val supportsWarm: Boolean,
        /**
         * 6.1.33：连接态 RSSI 三帧递减离开确认（[LeaveCheckFlow]）是否可用。
         * 两族均为 true：DK 连接态 RSSI 轮询与 legacy 同口径（BleLink 500 ms 节流 +
         * [com.bydhooker.autostart.ble.BleSessionManager] 常驻滚动喂帧）。
         */
        val supportsLeaveCheck: Boolean,
    )

    /** 结果回调（DK 动作完成时给 BleFlow 做落岛/链条推进）。 */
    data class ActionResult(
        val action: Int,
        val ok: Boolean,
        /** 控车帧是否真的进了写队列。 */
        val sent: Boolean,
        val evidence: String,
    )

    val family: String
    val logTag: String
    val caps: Caps

    // ───────────── 生命周期 / 时钟 ─────────────
    fun reset()
    fun tick(now: Long)
    fun isBusy(): Boolean
    fun describe(): String

    // ───────────── 会话能力 ─────────────
    fun isUsable(now: Long): Boolean
    fun isLocalUsable(now: Long): Boolean
    fun stateBrief(): String
    fun phaseName(): String?
    fun isLeaveCheckActive(): Boolean = false

    fun requestUnlock(now: Long, addr: String?): Boolean
    fun warm(now: Long, addr: String?): Boolean
    fun beginLeaveCheck(now: Long, addr: String?): Boolean

    /**
     * 6.1.33：当前会话是否具备进入离开确认的条件（legacy：探针相位/解锁是否下发，内部自判；
     * DK：已认证且链路就绪，等价 legacy 的 `authOk && link.isReady`）。
     * BleFlow 只在 DK 侧调用它驱动共享 [LeaveCheckFlow]。
     */
    fun canBeginLeaveCheck(now: Long): Boolean = isUsable(now)

    /**
     * 6.1.33：解锁指令是否真的发出过（legacy 探针按会话自管 `unlockDispatched`；
     * DK 由 DkPort 跟踪：本地解锁帧入队 / 云端兜底受理重连 → true，会话结束/新预热 → false）。
     */
    fun isUnlockDispatched(): Boolean = false
    fun startLeaveLock(now: Long, wantOff: Boolean): Boolean

    /** 6.3.12：连接态 RSSI 命中判定是否接受当前会话状态（legacy 相位 / DK 状态各自实现）。 */
    fun canHitByLink(): Boolean = false

    /** 6.3.12：当前广播地址（连接态 RSSI 命中时交 [com.bydhooker.autostart.hook.ble.BleLocalExec.onHit]）。 */
    fun currentAddress(): String? = null

    // ───────────── 云端兜底 / 重连闭环 ─────────────
    /** 重连到云端兜底会话（legacy=新建 Intent.CLOUD 探针；DK=open 无动作会话）。 */
    fun reconnectCloud(now: Long, addr: String?, windowDeadline: Long): Boolean
    /** 是否已有本地会话在跑（建链/认证/预热/可用）—— pending 重连时避免冲掉正在建立的会话。 */
    fun hasActiveLocalSession(): Boolean
    /** 云端兜底重连是否已进入门窗口/会话就绪（legacy=phase UNLOCKED；DK=READY）。 */
    fun isCloudWindowEntered(now: Long): Boolean
    /** 门窗口到期时拆掉未完成的本地重连会话；返回被拆会话的阶段名（null=没有需要拆的）。 */
    fun abandonUnfinishedSession(now: Long): String? = null
    fun dropLocalAfterCloudUnlock(why: String)
    fun onCloudPowerSent(now: Long, why: String)
    fun onCloudPowerFailed(why: String)

    // ───────────── 车况读取（未知 = null / -1）─────────────
    fun doorOpen(now: Long): Boolean?
    fun powerGear(now: Long): Int
    fun gear(now: Long): Int

    // ───────────── DK 共享编排用的底层动作原语 ─────────────
    /** 发一条本地控车指令；返回是否已受理（入队）。（legacy 链在探针内，不调用） */
    fun sendLocalAction(
        action: Int,
        tag: String,
        now: Long,
        onDone: ((ActionResult) -> Unit)? = null,
    ): Boolean = false

    /** 最近一条本地状态帧的时刻（判"下电后新帧 powerGear==1"用）；未知 = -1。 */
    fun lastStateFrameAt(now: Long): Long = -1L

    /** 主动结束本地会话（门窗口到期/上电确认后收尾）。 */
    fun closeLocal(now: Long, why: String) {}

    companion object {
        fun actionName(action: Int): String = when (action) {
            BleFrameCodec.Cmd.UNLOCK -> "UNLOCK"
            BleFrameCodec.Cmd.LOCK -> "LOCK"
            BleFrameCodec.Cmd.AC_OFF -> "AC_OFF"
            BleFrameCodec.Cmd.CLOSE_WINDOW -> "CLOSE_WINDOW"
            BleFrameCodec.Cmd.POWER_ON -> "POWER_ON"
            else -> "0x" + String.format(java.util.Locale.US, "%02X", action and 0xFF)
        }
    }
}
