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
     * 6.4.13（docs/154，用户拍板）：**关闭「离车自动落锁」时**，出口二跌破 exit 置 IDLE 要
     * 「连续 ≥2 帧 `< exit` 且首帧到判离开跨度 ≥2 s」。打开档维持单帧即 IDLE（冷却由落锁链
     * `onLocked()` 负责）。
     */
    private const val EXIT_FRAMES_AUTOLOCK_OFF = 2
    private const val EXIT_MIN_MS_AUTOLOCK_OFF = 2_000L

    /*
     * 跌破 exit 判离开：**打开「离车自动落锁」时 4.7.2 起单帧即算**（用户 2026-12-01 拍板，
     * 原因见下）；**关闭时 6.4.13（docs/154）起要求连续 ≥2 帧 `< exit` 且首帧到判离开跨度
     * ≥2 s**（`EXIT_FRAMES_AUTOLOCK_OFF` / `EXIT_MIN_MS_AUTOLOCK_OFF`）。
     * 单帧的原因：实测帧太稀，17:21 那次走远 -77 → -93 中间隔了 **19 s**，人走出蓝牙范围前
     * "连续两帧"经常根本攒不满，`BLE_DISARM` 这条路径形同虚设，最后只能等断帧兜底。
     *
     * 【代价，已知并接受】车边转身/人体遮挡（实测遮挡能到 -84）一帧就可能被判成"离开"：
     * 复位后下一帧强信号会重新命中（6.4.12 起关闭「离车自动落锁」时两个复位出口会补打
     * `lastHitTs=now` 的 30 s 冷却，见 docs/153；打开时由落锁链 `onLocked()` 打点）。
     * 搭配建议：落锁阈值别贴太近解锁阈值（-85 左右合适）。
     *
     * 【历史沿革，勿照旧注释误判】5.0.21（docs/72/73）确曾加过「开落锁下电时 exit 收紧到
     * ≥2 帧且跨度 ≥3 s」；6.1.27（docs/111 §34 用户拍板「状态机纯信号驱动、跌破 exit 回弹
     * 允许重复解锁」）把 `onFrame` 改回单帧 `< exit` 即 IDLE，收紧判据随之从调用处删除，
     * 常量与 `exitStrict()` 仅残留为死代码。6.4.12 清理这些死代码，未恢复收紧；
     * 6.4.13 按新口径对**关闭档**收紧为 ≥2 帧且 ≥2 s（与 5.0.21 的「打开档+开落锁下电」不同）。
     */

    enum class State { IDLE, TRIGGERED }

    /**
     * 信号来源（`docs/110` §6.2）。
     *
     * 【为什么要有这一维】连接态与广播态的 RSSI **不同源**（PHY/发射功率/信道/滤波都不同，
     * 系统性偏差通常 2~5 dB），阈值不能互套；但"收到一帧信号"这件事的语义完全相同 ——
     * 都该刷新存活性、都能参与进入判定。所以不是两套状态机，而是同一状态机的两个入口。
     */
    enum class Src { ADV, LINK }

    /**
     * 连接态解锁要求连续几帧 `rssi >= enter`（`docs/110` §8）。
     *
     * 【为什么这里要多帧、广播侧仍是单帧】连接态 500 ms 一帧，凑 2 帧只多花 0.5 s，
     * 却把单帧抖动挡掉；广播侧帧间隔中位 6 s，要求两帧会白等 5~10 s（`docs/49` §1.2），
     * 得不偿失。两个口径的"帧密度"差了一个数量级，所以判据不能统一。
     */
    private const val LINK_HIT_FRAMES = 2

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

    /**
     * 6.3.7：最近一次广播帧与上一帧的间隔（ms；首帧 = Long.MAX_VALUE）。
     * 供 LINK_ONLY 结束后的「预热抑制」判定「20 s 无帧」用（[com.bydhooker.autostart.ble.flow.BleFlow]）。
     */
    private var lastGapMs = 0L

    /** 最近一次命中，用于 30 s 限频。 */
    private var lastHitTs = 0L

    /**
     * 最近一帧 `rssi >= enter` 的时刻（`docs/79 §3.3`）。
     *
     * 【用途】落锁下电的 30 s 观察窗里，判"人回来了没有"：窗口内只要出现过这么一帧，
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

    /** 连接态 `rssi >= enter` 的**连续帧数**（`docs/110` §8：预热态要求 2 帧）。 */
    private var linkHits = 0

    /**
     * 会话存活探针（由**会话层**注册：legacy 直连 / DK 均可）。
     *
     * 【为什么用回调而不是让本类去认识具体会话】`core` 不该依赖 `ble.direct`。
     * 会话层自己最清楚"我还有没有活着的链路"，注册一个 `() -> Boolean` 就够了。
     */
    @Volatile
    private var sessionProbe: (() -> Boolean)? = null

    /** 注册会话存活探针（null = 注销）。 */
    fun registerSessionProbe(p: (() -> Boolean)?) {
        sessionProbe = p
    }

    /**
     * **本进程是否正处在一个"我们自己开的" BLE 会话里** —— 夜间闸门的唯一豁免依据。
     *
     * 两个来源任一成立：
     * - `TRIGGERED`：我们解过锁、还没落锁（4.4.0 起的口径，`BleScanPolicyHook` 也用它续扫）；
     * - 会话层还有一个活着的会话（本轮新增：预热 WARMING / 门窗口 UNLOCKED / 离开确认 LEAVE_CHECK）。
     *
     * 【为什么它就是"锁存"】会话在、豁免在；会话被回收或 `onLocked()`/`reset()` 之后为 false ——
     * 不需要额外一个会泄漏的布尔量，"会话结束即复位"是自然成立的（用户 2026-12-14 口径）。
     */
    fun inSession(): Boolean {
        if (currentState() == State.TRIGGERED) return true
        val p = sessionProbe ?: return false
        return try {
            p()
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    fun currentState(): State = state

    /** 最近一次收到车的帧的时刻（0 = 还没收到过）。离车落锁的延迟任务用它复核是否真断帧。 */
    @Synchronized
    fun lastFrameTsMs(): Long = lastFrameTs

    /** 6.3.7：最近一帧广播与上一帧的间隔（ms；首帧 = Long.MAX_VALUE；连接态信号会清零）。 */
    @Synchronized
    fun lastFrameGapMs(): Long = lastGapMs

    /**
     * 最近一帧 `rssi >= enter` 的时刻（0 = 还没出现过）。
     * 落锁下电的 30 s 观察窗用它判"人回来了没有"（`docs/79 §3.3`）。
     */
    @Synchronized
    fun lastStrongFrameTs(): Long = lastStrongTs

    /**
     * 距离"安静期"结束还有多久（0 = 不在安静期）。
     *
     * 基线取 `lastHitTs`（= 进入 TRIGGERED 的那一刻），与 30 s 限频共用同一个时间戳 ——
     * 语义都是"最近一次解锁命中"，不需要再加一个字段。
     */
    fun quietRemainMs(now: Long): Long {
        if (lastHitTs == 0L) return 0L
        val remain = lastHitTs + BleConfig.lockQuietMs() - now
        return if (remain > 0L) remain else 0L
    }

    /**
     * 「离车自动落锁」是否已开（BLE 总开关 + 落锁开关）。
     *
     * 6.4.12（docs/153）：落锁关闭时没有落锁链，也就不会走 `onLocked()` 去打 `lastHitTs=now` 冷却；
     * 两个复位出口（断帧复位 / 跌破 exit）在关闭档由 [onFrame] 自己补打一次，
     * 否则复位后第一帧强信号就能立刻再命中解锁（关闭档"锁车后又 BLE 解锁"的成因之一）。
     * 打开档维持原样：冷却由落锁链的 `onLocked()` 负责。
     */
    private fun autoLockOn(): Boolean {
        return try {
            ConfigStore.bleEnabled && ConfigStore.bleAutoLock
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
    /**
     * **离开收尾**（仅由链路趋势确认离开 / 落锁流程收尾调用）。
     * 6.1.27：状态只由信号边沿驱动（≥enter→TRIGGERED、<exit 或无信号→IDLE）；
     * 本方法保留为离开完成时的 IDLE 收尾与限频打点，不再由解锁门禁/未发出等保护判据反向调用。
     */
    @Synchronized
    fun onLocked() {
        state = State.IDLE
        lastHitTs = System.currentTimeMillis()
        exitFrames = 0
        exitFirstTs = 0L
        quietLogged = false
        linkHits = 0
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
        // 6.1.27：状态只由信号驱动。进入阈值时 onFrame 已置 TRIGGERED；
        // 保护判据（上电/车速/限频）只影响"是否真的执行解锁"，不改 state。
        // lastHitTs 已由命中边沿记过，这里不重复后移（避免延长限频/安静期）。
    }

    /** 整机复位（关总开关 / 换绑车辆时用）。 */
    @Synchronized
    fun reset() {
        state = State.IDLE
        lastFrameTs = 0L
        lastGapMs = 0L
        lastHitTs = 0L
        lastStrongTs = 0L
        triggeredAt = 0L
        exitFrames = 0
        exitFirstTs = 0L
        quietLogged = false
        linkHits = 0
        // 6.3.5（docs/130）：整机复位（关总开关 / 换绑）时一并清云端落锁建连抑制
        CloudLockGuard.clear()
    }

    /**
     * 解锁指令最终**没发出去**（认证失败 / 挂起作废 / 写失败 / 会话未受理）→ 回滚 TRIGGERED。
     *
     * 【与「闸门拦下」的区别】闸门（车机 BT 已连 / 档位非 P）拦下**留在** TRIGGERED、
     * 本趟不重试（用户 2026-12-14 拍板的设计）；这里是"指令根本没出网卡"——
     * 不回滚就会一直卡在 TRIGGERED（连接态信号只续命不判、30s 无帧复位也到不了），
     * 18:51 实证：命中置位 → 认证失败 → 整段不再判解锁，直到 19:31 落锁才复位。
     *
     * 保留 `lastHitTs`（命中限频仍在）：命中→失败→回滚不会立刻重打，防止循环。
     */
    @Synchronized
    fun onUnlockNotSent() {
        // 6.1.27：不再回滚 IDLE —— 进入阈值即 TRIGGERED（纯信号）；
        // 失败由 30 s 限频挡重试，跌破 exit / 断帧才回 IDLE。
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
        // 6.3.7：记录本帧间隔（预热抑制解除判据用），再推进时间戳
        lastGapMs = gap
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
            // 6.4.12（docs/153）：落锁关闭档没有落锁链的 onLocked() 打冷却，复位时这里补一次
            // lastHitTs=now（30 s 限频）；打开档维持原样，由落锁链负责。
            val cool = !autoLockOn()
            if (cool) lastHitTs = now
            log("BLE_GAP_RESET", "断帧 " + (gap / 1000) + " s > " + (GAP_RESET_MS / 1000)
                + " s ⇒ 判离开，复位待机" + (if (cool) "（落锁关 → 打 30 s 冷却）" else ""))
        }

        // ---- ② 出口二：跌破 exit（打开档 4.7.2 起单帧即算；关闭档 6.4.13 起 ≥2 帧且跨度 ≥2 s）----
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

            // ★ 6.1.27：状态机只由信号驱动 —— 跌破 exit 即判离开（打开档单帧即 IDLE；
            //   关闭档 6.4.13 起 ≥2 帧且跨度 ≥2 s）。
            //   解锁后 30 s 安静期内不把跌破 exit 当离开证据（防刚解锁掏兜/转身误锁）；
            //   断帧 gap 30 s 仍照常复位（上面的出口一，不受安静期拦）。
            val quietRemain = quietRemainMs(now)
            if (quietRemain > 0L) {
                if (!quietLogged) {
                    quietLogged = true
                    log("BLE_EXIT_INHIBIT", "安静期还剩 " + (quietRemain / 1000) + " s，"
                        + "rssi=$rssi < exit=$exit 不判离开（单帧弱信号是噪声，docs/54）")
                }
                return Verdict(false, state, reset, false)
            }

            // 6.4.13（docs/153/154）：关闭档要求连续 ≥2 帧 < exit 且首帧→本帧 ≥2 s；
            // 打开档 1 帧 / 0 ms（与改前逐字节等价）。
            if (exitFrames == 0) exitFirstTs = now
            exitFrames++
            val autoLock = autoLockOn()
            val needFrames = if (autoLock) 1 else EXIT_FRAMES_AUTOLOCK_OFF
            val needMs = if (autoLock) 0L else EXIT_MIN_MS_AUTOLOCK_OFF
            val spanMs = now - exitFirstTs
            if (exitFrames < needFrames || spanMs < needMs) {
                // 帧数或跨度未凑满：保持 TRIGGERED，继续收后续弱帧
                return Verdict(false, state, reset, false)
            }

            state = State.IDLE
            exitFrames = 0
            exitFirstTs = 0L
            quietLogged = false
            linkHits = 0
            // 6.4.12（docs/153）：落锁关闭档补打 lastHitTs=now 冷却（见 autoLockOn() 注释）；
            // 复位后 30 s 内再来的强帧会被 BLE_MIN_INTERVAL_MS 挡下（suppressed，不下发解锁）。
            val cool = !autoLock
            if (cool) lastHitTs = now
            val how = if (needFrames <= 1) "1 帧"
                else "连续 $needFrames 帧且跨度 " + (spanMs / 1000) + " s（≥ " + (needMs / 1000) + " s）"
            log("BLE_DISARM", "$how rssi=$rssi < exit=$exit ⇒ 判离开，复位 IDLE"
                + (if (cool) "（落锁关 → 打 30 s 冷却）" else ""))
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

        // ★ 6.1.27：进入阈值先把状态推到 TRIGGERED（纯信号），限频只决定是否执行解锁。
        //   被 30 s 限频挡下的这次进入"丢弃"：状态已 TRIGGERED，需跌破 exit 再回来才有下一次机会。
        state = State.TRIGGERED
        triggeredAt = now
        exitFrames = 0
        exitFirstTs = 0L
        quietLogged = false          // 新一轮安静期，提示重新计一次
        val sinceLast = if (lastHitTs == 0L) Long.MAX_VALUE else now - lastHitTs
        if (sinceLast < BridgeContract.BLE_MIN_INTERVAL_MS) {
            return Verdict(false, state, reset, true)
        }
        lastHitTs = now
        return Verdict(true, state, reset, false)
    }

    /**
     * **喂一次信号**（`docs/110` §6.2）—— 广播帧与链路 RSSI 共用同一个入口。
     *
     * 【为什么必须统一在这层】`TRIGGERED` 之后的"是否离开"本来就在这里算。连接态另起
     * 一套判定会出现两套时间基准，失联误判几乎必然；所以连接态只是**多了一个信号来源**。
     *
     * 内部行为：
     * - 一律刷新 `lastFrameTs` ⇒ 断帧计时（含 20 s 落锁门槛）被自然续命，**不需要"冻结"分支**；
     * - `src=ADV` 完整走 [onFrame]（含 exit/gap 出口，行为与改动前逐字节相同）；
     * - `src=LINK` 只做"续命 + 进入判定"，且进入要求 [LINK_HIT_FRAMES] 连续帧。
     *   离开判定**不在这里**：链路的离开证据是"3 帧递减趋势"，由 `LegacyDirectProbe`
     *   的 LEAVE_CHECK 相位持有原始样本（这里只有一帧，判不了趋势）。
     *
     * @param allowHit 是否允许本帧**推进判定**（`false` = 只续命）。
     *
     * 【为什么要有这个开关（2026-12-14 通勤事故）】喂信号本身有副作用：`src=LINK` 命中时
     * 会把状态推到 `TRIGGERED`。而调用方（`LegacyNear`）在"会话已回收 / 相位不是预热态"
     * 时**不该**产生这个副作用 —— 否则验收顺序一反过来，就变成"状态说已解锁、解锁没做、
     * 落锁会话也没建"，且状态卡死到有人走开为止。现在由调用方先判守卫、再用 `false` 只喂命。
     *
     * ⚠ 即使 `allowHit=false`，`lastFrameTs` 仍会刷新 —— 20 s 无信号兜底依赖它，
     * 不能因为"这帧不判解锁"就让人在车里被云端落锁。
     */
    @Synchronized
    fun onSignal(
        now: Long,
        rssi: Int,
        src: Src,
        enter: Int,
        judge: Boolean = true,
        allowHit: Boolean = true,
    ): Verdict {
        if (src == Src.ADV) return onFrame(now, rssi, enter, judge)

        lastGapMs = 0L
        lastFrameTs = now
        if (rssi >= enter) lastStrongTs = now

        if (state == State.TRIGGERED) {
            // 已解锁/在车里：连接态信号只续命，不产生任何动作
            return Verdict(false, state, false, false)
        }
        if (!allowHit) {
            // 只续命：不累计连击、不推进状态（调用方处于"不该解锁"的相位）
            linkHits = 0
            return Verdict(false, state, false, false)
        }
        if (!judge || rssi < enter) {
            linkHits = 0
            return Verdict(false, state, false, false)
        }
        linkHits++
        if (linkHits < LINK_HIT_FRAMES) {
            return Verdict(false, state, false, false)
        }
        linkHits = 0
        state = State.TRIGGERED
        triggeredAt = now
        exitFrames = 0
        exitFirstTs = 0L
        quietLogged = false
        val sinceLast = if (lastHitTs == 0L) Long.MAX_VALUE else now - lastHitTs
        if (sinceLast < BridgeContract.BLE_MIN_INTERVAL_MS) {
            return Verdict(false, state, false, true)
        }
        lastHitTs = now
        return Verdict(true, state, false, false)
    }


    private fun log(tag: String, msg: String) {
        try {
            EventLog.info(tag, msg)
        } catch (_: Throwable) {
        }
    }
}
