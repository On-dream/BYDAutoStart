package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore

/**
 * BLE 接近判定状态机（`docs/49`）—— **纯逻辑，无 Android 依赖**，跑在
 * `com.xiaomi.bluetooth` 的扫描回调线程上。
 *
 * 【本版与 4.1.x 的区别：只保留两个"离开"出口】
 * 4.1.x 为了兼容"车可能停播"，堆了 15 个字段、6 条复位路径（exit 两帧 / LOST 保持 /
 * LOST 自愈 / 亮屏会话推断 / 息屏复位 / 上电抑制），结果两头出错：
 * 该复位时乱复位（行驶中反复解锁），该复位时卡住不动（一帧断帧后挂几小时）。
 *
 * 本版的前提是 **车一直在广播**（docs/49 §1.2 实测：有帧时中位间隔 6 s、P90 7 s），
 * 于是「帧断了」本身就是最干净的"人走了"证据。状态只留两个，出口只留两条：
 *
 *   ① `gap > GAP_RESET_MS`：帧断了 ⇒ 人已走出链路预算（`BLE_GAP_RESET`）—— **复位**
 *   ② 跌破 exit（4.7.2 起单帧即算）⇒ 人走远了但车还在播（`BLE_DISARM`）—— **事件，不复位**
 *
 * 两条互补：① 管"收不到"，② 管"收得到但很弱"。**5.0.23 起 ② 不再复位状态**（`docs/79`）：
 * 复位是 ① 独有的动作。改的原因见 `onFrame` 出口二里的注释（复位会让 18 s 断帧计时器丢命）。
 *
 * 【仍然保留的：双阈值滞回 + 30 s 限频】
 * 滞回负责"站在临界点不动不反复穿越"，限频负责"刚解完去后备箱又回来"。
 * exit 取下限 `enter - BLE_EXIT_DELTA_DB`（默认），若用户开了「自定义落锁阈值」则由
 * [BleConfig.exitFor] 给出绝对值；落在两者之间是缓冲带：状态不变、不产生动作。
 *
 * 【4.7.5 修正】此前这里直接写死 `enter - BLE_EXIT_DELTA_DB`，**没用 exitFor()** ——
 * 结果是 v4.7.0 上线的「自定义落锁阈值」只改了日志里那个数字，判定从未生效过
 * （2026-12-01 晚通勤日志里 HIT 打 `exit=-85`、DISARM 打 `exit=-93` 就是这个）。
 *
 * ⚠️ **已知代价（docs/49 §1.1 #1）**：人体遮挡能把车内 RSSI 压到 -84，比 exit 还低 12 dB。
 * 所以"行驶/走路时口袋抖动一帧低于 exit"（4.7.2 起单帧即算）就可能 ⇒ 复位 ⇒
 * 下一帧回到 enter 以上 ⇒ 再解一次。这是保留 exit 出口换来"车停播也能复位"的代价，兜底是
 * `BLE_MIN_INTERVAL_MS` 与 4.6.0 起的车速校验（`speed <= 2 km/h` 才放行解锁/落锁/下电）。
 *
 * 【线程模型】只在扫描回调线程调用（单线程），`@Synchronized` 只为 `reset()` 这条
 * 配置线程的路径兜底，成本可忽略。
 */
object BleHitDetector {

    /**
     * 断帧多久判定"人已离开"。
     *
     * 实测帧间隔（docs/49 §1.2，818 个样本）：最小 5 s、中位 6 s、P90 7 s、**最大 16 s**
     * （扫描占空比 200/3000 ≈ 6.7%）。30 s 对实测上限留了近 2 倍余量。
     *
     * 【为什么不能随手调小】调到接近 16 s，会把"一次广播被系统跳过"当成"人走了"，
     * 于是人还在车里就被复位，下一帧强信号立刻重复解锁 —— 比不复位更糟。
     */
    private const val GAP_RESET_MS = 30_000L

