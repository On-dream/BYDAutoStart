package com.bydhooker.autostart.ble.flow

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.hook.ble.BleCarBt
import com.bydhooker.autostart.island.IslandEvent

/**
 * **门窗口 / 门开上电 / 本地复核** 共享业务状态机（6.1.32，docs/113 Phase 4）。
 *
 * 从 `LegacyDirectProbe` 的 `enterUnlocked / stepUnlocked / tryPowerOn / requestPower`
 * 与 `BleFlow` 的 DK 门窗口段合并而来 —— 两族共用这一份：
 *
 * - 解锁确认 → 开门窗口（M1 云端兜底沿用受理时刻的截止，不重复报岛 OPEN）；
 * - 每秒读缓存门位：主驾门开 → 云端上电 `RUNENGINENODRIVE`（单发不重试）；
 * - 成功判据只认本地状态帧 `powerGear==3`（`VERIFY_OK`）；超时 `VERIFY_PENDING`；
 * - 窗口到期 → 收岛 CLOSE / 断连；会话断开时同样按未确认/未收窗口落岛。
 *
 * 线程：调用方保证 [tick] 在单线程（BleDirect ticker / 探针 tick）驱动；
 * 云端上电回调可能在 EXEC 线程写 [powerConfirmDeadline]，字段用 `@Volatile`。
 */
class DoorPowerFlow(private val host: Host) {

    interface Host {
        fun powerGear(now: Long): Int
        fun doorOpen(now: Long): Boolean?
        fun doorRawText(): String
        fun btConnected(): Boolean
        fun hasPowerExecutor(): Boolean
        fun requestCloudPower(why: String, onAccepted: (Boolean) -> Unit)
        /** 安排延迟收尾（探针写 closeAt，DK 写 dkCloseAt）。 */
        fun scheduleClose(now: Long, delayMs: Long)
        /** 立即收尾（窗口到期）。 */
        fun closeNow(now: Long)
        fun log(msg: String)
    }

    @Volatile var active = false
        private set

    @Volatile var deadline = 0L
        private set

    @Volatile var windowMs = 60_000L
        private set

    @Volatile var openIslandSent = false
        private set

    @Volatile var powerSent = false
        private set

    @Volatile var powerSentAt = 0L
        private set

    @Volatile var powerConfirmed = false
        private set

    @Volatile var powerConfirmDeadline = 0L
        private set

    @Volatile private var cloudPowerSentAt = 0L
    @Volatile private var lastDoorCheckAt = 0L
    @Volatile private var skipDoorPower = false

    fun reset() {
        active = false
        deadline = 0L
        windowMs = 60_000L
        openIslandSent = false
        powerSent = false
        powerSentAt = 0L
        powerConfirmed = false
        powerConfirmDeadline = 0L
        cloudPowerSentAt = 0L
        lastDoorCheckAt = 0L
        skipDoorPower = false
    }

    /** 云端上电已发出（M2 云端兜底）：让本地状态帧复核 `powerGear==3`，不重复发指令。 */
    fun markCloudPowerSent(at: Long) {
        cloudPowerSentAt = at
        host.log("云端上电已发出 → 等本地状态帧复核 powerGear=3（M2 云端兜底）")
        if (active) applyCloudPowerSent(at)
    }

    /** 云端上电未受理/失败：取消本地复核等待（岛已由 sendStart 报 FAIL）。 */
    fun clearCloudPowerSent(why: String) {
        cloudPowerSentAt = 0L
        if (active && !powerConfirmed) {
            powerSent = false
            powerConfirmDeadline = 0L
        }
        host.log("云端上电未受理/失败 → 取消本地复核等待|" + why)
    }

    private fun applyCloudPowerSent(at: Long) {
        powerSent = true
        powerSentAt = at
        powerConfirmed = false
        powerConfirmDeadline = at + POWER_CONFIRM_TIMEOUT_MS
    }

