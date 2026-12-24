package com.bydhooker.autostart.ble.flow

import com.bydhooker.autostart.bridge.BridgeContract

/**
 * **离开三帧递减趋势判定**（`docs/110` §5.1；6.1.11 判据，6.1.22 修跨度、6.1.33 抽共享）。
 *
 * 从 `LegacyDirectProbe.rssiRing / recordLinkRssi / checkLeaveTrend` 原样抽出 —— legacy 探针与
 * DK（[BleFlow] 的 [LeaveCheckFlow] 实例）共用同一份算法。
 *
 * 离开三条件：
 * ① **末帧** < B（此前的帧允许 ≥ B，如 `-85、-90、-91`）；
 * ② 逐帧不升（容差 [tolDb]，默认 1 dB）；
 * ③ 首末跨度 ≥ 2 s。
 *
 * 【为什么从 5 s 缓冲里"抽点"而不是死盯相邻 3 帧】链路 RSSI 轮询是 500 ms/帧，相邻 3 帧只跨
 * ~1 s —— 要求这 3 帧就 + 跨度 ≥ 2 s 结构上恒不成立（12-16 07:47 窗口 60 s 一次都没判定）。
 * 缓冲留 [BridgeContract.BLE_LEAVE_RING_SIZE] 帧（约 5 s），含末帧在缓冲里找一组 3 帧
 * `i < j < k(末帧)` 满足 `r_j ≤ r_i + tol`、`r_k ≤ r_j + tol`、`t_k − t_i ≥ 2 s`；
 * 取最早的可行 i（跨度最大、证据最充分）。
 *
 * 【为什么必须要趋势】低于阈值只说明"现在信号弱"：人坐在车里关门、身体遮挡也能掉到 B 以下，
 * 但那种情形信号是**稳定**的；真走开时 RSSI 单调下降 —— 这才是"离开"的特征。
 *
 * 【为什么只看末帧过阈值】原判据要求 3 帧全部 < B —— 链路 RSSI 实测 -91 就断、B=-90，
 * "全部 < B"在链路口径下结构上凑不齐（19:30 实证只有最后 1 帧过线）。
 */
class LeaveTrend(
    private val ringSize: Int = BridgeContract.BLE_LEAVE_RING_SIZE,
) {
    /** 连接态 RSSI 环形缓冲（最近 [ringSize] 条 `(at, rssi)`，约 5 s），**常驻滚动喂帧**。 */
    private val ring = ArrayDeque<Pair<Long, Int>>()

    data class Hit(
        /** 选中的三帧读数（oldest→末帧，日志用）。 */
        val frames: List<Int>,
        /** 首末跨度（ms）。 */
        val spanMs: Long,
    )

    fun clear() {
        ring.clear()
    }

    /** 记一条链路 RSSI（每帧都喂；跌破 B 之前的帧正是趋势证据）。 */
    fun record(at: Long, rssi: Int) {
        ring.addLast(at to rssi)
        while (ring.size > ringSize) ring.removeFirst()
    }

    /**
     * 判定三条件是否同时成立。成立返回命中的三帧与跨度，否则 null（留待后续帧）。
     */
    fun findLeave(
        leaveB: Int,
        tolDb: Int = BridgeContract.BLE_LEAVE_TREND_TOLERANCE_DB,
        frames: Int = BridgeContract.BLE_LEAVE_FRAMES,
        minSpanMs: Long = BridgeContract.BLE_LEAVE_MIN_SPAN_MS,
    ): Hit? {
        if (ring.size < frames) return null
        val xs = ring.toList()
        val last = xs.last()
        if (last.second >= leaveB) return null
        val k = xs.size - 1
        var pickI = -1
        var pickJ = -1
        for (i in 0..(k - (frames - 1))) {
            // 时间戳递增：更晚的 i 跨度更小，连最早的 i 都不够 minSpan 就可以直接放弃
            if (last.first - xs[i].first < minSpanMs) break
            for (j in (i + 1) until k) {
                if (xs[j].second <= xs[i].second + tolDb &&
                    last.second <= xs[j].second + tolDb
                ) {
                    pickI = i
                    pickJ = j
                    break
                }
            }
            if (pickI >= 0) break
        }
        if (pickI < 0) return null
        return Hit(
            frames = listOf(xs[pickI].second, xs[pickJ].second, last.second),
            spanMs = last.first - xs[pickI].first,
        )
    }
}