    /**
     * 离开确认帧数：连续这么多帧跌破退出阈值才算真走远。
     *
     * **4.7.2 起默认 1**（用户 2026-12-01 拍板）。原来是 2，改的理由是实测帧太稀：
     * 17:21 那次走远，-77 → -93 中间隔了 **19 s**，人走出蓝牙范围前"连续两帧"经常
     * 根本攒不满，`BLE_DISARM` 这条路径形同虚设，最后只能等 20 s 断帧兜底。
     *
     * 【代价，已知并接受】单帧跌破就复位，车边转身/人体遮挡（实测遮挡能到 -84）
     * 会更容易被判成"离开"：复位后下一帧强信号会重新命中（多发一条解锁，30 s 限频会挡一次），
     * 同时也会更早触发离车落锁。搭配建议：落锁阈值别贴太近解锁阈值（-85 左右合适）。
     *
     * 【2026-12-07：开「落锁下电」时收紧到 [EXIT_FRAMES_POWER_OFF] 帧 + [EXIT_MIN_MS_POWER_OFF]】
     * 见 `docs/72`：车友在红绿灯被"锁一下、解一下"反复锁车，根因之一就是单帧 `-81`（前两帧
     * -67/-72，2 s 后回 -57）被当成离开。开了落锁下电时误判的代价最大（车被下电、人还在车里），
     * 所以这一档额外要求"至少两帧、跨度至少 3 s"。关着落锁下电时保持原行为不变 ——
     * 那条链只多锁一次车，收紧反而会漏锁。
     */
    private const val EXIT_FRAMES_DEFAULT = 1

    /** 落锁下电开启时的离开确认帧数（2026-12-07）。 */
    private const val EXIT_FRAMES_POWER_OFF = 2

    /** 落锁下电开启时，从第一帧跌破 exit 到判离开的最小跨度（2026-12-07）。 */
    private const val EXIT_MIN_MS_POWER_OFF = 3_000L

    enum class State { IDLE, TRIGGERED }

    /**
     * 一次判定的结论。
     *
     * @param hit        本次是否应该下发解锁
     * @param state      判定后的状态
     * @param reset      本次是否发生了**状态复位**（5.0.23 起只剩 gap 30 s 一条出口），日志用
     * @param suppressed 本可命中，但被 `BLE_MIN_INTERVAL_MS` 挡下，日志用
     * @param left       本次是否判出"人已离开"（跌破 exit）。**这是事件、不是复位**：
     *                   5.0.23 起不把状态打回 IDLE，只报一次给落锁链（`docs/79`）。
     *                   为什么必须区分：复位会让 `BleScanHook` 停止调 `onFrameSeen`，
     *                   18 s 断帧计时器随之丢失，落锁一旦被判据挡下就再也不会触发
     *                   （`docs/76` B1 / `docs/79 §1`）。
     */
    data class Verdict(
        val hit: Boolean,
        val state: State,
        val reset: Boolean,
        val suppressed: Boolean,
        val left: Boolean = false,
    )

    private var state = State.IDLE

    /** 最近一次收到"我的车"的帧（含不参与判定的帧）—— 唯一用于算 gap 的时间戳。 */
    private var lastFrameTs = 0L

    /** 最近一次命中，用于 30 s 限频。 */
    private var lastHitTs = 0L

    /**
     * 最近一帧 `rssi >= enter` 的时刻（`docs/79 §3.3`）。
     *
     * 【用途】落锁下电的 5 s 观察窗里，判"人回来了没有"：窗口内只要出现过这么一帧，
     * 执行层就放弃本次落锁/下电。**不能靠状态机状态**判断——5.0.23 起 exit 不复位，
     * 抑制态一直是 TRIGGERED，`rssi >= enter` 不会再触发"命中"。
     * 所以这里要在**所有分支之前**记账（含 `rssi >= exit` 的提前 return）。
     */
    private var lastStrongTs = 0L

    /** 本次进入 TRIGGERED 的时刻（仅日志/排查用）。 */
    private var triggeredAt = 0L

    /** 连续跌破 exit 的帧数（0 = 当前不在"疑似离开"区间）。 */
    private var exitFrames = 0

