package com.bydhooker.autostart.model

/**
 * 一次取帧的**结论**（2026-12-05，用户拍板 A+B）。
 *
 * 【为什么不能再只是 `StatusFrame?`】`null` 把三件完全不同的事压成了同一个值：
 * ① **云端已受理、车机还没推数据**（`code=29 暂无车况数据`，官方口径「不算失败，继续等」）；
 * ② **云端明确拒绝**（`224` 网络繁忙 / `2`，继续轮询零意义）；
 * ③ 网络超时 / HTTP 非 2xx / 解密失败（真故障）。
 * 压在一起之后，日志里全是 `NET_TIMEOUT 取车况超时`，而实际根本没超时 ——
 * 12-05 09:38 那次「上电未确认」就是被这条假日志误导的。
 *
 * 判据纪律（第三方 3.21.95 的教训）：**「没拿到」不等于「没发生」**，
 * 所以 ① 不参与任何判定，只在宽限期内抑制陈旧计数。
 */
sealed class FetchOutcome {

    /** 拿到了帧（**可能很旧**，调用方必须自己按字段判帧龄）。 */
    data class Frame(val frame: StatusFrame) : FetchOutcome()

    /**
     * 云端已受理，但暂时没有数据（服务端业务码非 0/非空，或返回空壳）。
     *
     * @param code       业务码（`29` / `empty` 等）；日志用
     * @param message    服务端文案（`暂无车况数据`）
     * @param sessionAgeMs 距**本次触发**过去了多久 —— 宽限期（[com.bydhooker.autostart.bridge.BridgeContract.RT_READY_WAIT_MS]）据此判
     */
    data class NoData(
        val code: String,
        val message: String,
        val sessionAgeMs: Long = 0L,
    ) : FetchOutcome()

    /** 云端明确拒绝（224 = 网络繁忙 / 2）。**本轮立即停手**，继续追问只会更糟。 */
    data class Rejected(val code: String) : FetchOutcome()

    /** 真故障：`stage` 说明卡在哪一步（trigger/result/net/http/decrypt/budget/noCred）。 */
    data class Failed(val stage: String) : FetchOutcome()
}
