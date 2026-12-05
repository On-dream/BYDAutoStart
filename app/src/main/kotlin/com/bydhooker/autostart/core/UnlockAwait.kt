package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.crypto.WatchRequest
import com.bydhooker.autostart.model.Credential

/**
 * 「解锁真正完成」的等待判据（3.4.11 从 `M2Runner` 抽出，M2 与 BLE 岛共用）。
 *
 * 两个信号取先到（2026-11-09 09:00 真机实测驱动）：
 * - **信号 A：`mqttRemoteResult` 回执**（code=0，实测解锁后约 1 s 到达）。
 *   ⚠️ 只在官方 App 宿主进程有效；蓝牙进程里没有该宿主 ⇒ 恒等不到，靠信号 B。
 * - **信号 B：车况 `doorLock != 2`**（2=已锁；实测解锁后 2→1，约 4~5 s）。
 *
 * 判据是**车端真实执行**的证据（回执只说明云端受理，不代表车已解锁）——
 * 这正是 BLE 岛「解锁成功」用它而非"云端受理"的原因（3.4.11 用户拍板）。
 */
object UnlockAwait {

    /** 等待解锁完成的上限（超时返回 false，调用方自行兜底）。 */
    const val TIMEOUT_MS = 8000L

    /** 门锁字段「已锁」取值（E 路线 rt-result 实测；解锁后变 1）。 */
    const val DOOR_LOCK_LOCKED = 2

    /** 信号轮询粒度（ms）：等待期间以 100 ms 检查回执，回执到达后近乎立即返回。 */
    private const val SIGNAL_POLL_MS = 100L

    /**
     * 前 N ms 只等回执、不查车况（车况一次约 1 s，会拖慢对回执的响应）。
     * 300 ms 的取舍经过见 `M2Runner` 的 `RECEIPT_ONLY_MS` 注释。
     */
    private const val RECEIPT_ONLY_MS = 300L

    /**
     * 等待解锁真正完成（本事件最多 [TIMEOUT_MS]）。
     *
     * @param startTs 本次解锁的起点（回执到达时间 >= 它即视为「解锁回执」）
     * @return true = 已确认解锁完成；false = 超时（调用方兜底）
     */
    fun awaitDone(cred: Credential, startTs: Long): Boolean {
        val deadline = startTs + TIMEOUT_MS
        val doorFallbackAt = startTs + RECEIPT_ONLY_MS
        while (System.currentTimeMillis() < deadline) {
            // ① 回执信号：100 ms 粒度检查（回执实测约 1 s 到达，是主判据；仅官方 App 宿主有效）
            if (ReceiptSignal.receivedAfter(startTs)) {
                EventLog.debug("STATUS", "解锁回执已到（code=${ReceiptSignal.lastCode}）")
                return true
            }
            val now = System.currentTimeMillis()
            if (now < doorFallbackAt) {
                // 前 300 ms 只等信号：车况查询单次约 1 s，若此时去查会把回执响应推迟约 1 s
                try {
                    Thread.sleep(SIGNAL_POLL_MS)
                } catch (_: InterruptedException) {
                    return false
                }
                continue
            }
            // ② 回执迟迟不来 → 用门锁状态兜底（实测解锁后 2→1，约 4~5 s）
            val f = try {
                WatchRequest.fetchFreshStatus(cred, maxTries = 2)
            } catch (_: Throwable) {
                null
            }
            if (f != null) {
                val age = System.currentTimeMillis() / 1000 - f.timeSec
                EventLog.debug(
                    "STATUS",
                    "等待解锁：age=${age}s，doorLock=${f.doorLockFL}，vehicleState=${f.vehicleState}，powerGear=${f.powerGear}",
                )
                // ★ 2026-12-05：取帧层已不再按年龄重试，超龄帧也会交回来，**这里必须自己卡**。
                //   否则一份 10 分钟前的 `doorLock=1` 会立刻被判成"本次解锁成功"，
                //   后续上电就少了这道等待。30 s 依据见 BridgeContract 字段级帧龄表。
                if (age <= BridgeContract.FRAME_MAX_AGE_LOCK_SEC &&
                    f.doorLockFL != null && f.doorLockFL != DOOR_LOCK_LOCKED
                ) {
                    return true
                }
            }
            // 查询期间回执可能已到，立刻补一次检查
            if (ReceiptSignal.receivedAfter(startTs)) {
                EventLog.debug("STATUS", "解锁回执已到（code=${ReceiptSignal.lastCode}）")
                return true
            }
            // 2026-12-05：取帧会话有 1.5 s 节流，命中节流时 fetchFreshStatus 会**立刻**返回
            // 上一次的结论 —— 这里若不睡就会变成 8 s 的忙等（每轮打一行 STATUS）。
            // 原实现靠"阻塞 1~2 s 的 fetch"自然限速，现在补上这个节奏。
            try {
                Thread.sleep(SIGNAL_POLL_MS)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }
}