    /** 本轮"疑似离开"的第一帧时刻（0 = 不在该区间）；落锁下电档要它算 ≥3 s 跨度。 */
    private var exitFirstTs = 0L

    /** 本轮解锁的"安静期"提示是否已经打过（避免弱帧期间每帧刷一行）。 */
    private var quietLogged = false

    @Synchronized
    fun currentState(): State = state

    /** 最近一次收到车的帧的时刻（0 = 还没收到过）。离车落锁的延迟任务用它复核是否真断帧。 */
    @Synchronized
    fun lastFrameTsMs(): Long = lastFrameTs

    /**
     * 最近一帧 `rssi >= enter` 的时刻（0 = 还没出现过）。
     * 落锁下电的 5 s 观察窗用它判"人回来了没有"（`docs/79 §3.3`）。
     */
    @Synchronized
    fun lastStrongFrameTs(): Long = lastStrongTs

    /**
     * 距离"安静期"结束还有多久（0 = 不在安静期）。
     *
     * 基线取 `lastHitTs`（= 进入 TRIGGERED 的那一刻），与 30 s 限频共用同一个时间戳 ——
     * 语义都是"最近一次解锁命中"，不需要再加一个字段。
     */
    private fun quietRemainMs(now: Long): Long {
        if (lastHitTs == 0L) return 0L
        val remain = lastHitTs + BleConfig.lockQuietMs() - now
        return if (remain > 0L) remain else 0L
    }

