package com.bydhooker.autostart.ble

import java.util.Locale

/**
 * 控车"执行证据"判定器。
 *
 * ## 为什么要单独一层
 * `docs/84` 与 qinl 现场都指向同一条结论：**`0x24` 回执只代表"车机受理了"，不代表车动了**；
 * 真正硬的证据是**车况帧翻转**（`0x32` 锁位、`0x36/0x23` 电源挡位）。
 * 而"没证据"也绝不能当成"成功"—— qinl 记过"解锁已回收执、3 秒后又解了一次"这类反复动作。
 *
 * 所以判定只有三态：
 * - **[Ok]**：看到状态翻转（或标定过的回执码确认）；
 * - **[Rejected]**：车机明确回执拒绝（回执码标定过才认）；
 * - **[NoEvidence]**：发出去了但没有任何证据 —— **既不是成功也不是失败**，上层必须如实上报。
 *
 * ## 回执字段为什么默认不解析
 * `0x24` 里"回显码 / 结果码"的字节偏移由 so 的 `parseCmdType/parseCtrlCmdResult` 给出，
 * 而 so 是加固的（节区表与动态段都是伪造的），静态读不出来。没有实测偏移就硬猜，
 * 猜错方向是"把拒绝当成功" —— 比不解析危险得多。所以默认 [ackEchoIndex]=-1（不解析），
 * 由探针 P5 记录真实回执后填进来。
 */
class BleCmdTracker {

    /** 证据窗口。qinl 用 12 s 复核（锁位 1~2 Hz，正常翻转在 1 s 内）。 */
    var timeoutMs: Long = 12_000L

    /** `0x24` 里回显码的 pl 下标；-1 = 未标定（不解析回执）。 */
    var ackEchoIndex: Int = -1

    /** `0x24` 里结果码的 pl 下标；-1 = 未标定。 */
    var ackResultIndex: Int = -1

    /** 结果码等于此值表示"执行成功"。qinl 实测 1。 */
    var ackOkResult: Int = 1

    /**
     * `0x24` 回执的官方解析器（回显码, 结果码）；返回 null = 不是有效回执。
     *
     * 6.1.31：DK 与 legacy 统一口径 —— 回显/结果字节偏移由 so 的
     * `parseCmdType/parseCtrlCmdResult` 给出（legacy 探针早已如此），不再依赖
     * `ackEchoIndex` 猜偏移；未设置时仍退回按下标解析。
     */
    var ackParser: ((BleFrameCodec.Frame) -> Pair<Int, Int>?)? = null

    /** 期望看到的状态。 */
    enum class Expect { LOCKED, UNLOCKED, POWERED, UNPOWERED, NONE }

    sealed class Outcome {
        abstract val text: String

        /** 看到证据。`evidence` 说明是哪一条（状态翻转 / 回执 / 发送前已满足）。 */
        data class Ok(val evidence: String) : Outcome() { override val text = "已确认：$evidence" }

        /** 车机明确拒绝。 */
        data class Rejected(val why: String) : Outcome() { override val text = "被拒：$why" }

        /** 发出去但没有任何证据。**不得当成功**。 */
        data class NoEvidence(val why: String) : Outcome() { override val text = "无证据：$why" }
    }

    private var action = -1
    private var expect = Expect.NONE
    private var startedAt = 0L
    private var active = false
    private var acked = false
    private var lastSeen = ""

    val isActive: Boolean get() = active

    /** 当前在等的动作码（探针/日志用）。 */
    val pendingAction: Int get() = action

    /**
     * 开始跟踪一条指令。
     *
     * @return true = 发送前状态已经满足期望（比如要锁车但本来已锁），调用方可以**不发帧**、
     *         直接按"无操作"上报；false = 需要发帧并等证据。
     */
    fun begin(action: Int, expect: Expect, snapshot: BleStatusStore.Snapshot, now: Long): Boolean {
        this.action = action
        this.expect = expect
        this.startedAt = now
        this.active = true
        this.acked = false
        this.lastSeen = snapshot.summary()

        val satisfied = when (expect) {
            Expect.LOCKED -> snapshot.locked == true
            Expect.UNLOCKED -> snapshot.locked == false
            Expect.POWERED -> snapshot.power == Tri.ON
            Expect.UNPOWERED -> snapshot.power == Tri.OFF
            Expect.NONE -> false
        }
        if (satisfied) {
            // 已经满足就立刻出结论，不要白等 12 秒；但要如实说明"是发送前就满足"
            active = false
            return true
        }
        return false
    }

