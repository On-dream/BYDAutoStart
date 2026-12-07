package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.crypto.WatchRequest
import com.bydhooker.autostart.model.Credential
/**
 * 唤醒的唯一出口（2026-12-06，`docs/67` §4.2 U2）。
 *
 * 【为什么必须收成一个出口】唤醒现在有 5 个来源：预热失败后的段二、开窗期 10 s 节拍、
 * 上电复核 +3 s、落锁/下电复核 +5 s、以及旧的「连续无数据」自愈。它们分属不同线程
 * （扫描线程 / NetExecutor / EXEC / VERIFY），如果各自判断"该不该发"，就会出现
 * 「+23 和 +26 连发两响」——云端只会被多打一次，车端不会多采一次。
 *
 * 所以：**只在真正发出那一刻判**，用一个 3 s 地板统一去重。被挡下的那一发
 * **要落一行日志**，否则复盘时无法区分「没发」与「被去重」。
 *
 * 【3 s 而不是 30 s】旧 `AWAKE_MIN_GAP_MS=30 s` 是"别把云端打爆"的猜测；实测 4 连发
 * 4/4 `code=0` 无限流（`docs/63` §3）。而 10 s 节拍与 +3 s 复核唤醒必然落在 3 s 内，
 * 30 s 地板会把节拍整条打死。
 */
object WakeGate {

    /** 上一次**真正发出**唤醒的时刻（0 = 本进程还没发过）。 */
    @Volatile private var lastAt = 0L

    /** 距上次真正发出过了多久（ms）；没发过返回 Long.MAX_VALUE。 */
    fun sinceLastMs(now: Long = System.currentTimeMillis()): Long =
        if (lastAt <= 0L) Long.MAX_VALUE else (now - lastAt).coerceAtLeast(0L)

    /**
     * 发一发唤醒（含 3 s 去重地板）。
     *
     * @param why 中文原因，进日志
     * @return true = 真的发出去了一发；false = 被去重 / 无凭据 / 网络失败
     */
    fun awake(cred: Credential?, why: String): Boolean {
        if (cred == null) {
            EventLog.warn("AWAKE", "无凭据，跳过唤醒（$why）")
            return false
        }
        // 【夜间闸门不放在这里（2026-12-06 02:0x 修正）】
        // `docs/67` D9 要停的是「BLE 判定的预热与节拍」——那两处已经在调用侧挡了
        // （预热看 `BleConfig.nightBlocked`；命中/开窗本身就以 `judge=true` 为前提，
        // 夜间未开夜间可用时根本不会发生）。若把闸门放在这个统一出口上，
        // **落锁/下电的复核唤醒**也会在夜里被挡掉 —— 那会让"夜间落锁下电"因为取不到帧
        // 而退化（车速未知 ⇒ 下电拒绝），属于把节能做成了功能缺失。
        val now = System.currentTimeMillis()
        val since = sinceLastMs(now)
        if (since < BridgeContract.WAKE_DEDUP_MS) {
            EventLog.debug(
                "AWAKE",
                "跳过唤醒（$why）：距上次 ${since}ms，未满 ${BridgeContract.WAKE_DEDUP_MS}ms 去重地板",
            )
            return false
        }
        lastAt = now
        EventLog.info("AWAKE", "唤醒车端：$why")
        val ok = try {
            WatchRequest.awake(cred)
        } catch (t: Throwable) {
            false
        }
        if (!ok) EventLog.warn("AWAKE", "唤醒请求未成功（$why，详见同刻 AWAKE 日志）")
        return ok
    }

    /** 复位（换车 / 关总开关）。 */
    fun reset() {
        lastAt = 0L
    }
}
