package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract

/**
 * BLE 接近判定状态机（`docs/46` §6.1）—— **纯逻辑，无 Android 依赖**，跑在
 * `com.xiaomi.bluetooth` 的扫描回调线程上。
 *
 * 【为什么是双阈值（滞回）】
 * RSSI 会抖（人体遮挡、手机进兜、转身），单阈值会在临界点反复穿越：站在车边不动
 * 也会被连续触发多次。所以「进门」和「出门」用两个值：
 *   · 进入 = 用户调的阈值（亮屏 / 口袋各一套）
 *   · 退出 = 进入 - 10 dB（`BridgeContract.BLE_EXIT_DELTA_DB`，3.4.10 前为 13）
 * 落在两者之间是**缓冲带**：状态不变，不产生动作。
 *
 * 【30 s 最小间隔】
 * 滞回只管"站着不动"，挡不住"刚解完走去后备箱 → 信号跌破退出 → 又回来"。
 * 两道保护各管一类，缺一不可。
 *
 * 【两种会话模型（2026-11-26 第三轮，按用户口径定型）】
 * 屏幕状态决定我们用哪一套：
 *
 * ① **「息屏可用」关** ⇒ 息屏 = 会话结束；**亮屏是否复位要看"息屏期间最后一帧"**
 *    （3.4.5，见 [onScreenOff] / [onScreenOn]）。用户口径：这种模式下**息屏接近本就
 *    不该解锁**，所以息屏那一刻的「已解锁」是死状态，可以丢。
 *    但亮屏时不能无条件当新会话 —— 车在旁边时息屏期间照样有帧（实测 33 s 内 4 帧、
 *    -45~-64），"人一直在旁边"是可观测的：
 *      · 最近帧很新（≤ `NEARBY_CONFIRM_MS`）且不弱于 `enter` ⇒ 人没走 ⇒ 本轮不触发；
 *      · 否则 ⇒ 真新会话，按常规判定（有接近证据直接放行，无证据才查 `powerGear`）。
 * ② **「息屏BLE解锁」开** ⇒ 沿用下面的离开证据模型（息屏有帧，能拿到证据）。
 *    细分两档（3.4.8）：
 *      · 未开「优化息屏解锁体验」⇒ **单帧即命中、不查车况**（帧稀疏，快字优先）；
 *      · 开了优化 ⇒ 提档到 10% + "连续 2 帧跨 1 s"（= 3.4.7 及以前的口径）。
 *
 * 【三种"允许再次解锁"的证据，缺一不可轻信（2026-11-26 实车第二轮）】
 * 复位 = 允许再次解锁，所以复位必须有**可信的离开证据**：
 *   ① 帧里看到 < exit **连续 2 帧**（`EXIT_CONFIRM_FRAMES`）⇒ 真走远，最强证据
 *      （4.0.1 起；此前要求"持续 6 s"，见 [EXIT_CONFIRM_FRAMES] 注释）；
 *   ② 长时间**完全没有帧**（`LOST_GIVEUP_MS`，且失联期间几乎没收到帧）⇒ 车不在了。
 * 反面教材（本轮实车 bug）：把"收不到帧"直接当"已离开"，30 s 没帧就复位，
 * 亮屏那一下的帧突发立刻又解锁一次。收不到帧 ≈ 可能只是**我们没在听**，
 * 不等于**车不在**。所以失联先转 `LOST`（保持"已解锁"），必须再拿到 ① / ② 才复位。
 *
 * 反过来的反面教材（3.4.2）：只认 ①/② 也不行 —— 熄火下车走人后回来亮屏，一次都不解锁。
 * 当时的判断依据是"离车全程零帧"，但那是 **3.4.1 的日志假象**：3.4.1 在
 * `shouldJudge=false` 时直接 return，连"收到过帧"都不记，所以看起来零帧。
 *
 * 【线程模型】
 * 只在扫描回调线程调用（单线程），但方法加了 `@Synchronized` —— 复位可能由
 * 屏幕开关/配置变更线程触发，成本可忽略。
 */
object BleHitDetector {

    /**
     * 多久没收到"我的车"的帧就认为**可能**已离开（不是"确定离开"）。
     *
     * 实测帧间隔大约 **5~8 s**（4 次实测：7/8/5/6 s；走近时能到 1 s 内 2 帧），
     * 30 s 一帧都没有只可能是"不在附近"**或**"我们没在扫"（息屏降档 / 系统暂停
     * 第三方扫描 / 广播被遮挡）。后者的存在正是 3.4.1 bug 的来源，
     * 所以这个阈值只用来进入 `LOST`，不再直接复位。
     */
    private const val STALE_RESET_MS = 30_000L

