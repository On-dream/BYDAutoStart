package com.bydhooker.autostart.ble.flow

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.core.EventLog
import com.bydhooker.autostart.hook.ble.BleCarBt
import com.bydhooker.autostart.hook.ble.BleStatusCache

/**
 * 解锁 / 落锁闸门（6.1.27 用户定稿口径）—— **族无关的一份**。
 *
 * 从 `BleDirect` legacy 分支原样抽出（6.1.31 docs/113），legacy / DK 共用：
 * - 解锁：`bleUnlockPowerCheck` 开 → 只看上电状态（BT 已连 → 本地 `powerGear` → 云端
 *   `ONCE_UNLOCK` 单次基线）；关 → 只看车速（`ONCE_UNLOCK` 基线 > 限值拦）；未知放行。
 * - 落锁：`bleAutoLockPowerOff` 关 → 只看上电状态（pg==3 拦）；开 → 看车速（> 限值拦，
 *   静止才 `wantOff=true`，未知仍落锁但不下电）。
 *
 * 阈值、超时、基线槽名与日志文案都保持 legacy 6.1.30 原样（实车日志可作回归基线）。
 */
object BleGates {

    private const val TAG = "BLE_DIRECT"

    data class UnlockResult(
        val blocked: Boolean,
        /** 放行时的判定摘要（BleFlow 写「闸门通过|…」日志用）；拦下时为空。 */
        val text: String,
    )

    data class LockResult(
        val blocked: Boolean,
        val wantOff: Boolean,
        val text: String,
    )

    enum class LockBlock { NONE, POWERED, MOVING }

    data class LockVerdict(
        val block: LockBlock,
        val wantOff: Boolean,
    )

    /** 解锁闸门（可能阻塞等单次基线 ≤5s，调用方必须在 GATE/BleDirect 线程上，不能是扫描回调线程）。 */
    fun unlock(now: Long, port: FamilyPort): UnlockResult {
        if (ConfigStore.bleUnlockPowerCheck) {
            val btOn = try {
                BleCarBt.connected()
            } catch (_: Throwable) {
                false
            }
            val localPg = if (btOn) 3 else port.powerGear(now)
            val cloudPg = if (!btOn && localPg < 0) {
                // 校验车况打开时不校验车速，但上电状态要取一次基线拿 powerGear
                // （与车速共用同一次不唤醒基线；未知按未上电放行）。
                BleStatusCache.beginOnceNoWake(BleStatusCache.ONCE_UNLOCK, "解锁门禁（校验车况）")
                BleStatusCache.awaitOnceNoWake(
                    BleStatusCache.ONCE_UNLOCK,
                    BridgeContract.BLE_BASELINE_FETCH_TIMEOUT_MS,
                )
                val p = BleStatusCache.oncePowerGear(BleStatusCache.ONCE_UNLOCK)
                BleStatusCache.consumeOnce(BleStatusCache.ONCE_UNLOCK, "解锁门禁（校验车况）")
                p
            } else -1
            val pg = if (btOn) 3 else if (localPg >= 0) localPg else cloudPg
            if (pg == 3) {
                val src = if (btOn) "车机BT已连接"
                else if (localPg == 3) "本地0x23 powerGear=3"
                else "云端基线 powerGear=3"
                EventLog.warn(
                    TAG,
                    "闸门 ⓐ 拦下：上电状态（" + src + "，pgCheck=on，不校验车速）→ " +
                        "本次不解锁；状态机保持 TRIGGERED（按设计不重试）",
                )
                return UnlockResult(blocked = true, text = "")
            }
            return UnlockResult(
                blocked = false,
                text = "pgCheck=on,pg=" + (if (pg < 0) "未知" else pg.toString()) + "(放行)",
            )
        }
        BleStatusCache.beginOnceNoWake(BleStatusCache.ONCE_UNLOCK, "解锁门禁（校验车速）")
        val v = BleStatusCache.awaitOnceNoWake(
            BleStatusCache.ONCE_UNLOCK,
            BridgeContract.BLE_BASELINE_FETCH_TIMEOUT_MS,
        )
        val sp = BleStatusCache.onceSpeedKmh(BleStatusCache.ONCE_UNLOCK)
        BleStatusCache.consumeOnce(BleStatusCache.ONCE_UNLOCK, "解锁门禁")
        if (v == BleStatusCache.SPEED_MOVING) {
            EventLog.warn(
                TAG,
                "闸门 ⓑ 拦下：车速=" + sp + " km/h > " +
                    BridgeContract.BLE_SPEED_LIMIT_KMH +
                    "（pgCheck=off）→ 本次不解锁；状态机保持 TRIGGERED（按设计不重试）",
            )
            return UnlockResult(blocked = true, text = "")
        }
        return UnlockResult(
            blocked = false,
            text = "speed=" + (if (sp.isNaN()) "未知" else sp.toString()) + "(放行)",
        )
    }