    /** 喂一帧（只有 `0x24` 与状态帧有用）。返回非 null 表示已出结论。 */
    fun onFrame(f: BleFrameCodec.Frame, snapshot: BleStatusStore.Snapshot, now: Long): Outcome? {
        if (!active) return null

        // ① 回执（优先用 so 官方解析器；否则仅当偏移标定过才解析）
        if (f.type == BleFrameCodec.Type.CTRL_ACK) {
            val parsed = ackParser?.invoke(f) ?: if (ackEchoIndex >= 0 && ackResultIndex >= 0) {
                val pl = f.payload16
                idx(pl, ackEchoIndex) to idx(pl, ackResultIndex)
            } else {
                null
            }
            if (parsed != null) {
                val echo = parsed.first
                val result = parsed.second
                if (echo == (action and 0xFF) && result >= 0) {
                    if (result == ackOkResult) {
                        acked = true
                        active = false
                        return Outcome.Ok("车机回执 回显=0x${h2(echo)} 结果=$result")
                    }
                    active = false
                    return Outcome.Rejected("车机拒绝执行（回显=0x${h2(echo)} 结果=$result）")
                }
            }
        }

        // ② 状态翻转（硬证据）
        val hit = when (expect) {
            Expect.LOCKED -> if (snapshot.locked == true) "锁位=已上锁" else null
            Expect.UNLOCKED -> if (snapshot.locked == false) "锁位=已解锁" else null
            Expect.POWERED -> if (snapshot.power == Tri.ON) "电源=上电" else null
            Expect.UNPOWERED -> if (snapshot.power == Tri.OFF) "电源=熄火" else null
            Expect.NONE -> null
        }
        if (hit != null) {
            active = false
            return Outcome.Ok("状态翻转：$hit（${now - startedAt}ms）")
        }

        if (now - startedAt > timeoutMs) {
            active = false
            return noEvidence(now)
        }
        return null
    }

    /** 定时推进：到期给 [Outcome.NoEvidence]，不要无限等。 */
    fun onTick(now: Long): Outcome? {
        if (!active) return null
        if (now - startedAt <= timeoutMs) return null
        active = false
        return noEvidence(now)
    }

    /** 链路断了/会话作废：立即结束跟踪。**断链不等于失败，仍然是"无证据"**。 */
    fun abort(why: String): Outcome {
        active = false
        return Outcome.NoEvidence(why)
    }

    fun cancel() {
        active = false
    }

    private fun noEvidence(now: Long): Outcome {
        val waited = now - startedAt
        val what = when (expect) {
            Expect.LOCKED, Expect.UNLOCKED -> "锁位没有翻转（读不到锁位帧就是未标定/没订阅）"
            Expect.POWERED, Expect.UNPOWERED -> "电源状态没有变化"
            Expect.NONE -> "该动作没有可观测状态"
        }
        val ackText = if (acked) "回执已受理但车况未变，" else "无回执，"
        return Outcome.NoEvidence(
            "$ackText$what（等了 ${waited}ms）。发送前：$lastSeen"
        )
    }

    private fun idx(pl: ByteArray, i: Int): Int = if (i in pl.indices) pl[i].toInt() and 0xFF else -1

    private fun h2(v: Int): String = String.format(Locale.US, "%02X", v and 0xFF)

    companion object {
        /** 动作码 → 期望状态。没在表里的按"无可观测状态"处理（只靠回执）。 */
        fun expectOf(action: Int): Expect = when (action) {
            BleFrameCodec.Cmd.UNLOCK -> Expect.UNLOCKED
            BleFrameCodec.Cmd.LOCK -> Expect.LOCKED
            BleFrameCodec.Cmd.POWER_ON -> Expect.POWERED
            BleFrameCodec.Cmd.AC_OFF -> Expect.UNPOWERED
            else -> Expect.NONE
        }
    }
}