    /**
     * 离开确认帧数：**连续**这么多帧跌破退出阈值才算真走远。
     *
     * 【为什么必须加（2026-11-26 实车 bug）】原来单帧跌破 exit 就复位，而"复位"等价于
     * "允许再次解锁"。车内 RSSI 一直在 -45 左右，永远不满足 exit（-85），
     * 所以开着车不会重复解锁 —— 但只要有任何一次**误复位**（屏幕切换、改阈值、
     * 进程重启），下一帧就立刻满足进入条件，表现为"一亮屏就自动解锁"。
     * 参考车控 App（`com.qinl.car.pub`）的做法：它用 `farSinceAt + farWarmCount`
     * 双条件确认离开，且进入阈值再低 6 dB 才算远。我们取其思路。
     *
     * 【为什么从"持续 6 s"改成"连续 2 帧"（4.0.1，2026-11-29 用户拍板）】
     * 6 s 跨度在本机帧率下**几乎不可达**，而且判定是事件驱动的（时间比较写在"下一个弱帧
     * 到来时"，没有独立定时器），所以"只扫到一帧 <exit 就断帧"必然失败：
     *   · 2026-11-29 中午离开段（帧间隔 6~9 s）4 次尝试只成功 1 次，成功那次靠的是
     *     "13 s 内一个帧都没来"；三次失败都是被中间一帧回到缓冲带（-87 / -93 / -94）清零。
     *   · 同一时刻下午骑车路过：`-99` 一帧之后再无帧 ⇒ 永远确认不了。
     * 更要命的是通过率对帧间隔**非单调**：帧太密被中间帧打断，帧太稀连第二帧都没有。
     *
     * 改成"连续 2 帧"与命中窗口（`BridgeContract.BLE_MIN_HITS`，2026-11-27 拍板的双帧口径）
     * 完全对称：**进入要连续两帧达标，离开也要连续两帧跌破**，连续性由"中间来一帧 ≥exit
     * 就清零"保证，不再看时间跨度。
     *
     * 【代价，必须知道】离开确认变容易 ⇒ "在车附近徘徊"更容易被复位成 IDLE，
     * 之后一帧回到 enter 以上就会再解锁一次。实车已知样本：11-29 中午 11:44:53/56 连续两帧
     * -96 就会在新口径下复位，11:45:27 的 -79 随即会命中。要压这个副作用得配
     * "命中后到车确认"或"复位后冷却"，属另一项改动。
     */
    private const val EXIT_CONFIRM_FRAMES = 2

    /**
     * 失联兜底：连续这么久**几乎没有帧**就认定车确实不在了，允许重新解锁。
     *
     * 为什么不是"失联超过 X 就复位"：人在车里、屏幕灭着时，帧本来就稀疏甚至断流
     * （系统息屏只给 5% 占空比），按时间复位会在车里反复误解锁。所以再加一条
     * "失联期间几乎没收到帧"（`LOST_MAX_FRAMES`）—— 人在车里帧是会持续来的。
     */
    private const val LOST_GIVEUP_MS = 30 * 60_000L

    /** 失联期间收到多少帧以内仍算"确实没在车边"（超过则认为人还在车旁/车里）。 */
    private const val LOST_MAX_FRAMES = 3

    /**
     * 上电后抑制 BLE 再次解锁的时长。
     *
     * 【为什么需要这一层（2026-11-26 实车）】状态机的"离开证据"是**推断**，
     * 推断总有失手的时候（见 `LOST_GIVEUP_MS`）。而且现实中"车已经上电了还去解锁"
     * 这个动作本身就是多余的 —— 用它当最后一道闸门，比任何 RSSI 推断都稳。
     * 只在**本进程**内记忆（第四执行源在蓝牙进程，各执行进程状态互不相通），
     * TTL 兜底，不会永久挡住。
     */
    private const val POWER_HOLD_MS = 10 * 60_000L