    /**
     * 解锁确认 → 进入门窗口。
     *
     * @param cloudM1 云端兜底解锁 M1（岛 OPEN 已在受理时发出，窗口截止沿用 [deadlineOverride]）
     * @param deadlineOverride 云端受理时刻算出的窗口截止（0 = 未注入）
     * @param skipDoorPower true = 门开不触发本地上电（云端 M2 由上电链路自己发）
     */
    fun start(now: Long, cloudM1: Boolean, deadlineOverride: Long, skipDoorPower: Boolean) {
        val winSec = ConfigStore.windowSeconds.coerceIn(10, 300)
        windowMs = winSec * 1000L
        active = true
        deadline = if (cloudM1 && deadlineOverride > 0L) deadlineOverride else now + windowMs
        this.skipDoorPower = skipDoorPower
        lastDoorCheckAt = 0L
        powerSent = false
        powerConfirmed = false
        powerConfirmDeadline = 0L
        openIslandSent = false
        val cps = cloudPowerSentAt
        if (cps > 0L) {
            applyCloudPowerSent(cps)
            host.log("云端上电已发出（M2 云端兜底）→ 等本地状态帧复核 powerGear=3")
        }
        host.log(
            "已解锁 → 开窗口期|" + (windowMs / 1000) + "s|门位=" + host.doorRawText(),
        )
        // 岛 S0「等待开门上电」：只有 M1（开门上电）且自动上电开着才建岛
        // （M2 的上电岛在解锁确认那刻就走了 SEND，无窗口；关了自动上电只有解锁三件套）。
        if (ConfigStore.bleAutoPower &&
            ConfigStore.blePowerMode.equals("M1", ignoreCase = true)
        ) {
            openIslandSent = true
            if (cloudM1 && deadlineOverride > 0L) {
                host.log(
                    "岛 OPEN 已在云端解锁受理时开启（计时自受理起，剩余 " +
                        ((deadline - now).coerceAtLeast(0L) / 1000) + "s）",
                )
            } else {
                val remain = (deadline - now).coerceAtLeast(0L)
                BleIslands.report(IslandEvent.TYPE_OPEN, deadlineMs = remain)
            }
        }
    }

    /** 离开确认切换相位时清窗口截止（旧探针 enterLeaveCheck 同口径）。 */
    fun clearDeadline() {
        deadline = 0L
        active = false
    }

    /**
     * 6.3.7：LINK_ONLY 保持连接的顺延截止（用户口径「遇到 M1 开窗则顺延至开窗结束」；
     * M2 顺延到上电复核截止）。
     *
     * 返回 >0 时表示 LINK_ONLY 至少要保活到这个时刻（取三者最大）：
     * - 门窗口截止（M1 开窗后）；
     * - 上电复核截止（M2 云端上电已发出后）；
     * - 云端上电刚发出但门窗口控制器尚未激活时的复核预算。
     */
    fun linkOnlyHoldDeadline(): Long {
        var d = 0L
        if (active && deadline > d) d = deadline
        if (powerConfirmDeadline > d) d = powerConfirmDeadline
        if (cloudPowerSentAt > 0L && !powerConfirmed) {
            val e = cloudPowerSentAt + POWER_CONFIRM_TIMEOUT_MS
            if (e > d) d = e
        }
        return d
    }

