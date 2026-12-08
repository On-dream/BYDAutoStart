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

    /**
     * `force = true` 时的最小间隔（2026-12-08，5.1.5）。
     *
     * 它**不是节拍**，只防「轮询间隔被配得极小」（`pollIntervalMs` 下限 500 ms）时
     * 打成请求风暴。正常配置（2 s tick）下永远不生效 —— 也就是「每次取帧前都能发出去」。
     */
    private const val FORCE_MIN_GAP_MS = 1_000L

    /** 配对模式（`force`）下发唤醒用的短超时，见 [awake] 里的说明。 */
    private const val FORCE_AWAKE_CONNECT_MS = 1_000
    private const val FORCE_AWAKE_READ_MS = 2_000

    /** 距上次真正发出过了多久（ms）；没发过返回 Long.MAX_VALUE。 */
    fun sinceLastMs(now: Long = System.currentTimeMillis()): Long =
        if (lastAt <= 0L) Long.MAX_VALUE else (now - lastAt).coerceAtLeast(0L)

    /**
     * 发一发唤醒（默认含 3 s 去重地板）。
     *
     * @param why   中文原因，进日志
     * @param force 2026-12-08（5.1.5）：**跳过 3 s 去重地板**，只保留 1 s 的防重复。
     *              「每一次取帧前先打一发唤醒」用的就是这个模式 —— 那时唤醒与取帧是一一配对的，
     *              3 s 地板会把 1~2 s 的 tick 挡掉一半，反而退化成"隔次唤醒"。
     * @return true = 真的发出去了一发；false = 被去重 / 无凭据 / 网络失败
     */
    @JvmOverloads
    fun awake(cred: Credential?, why: String, force: Boolean = false): Boolean {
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
        val floor = if (force) FORCE_MIN_GAP_MS else BridgeContract.WAKE_DEDUP_MS
        if (since < floor) {
            EventLog.debug(
                "AWAKE",
                "跳过唤醒（$why）：距上次 ${since}ms，未满 ${floor}ms 地板"
                    + if (force) "（取帧配对模式）" else "（去重）",
            )
            return false
        }
        lastAt = now
        EventLog.info("AWAKE", "唤醒车端：$why")
        val ok = try {
            // 配对模式跑在每个 tick 里、与取帧串行，一旦按默认 5 s/8 s 超时，一次卡顿就能
            // 把 tick 拖到十几秒 ⇒ 采样密度暴跌。故 force 时用 1 s/2 s 的短超时：
            // 唤醒只是"让车端开始动"，没发出去下一 tick 还会再发，不值得等。
            if (force) {
                WatchRequest.withTimeout(FORCE_AWAKE_CONNECT_MS, FORCE_AWAKE_READ_MS) {
                    WatchRequest.awake(cred)
                }
            } else {
                WatchRequest.awake(cred)
            }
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