    /**
     * 亮屏时判定「人一直在附近」的失联窗口。
     *
     * 息屏期间若最近一次收到帧还在此窗口内、且信号不弱于亮屏阈值，就认为人没走，
     * 亮屏不算新会话（见 `onScreenOn`）。取 120 s 的理由：
     *   · 实测「车内息屏 30 s 再亮屏」是 12~53 s，窗口必须明显大于它；
     *   · 真下车走人，人走出广播范围后帧就断了，gap 会迅速涨到分钟/小时级；
     *   · 车就停在旁边（充电、车内久坐）时帧持续，gap 一直很小，任何窗口都够。
     * 只有一种情况会失效：车停止广播 **且** 人在车内停留超过窗口 —— 见 docs/47 §4.3。
     */
    private const val NEARBY_CONFIRM_MS = 120_000L

    enum class State { IDLE, TRIGGERED }

    /**
     * 一次判定的结论。
     *
     * @param hit        本次是否应该下发解锁
     * @param state      判定后的状态
     * @param hits       窗内累计帧数（日志用）
     * @param reset      本次是否发生了「确认离开 → 复位」（日志用）
     * @param suppressed 本可命中，但被 30 s 最小间隔挡下（日志用）
     * @param lost       当前是否处于「失联保持」态（日志用）
     * @param needPowerCheck 本次命中**没有任何接近证据**，需执行层查一次车况才能决定发不发（见 `onScreenOn`）
     */
    data class Verdict(
        val hit: Boolean,
        val state: State,
        val hits: Int,
        val reset: Boolean,
        val suppressed: Boolean,
        val lost: Boolean,
        val needPowerCheck: Boolean = false,
    )

    private var state = State.IDLE
    private var winStart = 0L
    private var hits = 0
    private var minRssiInWin = 0
    private var lastTriggerTs = 0L
    private var lastSeenTs = 0L
    private var lastRssi = 0
    /** 连续跌破 exit 的帧数（0 = 当前不在"疑似离开"区间）。4.0.1 前记的是时刻 + 6 s 跨度。 */
    private var exitFrames = 0

    /** 失联保持中（曾 TRIGGERED，后来帧断了）。保持期间一律不触发，直到拿到离开证据。 */
    private var lost = false
    private var lostSince = 0L
    private var lostFrames = 0

    /** 上电抑制到期时刻（0 = 无抑制）。 */
    private var powerHoldUntil = 0L

    /**
     * 息屏那一刻是否处于「已解锁」态（由 [onScreenOff] 记录）。
     *
     * [onScreenOn] 判"人一直在旁边"的**必要前提**：只有"刚解锁过就息屏"才谈得上
     * "人还坐在车里"。若息屏前本来就是 IDLE（很久没解锁 ⇒ 人不在），那么亮屏时
     * 无论最后那帧多近多强，都该按新会话判 —— 否则"走到车边、手机在口袋里刚收到两帧、
     * 然后点亮屏幕"会被误判成"一直在旁边"而不解锁。
     */
    private var triggeredAtScreenOff = false

    /**
     * 本次**亮屏会话**内是否拿到「接近过程」的证据（= 见过连续弱帧）。
     *
     * 这是 3.4.3「方案 A」的判定基础：亮屏时状态机复位，于是每次亮屏都要重新回答
     * "人是走过来的还是本来就在车里"。有接近证据 = 确实在从远处靠近（放行）；
     * 没有 = 两者不可区分（交车况裁决）。
     *
     * 【3.4.4：证据必须"持续"，单帧不算】3.4.3 是"见过一帧 < enter 就置位"，于是
     * 车内偶发一帧跌落（手机塞座椅下/身体遮挡/亮屏瞬间射频未稳）就会把整场会话变成
     * "有证据"，之后所有命中零查询直接下发 —— 正是 3.4.1 那个 bug 的复发形态。
     * 现在要求**连续 ≥ `BLE_MIN_HITS` 帧**且跨度 **≥ `BLE_WINDOW_MS`**（与命中窗口
     * 完全对称：进入要持续 `BLE_WINDOW_MS`（1 s），证据也要持续 1 s），
     * 中间被强帧打断就重新计数。
     * 代价：真只扫到一帧弱帧时会多一次车况查询（1~2 s），换取车内不再误解锁。
     */
    private var sawApproach = false

    /** 弱帧证据：当前连续区间的起点（0 = 不在连续区间内）。 */
    private var approachSince = 0L

    /** 弱帧证据：当前连续区间的帧数。 */
    private var approachHits = 0

    @Synchronized
    fun currentState(): State = state