    /**
     * 落锁门禁**纯判定**（族无关一份）：调用方负责取输入（BT / 本地 powerGear / 云端单次基线），
     * 这里只决定「拦（上电 / 车速）/ 放行要不要下电」。
     *
     * - 落锁下电关窗关：只看上电状态（BT 已连 / 本地 pg / 基线 pg；pg==3 拦，未知放行），不下电；
     * - 落锁下电关窗开：只看车速（> 限值拦；静止 wantOff=true；未知放行但不下电）。
     */
    fun lockVerdict(
        powerCfg: Boolean,
        btOn: Boolean,
        localPg: Int,
        baselinePg: Int,
        speedVerdict: Int,
        speedKmh: Double,
    ): LockVerdict {
        // ★ 6.3.7（用户拍板）：落锁**恒校验车速** —— 无论落锁下电开关与 pg 是否已知，
        //   行驶中一律不落锁（12-23 01:11 实测 speed=96 km/h 时仅靠 powerGear=3 挡下）。
        if (speedVerdict == BleStatusCache.SPEED_MOVING) {
            return LockVerdict(LockBlock.MOVING, false)
        }
        if (!powerCfg) {
            val pg = if (btOn || localPg >= 0) localPg else baselinePg
            return if (pg == 3) {
                LockVerdict(LockBlock.POWERED, false)
            } else {
                LockVerdict(LockBlock.NONE, false)
            }
        }
        return LockVerdict(LockBlock.NONE, speedVerdict == BleStatusCache.SPEED_STILL)
    }

    /** 落锁闸门（可能阻塞等单次基线；调用方需在非扫描线程）。 */
    fun lock(now: Long, port: FamilyPort, why: String): LockResult {
        // 6.4.8（docs/149）：新一轮落锁判定开始 —— 上一轮消费/失败留下的槽位先清掉，
        // 否则 beginOnceNoWake 被「槽位占用 state=4」跳过 → 车速未知 → 只锁不下电。
        BleStatusCache.resetOnceIfConsumed(BleStatusCache.ONCE_LOCK, "落锁门禁新起")
        val powerCfg = ConfigStore.bleAutoLockPowerOff
        val btOn = try {
            BleCarBt.connected()
        } catch (_: Throwable) {
            false
        }
        val localPg = if (btOn) 3 else port.powerGear(now)
        var baselinePg = -1
        var speedVerdict = BleStatusCache.SPEED_UNKNOWN
        var speedKmh = Double.NaN
        if (!powerCfg) {
            // 6.3.7：下电关闭档同样取 LOCK 单次基线的 speed（恒校验车速）；pg 仅在本地未知时兜底。
            if (!btOn) {
                BleStatusCache.beginOnceNoWake(BleStatusCache.ONCE_LOCK, "落锁门禁（下电关闭档，恒校验车速）")
                speedVerdict = BleStatusCache.awaitOnceNoWake(
                    BleStatusCache.ONCE_LOCK,
                    BridgeContract.BLE_BASELINE_FETCH_TIMEOUT_MS,
                )
                speedKmh = BleStatusCache.onceSpeedKmh(BleStatusCache.ONCE_LOCK)
                if (localPg < 0) baselinePg = BleStatusCache.oncePowerGear(BleStatusCache.ONCE_LOCK)
                BleStatusCache.consumeOnce(BleStatusCache.ONCE_LOCK, "落锁门禁")
            }
        } else {
            BleStatusCache.beginOnceNoWake(BleStatusCache.ONCE_LOCK, "落锁门禁（下电开启档）")
            speedVerdict = BleStatusCache.awaitOnceNoWake(
                BleStatusCache.ONCE_LOCK,
                BridgeContract.BLE_BASELINE_FETCH_TIMEOUT_MS,
            )
            speedKmh = BleStatusCache.onceSpeedKmh(BleStatusCache.ONCE_LOCK)
            BleStatusCache.consumeOnce(BleStatusCache.ONCE_LOCK, "落锁门禁")
        }
        val v = lockVerdict(powerCfg, btOn, localPg, baselinePg, speedVerdict, speedKmh)
        if (v.block == LockBlock.MOVING) {
            EventLog.warn(
                TAG,
                "落锁闸门拦下：车速=" + speedKmh + " km/h > " +
                    BridgeContract.BLE_SPEED_LIMIT_KMH +
                    "（恒校验车速）→ 本次不落锁|why=$why",
            )
            return LockResult(blocked = true, wantOff = false, text = "speed=$speedKmh")
        }
        if (v.block == LockBlock.POWERED) {
            EventLog.warn(
                TAG,
                "落锁闸门拦下：上电状态（pg=3，落锁下电关窗=off）→ 本次不落锁|why=$why",
            )
            return LockResult(blocked = true, wantOff = false, text = "pg=3")
        }
        if (!powerCfg) {
            val pg = if (btOn || localPg >= 0) localPg else baselinePg
            return LockResult(
                blocked = false,
                wantOff = false,
                text = "pgCheck=off,pg=" + (if (pg < 0) "未知" else pg.toString()),
            )
        }
        return LockResult(
            blocked = false,
            wantOff = v.wantOff,
            text = "speed=" + (if (speedKmh.isNaN()) "未知" else speedKmh.toString()) +
                ",wantOff=" + v.wantOff,
        )
    }
}