    /**
     * 离开确认要多严：开「落锁下电」时 2 帧 + ≥3 s，其余情况 1 帧即算。
     *
     * 为什么跟着「落锁下电」而不是跟着「离车落锁」：误判的代价不对称 ——
     * 只落锁时人还在车里，最多被锁一下（30 s 后又能解）；一旦连带 `CLOSEAIR`，
     * 整车下电、空调断、人被锁在黑车里等。所以只在有下电的那一档收紧。
     *
     * 要求 `bleEnabled && bleAutoLock && bleAutoLockPowerOff` 三者同时成立：
     * 落锁关着时"落锁下电"只是个仍在 prefs 里的残留值（UI 已置灰），不该影响状态机。
     */
    private fun exitStrict(): Boolean {
        return try {
            ConfigStore.bleEnabled && ConfigStore.bleAutoLock && ConfigStore.bleAutoLockPowerOff
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * **落锁完成**（4.3.0，docs/50）：把"已解锁"收回来，并吃一次 30 s 限频。
     *
     * 【为什么必须复位】落锁后如果仍停在 TRIGGERED，人再走回车边也不会再判"进入"，
     * 只能等 gap 复位；而"刚锁完人还在附近"时又极容易被下一帧强信号解开 —— 车会锁一下、
     * 解一下地抖。所以：复位到 IDLE（人回来按新会话处理），同时把 `lastHitTs` 记为现在，
     * 借 [`BridgeContract.BLE_MIN_INTERVAL_MS`] 挡掉落锁后 30 s 内的立刻解锁。
     */
    @Synchronized
    fun onLocked() {
        state = State.IDLE
        lastHitTs = System.currentTimeMillis()
        exitFrames = 0
        exitFirstTs = 0L
        quietLogged = false
    }

    /**
     * **命中但放弃解锁**（2026-12-07）：车辆已上电时由执行层调用，把状态机推进到 TRIGGERED。
     *
     * 【为什么必须推进状态】"上电 ⇒ 不解锁"不是一次性的判断，而是一段持续的状态：
     * 人可能就坐在车里、手机一直在车边，帧会源源不断达标。若状态留在 IDLE，每一帧
     * （30 s 限频一过）都会重新走一遍"唤醒 + 等 12 s 车况"，纯耗流量与电；而且每次
     * 都会重新试一次解锁的判断。推进到 TRIGGERED 与"真解锁"后的状态一致：
     *   · 只判离开、不再判进入（`onFrame` 的 ② 分支）；
     *   · 安静期（窗口期）内不因单帧弱信号复位；
     *   · 人走远/断帧照常复位，下一次靠近还能重新判。
     *
     * 【不碰 `lastFrameTs`】那一个只由真实帧推进。
     *
     * 【落锁会话照留】（2026-12-07 用户拍板）：执行层在调用本方法后**不会**再 `BleAutoLock.reset()`，
     * 而是 `onUnlockWithheld()` —— 车停着上电、人靠近被拦，人真走开后仍要能落锁
     * （锁不锁由落锁那一刻的 pg 门禁复核）。
     */
    @Synchronized
    fun onUnlockDeclined(now: Long) {
        state = State.TRIGGERED
        lastHitTs = now
        triggeredAt = now
        exitFrames = 0
        exitFirstTs = 0L
        quietLogged = false
    }

    /** 整机复位（关总开关 / 换绑车辆时用）。 */
    @Synchronized
    fun reset() {
        state = State.IDLE
        lastFrameTs = 0L
        lastHitTs = 0L
        lastStrongTs = 0L
        triggeredAt = 0L
        exitFrames = 0
        exitFirstTs = 0L
        quietLogged = false
    }

    /**
     * 喂一帧。
     *
     * @param now    当前时刻（`System.currentTimeMillis`）
     * @param rssi   本帧信号强度
     * @param enter  当前生效的进入阈值（亮屏阈值 / 口袋阈值）
     * @param judge  这一帧要不要参与"进入"判定。`false`（"夜间 + 未开夜间可用"，
     *               **与亮灭屏无关**）时**只更新存活性与离开判定** —— 不能让"不判"变成"以为车走了"。
     *               5.0.9 之前 `false` 只对息屏生效、亮屏一律判，现已改为夜间一律不判。
     *               4.8.0 起判定恒为**单帧**，不再有 `singleFrame` 参数。
     */
    @Synchronized
    fun onFrame(
        now: Long,
        rssi: Int,
        enter: Int,
        judge: Boolean = true,
    ): Verdict {
        // 4.7.5：必须走 exitFor()，否则「自定义落锁阈值」只是个日志装饰（见类注释）。
        val exit = BleConfig.exitFor(enter)
        val gap = if (lastFrameTs == 0L) Long.MAX_VALUE else now - lastFrameTs
        // 先记账，再做判定：本帧无论走哪个分支都属于"听到过车"
        lastFrameTs = now
        // 5.0.23：`rssi >= enter` 的帧要在**所有分支之前**记账 —— 出口二在
        // `rssi >= exit` 时会提前 return，落锁下电观察窗正需要这条线索（docs/79 §3.3）。
        if (rssi >= enter) lastStrongTs = now

        var reset = false

        // ---- ① 出口一：帧断了 ----
        //
        // 车一直在播 ⇒ 断帧只可能是人已经走出链路预算。这是唯一能处理"一帧就断帧"
        // 情形的出口（"跌破 exit 才复位"在这种场景下永远攒不满，状态会挂几小时）。
        if (gap > GAP_RESET_MS && state == State.TRIGGERED) {
            state = State.IDLE
            reset = true
            exitFrames = 0
            exitFirstTs = 0L
            log("BLE_GAP_RESET", "断帧 " + (gap / 1000) + " s > " + (GAP_RESET_MS / 1000)
                + " s ⇒ 判离开，复位待机")
        }

        // ---- ② 出口二：跌破 exit（4.7.2 起单帧即算；滞回带的另一半）----
        //
        // 与 `judge` 无关：息屏不判"进入"的时候，离开判定照做 —— 它只会让状态更容易
        // 复位、绝不会误解锁，还顺手修掉"息屏走远、回来仍停在已触发"的老问题。
        if (state == State.TRIGGERED) {
            if (rssi >= exit) {
                // 回到缓冲带以上 → 取消"疑似离开"的连续计数
                exitFrames = 0
                exitFirstTs = 0L
                return Verdict(false, state, reset, false)
            }

            // ---- 4.9.5：解锁后的安静期内，**跌破 exit 不作为离开证据**（docs/54）----
            //
            // 只挡 exit，**不挡 gap**（上面的断帧复位照常生效）：断帧 30 s 是物理证据
            // （车一直在播，收不到 = 走出链路预算），跟"刚解锁 3 秒"没有因果关系。
            val quietRemain = quietRemainMs(now)
            if (quietRemain > 0L) {
                if (!quietLogged) {
                    quietLogged = true
                    log("BLE_EXIT_INHIBIT", "安静期还剩 " + (quietRemain / 1000) + " s，"
                        + "rssi=$rssi < exit=$exit 不判离开（单帧弱信号是噪声，docs/54）")
                }
                return Verdict(false, state, reset, false)
            }

            if (exitFrames == 0) exitFirstTs = now
            exitFrames++
            val needFrames = if (exitStrict()) EXIT_FRAMES_POWER_OFF else EXIT_FRAMES_DEFAULT
            val needMs = if (exitStrict()) EXIT_MIN_MS_POWER_OFF else 0L
            if (exitFrames < needFrames || (needMs > 0L && now - exitFirstTs < needMs)) {
                // 单帧跌破可能只是转身/遮挡；落锁下电档还要凑满帧数与 3 s 跨度
                return Verdict(false, state, reset, false)
            }
            // 5.0.23（docs/79）：**不复位**。跌破 exit 降级为"一次离开事件"——
            // 状态保持 TRIGGERED，真正的复位只由上面的 gap 30 s 完成。
            //
            // 【为什么必须改】原来这里 `state = IDLE`，而 `BleScanHook` 只在 TRIGGERED 时
            // 调 `onFrameSeen()` ⇒ 复位之后 18 s 断帧计时器不再被续命，然后
            // `onIdleTimeout` 在 gap 小于门槛时直接 return（不重排）⇒ 计时器彻底丢失。
            // 结果：落锁被"车仍上电 / 车机蓝牙仍连接"挡下之后，人真的走开也不会锁
            // （docs/76 B1，docs/73 §7.4 的预期其实与代码不符）。
            //
            // 【代价，已知并接受】判离后若信号持续低于 exit（手机放金属包/后备箱夹层），
            // 每 2 帧会再报一次 ⇒ 每轮落锁流程都要一发 12 s 唤醒。实测量级很小
            // （12-06 19:44 ~ 12-07 21:48 共 4 次 DISARM），故暂不做回滞武装（docs/79 §1/§5）。
            val span = if (exitFirstTs == 0L) 0L else now - exitFirstTs
            exitFrames = 0
            exitFirstTs = 0L
            val how = when {
                needFrames <= 1 -> "1 帧"
                needMs > 0L -> "连续 $needFrames 帧且跨度 $span s（≥ ${needMs / 1000} s，落锁下电档）"
                else -> "连续 $needFrames 帧"
            }
            log("BLE_DISARM", "$how < exit=$exit ⇒ 判离开（不复位，等断帧复位）|rssi=$rssi")
            return Verdict(false, state, reset, false, left = true)
        }

        // ---- ③ 进入判定（4.8.0 起恒为单帧：一帧 ≥enter 即命中）----
        if (!judge) {
            // 夜间且未开「夜间可用」（5.0.9 起含亮屏）⇒ 不判进入，等白天/开开关
            return Verdict(false, state, reset, false)
        }

        if (rssi < enter) {
            return Verdict(false, state, reset, false)
        }

        // ---- ④ 限频 ----
        val sinceLast = if (lastHitTs == 0L) Long.MAX_VALUE else now - lastHitTs
        if (sinceLast < BridgeContract.BLE_MIN_INTERVAL_MS) {
            return Verdict(false, state, reset, true)
        }

        state = State.TRIGGERED
        lastHitTs = now
        triggeredAt = now
        exitFrames = 0
        exitFirstTs = 0L
        quietLogged = false          // 新一轮安静期，提示重新计一次
        return Verdict(true, state, reset, false)
    }

    /** 状态跃迁留痕：现场排查"为什么又解锁/为什么不解锁"全靠它。 */
    private fun log(tag: String, msg: String) {
        try {
            EventLog.info(tag, msg)
        } catch (_: Throwable) {
        }
    }
}