    /**
     * **息屏 = 会话结束**（仅当「息屏可用」关着时由 `BleEnv.setScreenOn` 调用）。
     *
     * 依据用户口径：这种模式下息屏接近本就不该解锁，所以息屏那一刻的「已解锁」
     * 只是个死状态，可以整机复位。**但复位只发生在息屏**，亮屏要不要复位由
     * [onScreenOn] 按"息屏期间最后一帧"决定（3.4.5 修的正是这里）。
     *
     * 【保留的东西】`powerHoldUntil` 与 `lastSeenTs` / `lastRssi` 都不清 ——
     * 前者让亮屏后的命中直接被上电抑制挡掉，后者是亮屏判"人走没走"的唯一依据。
     */
    @Synchronized
    fun onScreenOff() {
        // 记住"息屏前是不是刚解锁过"：这是亮屏判"人一直在旁边"的前提条件
        triggeredAtScreenOff = (state == State.TRIGGERED)
        state = State.IDLE
        winStart = 0L
        hits = 0
        minRssiInWin = 0
        exitFrames = 0
        lost = false
        lostSince = 0L
        lostFrames = 0
        // 新会话：30 s 限频不该跨会话生效（否则下车走人再上车会被上一次解锁挡住）
        lastTriggerTs = 0L
        sawApproach = false
        approachSince = 0L
        approachHits = 0
    }

    /**
     * **亮屏：先用"息屏期间最后一帧"判断人走没走，再决定要不要复位**（3.4.5）。
     *
     * 【为什么不再无条件复位】3.4.3 / 3.4.4 是"亮屏即复位 + 无接近证据就查 powerGear"，
     * 实车暴露两个问题：
     *   ① `powerGear` 只有 `3`=已上电是实测确认的，`0/1` 语义未知（`Models.kt:13`）。
     *      实测「解锁成功后、门还没开」时就是 `powerGear=1`，所以它分不清
     *      "熄火坐在车里"和"熄火锁车走人"—— 判据本身无效。
     *   ② 车在本机附近时**息屏期间照样有帧**（3.4.4 已能记录：实测 33 s 内 4 帧、
     *      -45~-64）。"人一直在旁边"本来就是可观测的，无条件复位等于把这个信息扔了。
     *
     * 所以改成：息屏期间最近一帧若够近（≤ `NEARBY_CONFIRM_MS`）、够强（≥ enter），
     * 就认定人没走 → 保持「已解锁」，本轮不触发，等离开证据（连续 2 帧跌破 exit）。
     *
     * 【为什么这条判据可信】人真下车走远，帧会随距离衰减到收不到，gap 迅速涨到
     * 分钟/小时级 → 判定为新会话 → 正常解锁（"下车走人回来"不会被堵死）。
     *
     * @param enter 亮屏阈值（判断"够不够强"按亮屏口径，与息屏时的阈值无关）
     * @return true = 判定人一直在旁边，未复位
     */
    @Synchronized
    fun onScreenOn(enter: Int): Boolean {
        val now = System.currentTimeMillis()
        val gap = if (lastSeenTs == 0L) Long.MAX_VALUE else now - lastSeenTs
        // 三个条件同时成立才算"人一直在旁边"：
        //   ① 息屏前刚解锁过（否则本来就不在场，见 triggeredAtScreenOff）
        //   ② 息屏期间最近一帧够新（人走远后帧会随距离断掉）
        //   ③ 那帧还没跌破**退出阈值**（= enter - 10 dB，3.4.10 前为 13）
        //
        // ③ 用的是 exit 而不是 enter：判"人走没走"只看"是否已经在往外走"，
        // 不看"够不够近到能触发"。车内手机塞包里/座椅下会掉到 -80 上下，
        // 若拿 enter（-78）卡，就会把"人在车里"误判成"人走了"。
        val exit = enter - BridgeContract.BLE_EXIT_DELTA_DB
        if (!triggeredAtScreenOff || gap > NEARBY_CONFIRM_MS || lastRssi < exit) {
            onScreenOff()
            return false
        }
        // 人一直在旁边：视为"已经解锁过"，需再见离开证据才允许再次解锁
        state = State.TRIGGERED
        winStart = 0L
        hits = 0
        minRssiInWin = 0
        exitFrames = 0
        lost = false
        lostSince = 0L
        lostFrames = 0
        lastTriggerTs = 0L
        sawApproach = false
        approachSince = 0L
        approachHits = 0
        log("BLE_SCREEN", "亮屏｜息屏期间 " + (gap / 1000) + " s 前仍在收帧（rssi=" + lastRssi
            + " ≥ enter=" + enter + "）→ 判定人一直在附近，本轮不触发")
        return true
    }