    /** 主驾门是否开（null = 未知）—— 由 host 给缓存值。 */
    fun tick(now: Long) {
        if (!active) return
        // 上电本地复核
        if (powerSent && !powerConfirmed && host.powerGear(now) == 3) {
            powerConfirmed = true
            powerConfirmDeadline = 0L
            val el = if (powerSentAt > 0L) (now - powerSentAt).coerceAtLeast(0L) else 0L
            BleIslands.report(IslandEvent.TYPE_VERIFY_OK, elapsedMs = el)
            host.log("上电确认|powerGear=3（本地复核）|断连")
            host.scheduleClose(now, 300L)
            return
        }
        // 本地复核超时：如实落「未确认」，不谎报成功
        if (powerSent && !powerConfirmed && powerConfirmDeadline > 0L && now >= powerConfirmDeadline) {
            powerConfirmDeadline = 0L
            BleIslands.report(IslandEvent.TYPE_VERIFY_PENDING)
            host.log(
                "上电未确认|本地复核 " + (POWER_CONFIRM_TIMEOUT_MS / 1000) +
                    "s 超时|powerGear=" + host.powerGear(now) + "|不重试",
            )
        }
        if (deadline > 0L && now >= deadline) {
            host.log("门窗口期到（" + (windowMs / 1000) + "s）→ 断连")
            if (openIslandSent && !powerSent) {
                openIslandSent = false
                BleIslands.report(IslandEvent.TYPE_CLOSE)
            }
            active = false
            deadline = 0L
            host.closeNow(now)
            return
        }
        if (now - lastDoorCheckAt < 1_000L) return
        lastDoorCheckAt = now
        if (host.doorOpen(now) == true && !powerSent) tryPowerOn(now)
    }

    /**
     * 门开上电判定（单帧主驾门开 → 单发云端上电；`bleUnlockPowerCheck` 开且已通电不发）。
     */
    private fun tryPowerOn(now: Long) {
        if (powerSent) return
        if (skipDoorPower) return
        if (!ConfigStore.bleAutoPower) return
        if (ConfigStore.bleUnlockPowerCheck) {
            val bt = try {
                host.btConnected()
            } catch (_: Throwable) {
                false
            }
            val pg = host.powerGear(now)
            if (bt || pg == 3) {
                powerSent = true
                host.log("主驾门开，但车机 BT 已连接／powerGear=" + pg + "（本来就通电）→ 不发上电")
                return
            }
        }
        requestPower("主驾门开", now)
    }

    /** 请求云端上电（`RUNENGINENODRIVE`，单发不重试）。解锁上电 M2 也直接调这里。 */
    fun requestPower(why: String, now: Long) {
        powerSent = true
        powerSentAt = now
        powerConfirmDeadline = now + POWER_CONFIRM_TIMEOUT_MS
        if (!host.hasPowerExecutor()) {
            powerConfirmDeadline = 0L
            host.log("$why → 请求云端上电，但无执行方（探针模式）→ 本次不发")
            return
        }
        host.log(
            "$why → 请求云端上电（RUNENGINENODRIVE，单发不重试；" +
                "本地复核上限 " + (POWER_CONFIRM_TIMEOUT_MS / 1000) + "s）",
        )
        try {
            host.requestCloudPower(why) { accepted ->
                if (accepted) {
                    host.log("云端上电已受理|$why|等本地复核 powerGear=3")
                } else {
                    powerConfirmDeadline = 0L
                    host.log("云端上电未受理|$why|本次不重试")
                }
            }
        } catch (t: Throwable) {
            powerConfirmDeadline = 0L
            host.log("云端上电投递异常：" + t.javaClass.simpleName)
        }
    }

    /**
     * 会话断开 / 收尾：本地复核没等到结果 → `VERIFY_PENDING`；否则窗口还开着 → `CLOSE`。
     * 与 6.1.30 探针 onClosed 的落岛口径一致。
     */
    fun onSessionClosed(now: Long, reasonText: String) {
        if (powerConfirmDeadline > 0L && !powerConfirmed) {
            powerConfirmDeadline = 0L
            BleIslands.report(IslandEvent.TYPE_VERIFY_PENDING)
            host.log("上电未确认|链路断开时仍未见 powerGear=3（" + reasonText + "）")
            openIslandSent = false // VERIFY_PENDING 已是终态，不另发 CLOSE 把它顶掉
        } else if (openIslandSent) {
            openIslandSent = false
            BleIslands.report(IslandEvent.TYPE_CLOSE)
        }
        active = false
        deadline = 0L
        lastDoorCheckAt = 0L
    }

    companion object {
        /** 复核超时对标云端链路原设定（60s）。 */
        const val POWER_CONFIRM_TIMEOUT_MS = BridgeContract.DEF_VERIFY_TIMEOUT_MS_M2
    }
}
