package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract

/**
 * 云端落锁后的「离开确认建连」抑制窗口（6.3.5，docs/130）。
 *
 * 【为什么需要】云端兜底落锁受理/复核成功后，车已经锁上了；随后人继续走远、
 * 广播 RSSI 跌破离开阈值 A，`BleScanHook` 仍会走 `onLeaving` 拉起一次本地
 * LEAVE_CHECK 建链 + 握手（12-21 15:56:54 实测多连约 8 s），最后又因 30 s
 * 安静期被拦下不落锁。安静期只管「不落锁」，不管「不建连」，所以在这里补一个
 * 建连抑制窗口。
 *
 * 【语义】时间戳 `stampMs` = 最近一次「云端落锁受理」或「复核确认已锁」的壁钟时刻：
 *  · [noteAccepted]  云端受理 `LOCKDOOR`（`runLockFlow` 里 `sendLock` 返回 true）
 *  · [noteConfirmed] 车况复核 `lockOk=true`（`publishLockOutcome`，窗口重新起算）
 *  · [noteFailed]    复核明确未达成（`lockOk=false`）→ 立即解除，让本地离开确认可补锁
 *  · [clear]         本地/云端解锁被受理、总开关关/换绑时清除（车又解开了，之后离开要能再判）
 *
 * 窗口长度 [BridgeContract.BLE_CLOUD_LOCK_SUPPRESS_MS]（默认 60 s），自然过期。
 * 状态在蓝牙注入进程内，重启蓝牙进程后清零（旧落锁不应跨进程存活）。
 *
 * 【线程】打点在 `EXEC` / `VERIFY` 线程，查询在扫描回调线程 —— 故 `@Synchronized`
 * + `@Volatile`。纯逻辑、无 Android 依赖，与 [BleHitDetector] 同风格。
 */
object CloudLockGuard {

    @Volatile
    private var stampMs: Long = 0L

    /** 云端落锁已受理（`LOCKDOOR` 被受理）。 */
    @JvmOverloads
    @Synchronized
    fun noteAccepted(now: Long = System.currentTimeMillis()) {
        stampMs = now
    }

    /** 云端落锁复核确认已锁（`lockOk=true`）→ 窗口从此刻重新起算。 */
    @JvmOverloads
    @Synchronized
    fun noteConfirmed(now: Long = System.currentTimeMillis()) {
        stampMs = now
    }

    /** 云端落锁复核明确未达成（`lockOk=false`）→ 立即解除抑制，允许本地补锁。 */
    @Synchronized
    fun noteFailed() {
        stampMs = 0L
    }

    /** 清除抑制（重新解锁 / 总开关关 / 换绑）。 */
    @Synchronized
    fun clear() {
        stampMs = 0L
    }

    /** 距抑制窗口结束还剩多少毫秒（≤0 表示不在窗口内）。 */
    @JvmOverloads
    @Synchronized
    fun remainMs(now: Long = System.currentTimeMillis()): Long {
        val at = stampMs
        if (at <= 0L) return 0L
        val remain = at + BridgeContract.BLE_CLOUD_LOCK_SUPPRESS_MS - now
        return if (remain > 0L) remain else 0L
    }
}