    /**
     * **只清窗口、不动状态**（屏幕切换 / 阈值口径变化时用）。
     *
     * 【2026-11-26 修 bug】原来屏幕一变就 `reset()`，等于把"我已经解锁过"这件事忘掉；
     * 车内信号远强于阈值，下一帧立刻再次命中 → 「解锁后手机放车上，一亮屏就再解锁」。
     * 屏幕切换只是换了阈值口径（亮屏/口袋），窗内累计不该混算，但**是否已解锁**必须保留。
     */
    @Synchronized
    fun onScopeChanged() {
        winStart = 0L
        hits = 0
        minRssiInWin = 0
    }

    /** 整机复位（关总开关 / 换绑车辆时用）：连"已解锁"状态一起清）。 */
    @Synchronized
    fun reset() {
        state = State.IDLE
        winStart = 0L
        hits = 0
        minRssiInWin = 0
        exitFrames = 0
        lost = false
        lostSince = 0L
        lostFrames = 0
        powerHoldUntil = 0L
        lastTriggerTs = 0L
        sawApproach = false
        approachSince = 0L
        approachHits = 0
        triggeredAtScreenOff = false
    }

    /**
     * 记录"车已上电"（由执行层在 `VERIFY_OK` 时调用，**仅本进程有效**）。
     *
     * 之后 [POWER_HOLD_MS] 内的 BLE 命中不再下发解锁 —— 车都上电了，再解锁纯属多余；
     * 这条也顺手把"状态机推断失手"的后果兜住。确认离开（连续 2 帧跌破 exit）会提前解除。
     */
    @Synchronized
    fun markPoweredOn() {
        // 只在**真的跑过 BLE 判定**的进程里生效（`CommandSender.verify` 是四个执行
        // 进程共用的，NFC / 三击也走它）。没喂过帧 = 本进程没有 BLE 判定，直接忽略。
        if (lastSeenTs == 0L) return
        val now = System.currentTimeMillis()
        powerHoldUntil = now + POWER_HOLD_MS
        log("BLE_POWER_HOLD", "车已上电 → " + (POWER_HOLD_MS / 60_000)
            + " 分钟内 BLE 命中不再重复解锁")
    }

    /**
     * 车况确认「仍在通电」→ 判定人就在车里/车旁，保持「已解锁」并续上上电抑制。
     *
     * 由执行层在 `powerGear == 3` 时回调（见 `BleLocalExec.runFlow`）。续期抑制是为了
     * 省掉下一次无接近证据的命中 —— 10 分钟内再来一次会直接被 `BLE_SKIP` 挡掉。
     */
    @Synchronized
    fun onConfirmedInUse() {
        lost = false
        state = State.TRIGGERED
        exitFrames = 0
        winStart = 0L
        hits = 0
        powerHoldUntil = System.currentTimeMillis() + POWER_HOLD_MS
    }

    /** 上电抑制剩余时长（≤0 = 无抑制）。 */
    @Synchronized
    fun powerHoldRemainMs(now: Long): Long = powerHoldUntil - now

    /**
     * 喂一帧。
     *
     * @param now    当前时刻（`System.currentTimeMillis`，与事件时间戳同源）
     * @param rssi   本帧信号强度
     * @param enter  当前生效的进入阈值（亮屏阈值 / 口袋阈值）
     * @param judge  这一帧要不要参与判定。`false`（息屏且未开"息屏解锁"）时**只更新
     *               存活性**：不能让"息屏不判"变成"以为车走了"（本轮 bug 的同源问题）。
     * @param singleFrame 帧粒度（3.5.0 起由用户选项决定，与屏幕状态无关）：
     *               `true` = 单帧即命中、**不查车况**；`false` = 连续两帧达标（不看时间跨度）。
     */
    @Synchronized
    fun onFrame(
        now: Long,
        rssi: Int,
        enter: Int,
        judge: Boolean = true,
        singleFrame: Boolean = false,
    ): Verdict {
        val exit = enter - BridgeContract.BLE_EXIT_DELTA_DB
        val gap = if (lastSeenTs == 0L) 0L else now - lastSeenTs

        // ---- ① 帧中断判定：只降级为"失联保持"，**不复位** ----
        //
        // 复位只靠"跌破退出阈值"是不够的：**收不到任何帧**时（车开走了、广播停了、
        // 手机进了电梯），一帧都不会来，状态就永远停在 TRIGGERED —— 下次回到车边
        // 因为还在 TRIGGERED 而不会触发，表现为"功能突然失效，重启蓝牙才好"。
        // 但反过来，"收不到帧"也可能是我们没在听（息屏降档 / 系统暂停扫描）。
        // 所以：先进入 lost（保持已解锁、不触发），拿到离开证据才复位。
        if (gap > STALE_RESET_MS) {
            winStart = 0L
            hits = 0
            minRssiInWin = 0
            exitFrames = 0
            // 帧中断 = 连续性中断：弱帧证据不能跨越一段"我们没在听"的空洞
            approachSince = 0L
            approachHits = 0
            if (state == State.TRIGGERED && !lost) {
                // 断帧前最后听到的信号在**进入阈值以上** = 断之前人就在车旁/车里。
                // 这种情况不能当"走了"（我们可能只是没在扫）；反之若最后听到时
                // 已经低于进入阈值，说明本来就在往外走，按离开处理更合理。
                if (lastRssi >= enter) {
                    lost = true
                    // 【失联计时起点（4.0.2，用户拍板方案 A）】必须回推到"最后听到车"的时刻，
                    // 不能用 now。now 是"这段沉默结束后收到的第一帧"的时刻 —— 照它算，
                    // 沉默 2 h 39 min 后进门的那一帧 lostMs = 0，出口 b（≥120 s）不满足、
                    // 出口 c（≥30 min）也不满足 ⇒ 这一帧既不触发也不复位，白扔；
                    // 要解锁还得再干等 2 分钟。口径上"失联时长"本来就该是沉默时长 gap。
                    lostSince = now - gap
                    lostFrames = 0
                    log("BLE_LOST", "帧中断 " + (gap / 1000) + " s（最后 rssi=" + lastRssi
                        + " ≥ enter=" + enter + "）→ 保持「已解锁」，需离开证据才重新武装")
                } else {
                    state = State.IDLE
                    powerHoldUntil = 0L
                    lastSeenTs = now
                    lastRssi = rssi
                    log("BLE_DISARM", "帧中断 " + (gap / 1000) + " s，断前已在阈值以下（rssi="
                        + lastRssi + " < enter=" + enter + "）→ 视为离开，下次接近可再解锁")
                    return Verdict(false, state, 0, true, false, false)
                }
            }
        }
        // 存活时间戳就地更新：失联期间也要能反映"最近一次听到车"是什么时候
        lastSeenTs = now
        lastRssi = rssi
        // ---- 接近证据：必须是**连续**弱帧，单帧不算（3.4.4）----
        //
        // 单帧弱信号有太多来源：手机塞座椅下、身体短暂遮挡、亮屏瞬间射频还没稳住。
        // 一旦拿它当证据，整场会话都不再查车况 —— 车内误解锁就回来了。
        // 所以证据的判定标准与"进入"完全对称：连续 ≥ BLE_MIN_HITS 帧、跨度 ≥ BLE_WINDOW_MS。
        if (rssi < enter) {
            if (approachSince == 0L) {
                approachSince = now
                approachHits = 1
            } else {
                approachHits++
                if (!sawApproach
                    && approachHits >= BridgeContract.BLE_MIN_HITS
                    && now - approachSince >= BridgeContract.BLE_WINDOW_MS
                ) {
                    sawApproach = true
                    log("BLE_APPROACH", "连续 " + approachHits + " 帧低于 enter=" + enter
                        + "（跨度 " + (now - approachSince) + " ms，最近 rssi=" + rssi
                        + "）→ 记为接近证据，本次命中不再查车况")
                }
            }
        } else {
            // 强帧打断连续性：中间"摸到近场"再退回去，不算从远处走过来
            approachSince = 0L
            approachHits = 0
        }

        // ---- ② 失联保持：只有拿到离开证据才允许再次解锁 ----
        if (lost) {
            lostFrames++
            if (rssi < exit) {
                exitFrames++
                if (exitFrames < EXIT_CONFIRM_FRAMES) {
                    // 失联期间的状态本来就是"疑似离开"，所以第 1 帧远场帧只记账
                    return Verdict(false, state, 0, false, false, true)
                }
                lost = false
                state = State.IDLE
                exitFrames = 0
                winStart = 0L
                hits = 0
                // 已确认离开 = 车大概率熄火锁车，上电抑制该让位给下一次真实接近
                powerHoldUntil = 0L
                // 新会话：接近证据不跨会话携带（3.4.9，缺口 C）
                sawApproach = false
                approachSince = 0L
                approachHits = 0
                log("BLE_REARM", "失联后连续 " + EXIT_CONFIRM_FRAMES + " 帧 <exit=" + exit
                    + " → 重新武装，下次接近可解锁|rssi=" + rssi)
                return Verdict(false, state, 0, false, false, false)
            }
            exitFrames = 0
            val lostMs = now - lostSince

            // ---- 强帧新会话出口（3.4.9，用户拍板）----
            //
            // 【为什么必须有】LOST 原设计假设"失联 = 人走远"，出口只有两条：
            // 弱帧（<exit）确认 / 30 分钟无帧。但实测 exit = enter−13（3.4.10 起为 −10）在正常走动距离
            // 几乎到不了（5 m 外 -75~-83，exit 要 -92），而 lostFrames 又会被恢复后的
            // 强帧撑爆 ⇒ 30 分钟自愈同样永不满足。息屏解锁开启后 `onScreenOn` 的
            // "新会话复位"被旁路（`BleEnv.setScreenOn` 只调 `onScopeChanged`），
            // LOST 一旦进入就**永久卡死**（除非重启蓝牙）。
            //
            // 【出口语义】失联 ≥ `NEARBY_CONFIRM_MS`（120 s，与亮屏三条件同一口径）后
            // 又收到 ≥exit 的帧 ⇒ 视为新接近：复位重武装，**本帧继续走正常判定**
            // （基础档单帧立即解锁；优化档攒 2 帧窗口）。
            // 代价：车内停播 >2 min 又醒会多解锁一次（可逆；优化档查车况可拦已上电）。
            if (rssi >= exit && lostMs >= NEARBY_CONFIRM_MS) {
                lost = false
                lostSince = 0L
                lostFrames = 0
                state = State.IDLE
                exitFrames = 0
                winStart = 0L
                hits = 0
                minRssiInWin = 0
                powerHoldUntil = 0L
                lastTriggerTs = 0L
                // 新会话：接近证据不跨会话携带（否则优化档会跳过本该有的车况兜底）
                sawApproach = false
                approachSince = 0L
                approachHits = 0
                log("BLE_REARM", "失联 " + (lostMs / 1000) + " s 后收到 ≥exit 的帧（rssi="
                    + rssi + " ≥ exit=" + exit + "）→ 视为新接近，重新武装并按本帧判定")
                // 不 return：本帧继续往下走（单帧模式立即命中 / 优化档攒窗口）
            } else if (lostMs >= LOST_GIVEUP_MS && lostFrames <= LOST_MAX_FRAMES) {
                lost = false
                lostSince = 0L
                state = State.IDLE
                winStart = 0L
                hits = 0
                powerHoldUntil = 0L
                log("BLE_REARM", "失联 " + (lostMs / 60_000) + " 分钟且期间仅 " + lostFrames
                    + " 帧 → 判定车已离开，重新武装")
                return Verdict(false, state, 0, false, false, false)
            } else {
                return Verdict(false, state, 0, false, false, true)
            }
        }

        if (state == State.TRIGGERED) {
            if (rssi >= exit) {
                // 信号回到缓冲带以上 → 取消"疑似离开"的连续计数（避免抖动一点点就复位）
                exitFrames = 0
                return Verdict(false, state, 0, false, false, false)
            }
            // 跌破 exit：**要连续 EXIT_CONFIRM_FRAMES 帧才认**（单帧跌倒可能只是转身/遮挡）。
            // 4.0.1 前要求"持续 6 s"，在 5~9 s 的帧间隔下几乎攒不满，见 EXIT_CONFIRM_FRAMES 注释。
            exitFrames++
            if (exitFrames < EXIT_CONFIRM_FRAMES) {
                log("BLE_DEPART", "跌破退出阈值 $exit（第 " + exitFrames + "/"
                    + EXIT_CONFIRM_FRAMES + " 帧，连续达标才确认离开）|rssi=" + rssi)
                return Verdict(false, state, 0, false, false, false)
            }
            state = State.IDLE
            winStart = 0L
            hits = 0
            minRssiInWin = 0
            exitFrames = 0
            // 真走了：上电抑制没有意义了（否则下车走远再回来会被它挡一次）
            powerHoldUntil = 0L
            // 新会话：接近证据不跨会话携带（3.4.9，缺口 C）——否则下一次接近的命中
            // 会带着上一次的旧证据直接放行，跳过本该有的车况兜底
            sawApproach = false
            approachSince = 0L
            approachHits = 0
            log("BLE_DISARM", "已确认离开（连续 " + EXIT_CONFIRM_FRAMES
                + " 帧 <exit），下次接近可再解锁|rssi=" + rssi)
            return Verdict(false, state, 0, true, false, false)
        }

        // 息屏且未开「息屏可用」：不判"进入"（用户可能只是掏出手机），
        // 但**离开判定照做** —— 它只会让状态更容易复位，绝不会误解锁，
        // 而且顺手解决了"息屏走远、回来亮屏却还停在已触发"的老问题。
        if (!judge) {
            winStart = 0L
            hits = 0
            minRssiInWin = 0
            // 息屏不判进入 ⇒ 也不该攒"接近证据"，否则残留会跨到下一次会话
            approachSince = 0L
            approachHits = 0
            return Verdict(false, state, 0, false, false, false)
        }

        // 未达标：整窗作废（窗内必须全程达标，见 docs/46 §6.1）
        if (rssi < enter) {
            winStart = 0L
            hits = 0
            minRssiInWin = 0
            return Verdict(false, state, 0, false, false, false)
        }

        if (singleFrame) {
            // ---- 单帧（默认）：达标一帧即命中 ----
            //
            // 【为什么单帧路径不查车况】单帧永远攒不出"接近证据"（`sawApproach` 要求
            // 连续 ≥2 帧 **低于** enter，而命中帧必然 ≥ enter），按原规则会每次都查
            // （+0.2~2.5 s）。而 `powerGear` 只有 `==3` 能识别：它挡下的是"人在用车时又
            // 解锁一次"（多余但可逆），误伤的却是"充电/上电驻车时走近想开锁"（docs/47 §4.3）。
            // 用户 2026-11-27 拍板：单帧不查车况，零额外延迟。
            winStart = 0L
            hits = 1
            minRssiInWin = rssi
        } else {
            // ---- 双帧：连续两帧都达标才命中 ----
            //
            // 【为什么不再要求"跨度 ≥1 s"】那条 1 s 窗口是 3.4.x 时代的折中，本意是
            // "别被单帧抖动骗到"。但它同时把判定拖成"至少等一个广播周期 + 1 s"，
            // 而且在本机 3 s 扫描周期档下等于白等（docs/47 §4.7）。
            // 用户 2026-11-27 拍板：双帧只要求「连续两帧达标」，不再看时间跨度。
            // 连续性仍由两处保证：① 中途来一帧 <enter 立刻整窗作废（见上方 if）；
            // ② 断帧超过 STALE_RESET_MS 时 at 顶部已把 hits 清 0（跨"没在听"的空洞不算连续）。
            if (winStart == 0L) {
                winStart = now
                hits = 1
                minRssiInWin = rssi
                return Verdict(false, state, hits, false, false, false)
            }

            hits++
            if (rssi < minRssiInWin) minRssiInWin = rssi

            if (hits < BridgeContract.BLE_MIN_HITS || minRssiInWin < enter) {
                return Verdict(false, state, hits, false, false, false)
            }
        }

        // 窗满足（单帧模式下等价于"立刻满足"）：先看限频，再决定是否触发
        winStart = 0L
        val sinceLast = if (lastTriggerTs == 0L) Long.MAX_VALUE else now - lastTriggerTs
        if (sinceLast < BridgeContract.BLE_MIN_INTERVAL_MS) {
            return Verdict(false, state, hits, false, true, false)
        }
        lastTriggerTs = now
        state = State.TRIGGERED
        exitFrames = 0
        // 本次亮屏会话里一帧 <enter 都没见过 = 无法证明"人是走过来的" → 交车况裁决。
        // 有连续弱帧证据说明有接近过程，直接放行（这条路径零查询、零额外延迟）。
        // 息屏单帧模式恒不查（见上方注释）。
        val needPower = !singleFrame && !sawApproach
        log("BLE_ARM", "已解锁 → 进入已触发态；需确认离开（连续 " + EXIT_CONFIRM_FRAMES
            + " 帧跌破 exit）后才允许再次解锁|rssi=" + rssi
            + (if (singleFrame) "|单帧，不查车况"
            else if (needPower) "|无接近证据，命中前需车况确认" else "|有接近证据"))
        return Verdict(true, state, hits, false, false, false, needPower)
    }

    /** 状态跃迁留痕（`BLE_ARM/BLE_DEPART/BLE_DISARM`）：现场排查"为什么又解锁/为什么不解锁"全靠它。 */
    private fun log(tag: String, msg: String) {
        try {
            EventLog.info(tag, msg)
        } catch (_: Throwable) {
        }
    }
}
