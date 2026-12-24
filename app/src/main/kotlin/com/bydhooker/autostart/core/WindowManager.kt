package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.island.IslandEvent
import com.bydhooker.autostart.island.IslandReporter
import com.bydhooker.autostart.model.UnlockEvent

/**
 * 触发源（`15` §3.2 ②；B3：Hook 回调 → UnlockEvent → WindowManager）。
 * 仅回调壳，零逻辑；NFC 扩展位 = 追加 source 常量（V2，`15` §14）。
 */
object TriggerSource {

    /**
     * 解锁指令入口（Hook 回调线程调用，**绝不做网络**）。
     *
     * 判定顺序（T05）：总开关 → UNLOCK 事件 → 模式分流（`15` §2 / §4.1 / §4.2）。
     * - 总开关关闭：只落 GATE_SKIP，不产事件（`18` §7.1 文案）
     * - M1：原窗口逻辑，**一行不动**
     * - M2：无窗口、无门开判定，直接「解锁即上电」（M2Runner）
     */
    fun onUnlockCommand(source: String, ts: Long) {
        if (!ConfigStore.enabled) {
            EventLog.debug("GATE_SKIP", "未满足条件：总开关关闭")
            return
        }
        // 2026-11-12 23:4x：新增三击来源后，文案不能再写死「App 内解锁」
        val srcText = when (source) {
            "triple" -> "电源键三击"
            "nfc" -> "NFC 卡片"
            else -> "App 内解锁"
        }
        EventLog.info("UNLOCK", "检测到解锁（来源：$srcText）")
        val event = UnlockEvent(source, ts)
        if (ConfigStore.mode.equals("M2", ignoreCase = true)) {
            M2Runner.onUnlock(event)
        } else {
            // 2026-12-08 用户拍板：App / 三击 / NFC 三条链的「开门上电」统一按 BLE 的口径开窗
            // —— 都带固定唤醒节拍。理由：四条链在 M1 阶段是同一件事（解了锁、开窗等 leftFrontDoor），
            // 不带节拍时只能靠 `maybeAwake` 被动兜底，实测门值很容易整窗错过（docs/67 段三的旧口径作废）。
            WindowManager.onUnlock(event, BridgeContract.WAKE_CADENCE_PERIOD_MS)
        }
    }

    /**
     * 三击解锁入口（`docs/125`，6.3.0）：只看三击自己的 `tripleAutoPower/triplePowerMode`，
     * **不再检查 APP 方案的 `enabled/mode`**（两条链的选项已剥离）。
     *
     * M1：开统一窗口（来源「电源键三击」）等主驾门被拉开；M2 正常由 `InjectableExec`
     * 的 1 s 延迟快路径处理，这里留兜底（与 APP/NFC 的 M2 同走 M2Runner）。
     */
    fun onTripleUnlockCommand(ts: Long) {
        if (!ConfigStore.tripleAutoPower) {
            EventLog.debug("GATE_SKIP", "未满足条件：三击自动上电开关关闭")
            return
        }
        EventLog.info("UNLOCK", "检测到解锁（来源：电源键三击）")
        val event = UnlockEvent("triple", ts)
        if (ConfigStore.triplePowerMode.equals("M2", ignoreCase = true)) {
            M2Runner.onUnlock(event)
        } else {
            WindowManager.onUnlock(event, BridgeContract.WAKE_CADENCE_PERIOD_MS)
        }
    }

    /**
     * NFC 刷卡入口（`docs/30` §5.4；2026-11-11 22:5x）。
     *
     * 与 APP 解锁定共用同一套 M1 窗口（D10：同一 `T0`/`alreadySent`/状态机），
     * 所以这里只做「NFC 专属门控」然后交给同一个 `WindowManager.onUnlock`。
     *
     * 与 [onUnlockCommand] 的差别：
     * - 不检查 APP 方案的 `enabled`（那是 APP 卡自己的开关），只看 `nfcEnabled`
     * - 事件来源标 `nfc`，日志里能区分是刷卡还是 App 内解锁
     *
     * TODO(P2+): D9「已上电不开窗」需要 `StatusCache`（最近一帧车况）才能判，
     * 本轮先不做 —— 下发层面 Gate 的「已上电跳过」仍在兜底，多开一次窗只是多轮询，
     * 不会误下发。
     */
    fun onNfcSwipe(ts: Long) {
        if (!ConfigStore.nfcEnabled) {
            EventLog.debug("GATE_SKIP", "未满足条件：NFC 开关关闭")
            return
        }
        if (ConfigStore.nfcSelectedAid.isEmpty()) {
            // R-AID-7：没选卡就不该走到这里（模块侧已拦），留一道防线
            EventLog.debug("NFC_NO_CARD", "未选择触发卡，忽略本次刷卡")
            return
        }
        if (ConfigStore.nfcMode.equals("M2", ignoreCase = true)) {
            NfcM2Runner.onSwipe(UnlockEvent("nfc", ts))
            return
        }
        // 2026-12-08 与 `onUnlockCommand` 同口径：刷卡开的窗也带固定唤醒节拍
        WindowManager.onUnlock(UnlockEvent("nfc", ts), BridgeContract.WAKE_CADENCE_PERIOD_MS)
    }
}

/**
 * 窗口管理（`15` §3.2 ③ / §4.1 ③ / §13.4 Q4）。
 *
 * 内存态（B4 纯内存，进程被杀即清零；不落盘）：
 * windowStartTs / windowDeadlineTs / alreadySent / lastLf / staleStreak /
 * awakeCountThisWindow / framesThisWindow。**刷新窗口只更新 deadline，其余不变**（防绕过 G-7）。
 */
object WindowManager {

    @Volatile private var windowDeadlineTs = 0L
    /** 本窗开始时刻（唤醒节奏以此为起点，避免「开窗第一帧就唤醒」）。 */
    @Volatile var windowStartTs = 0L
        private set
    @Volatile var alreadySent = false
        private set
    @Volatile var lastLf: Int? = null
        private set
    @Volatile var staleStreak = 0
        private set
    /** 本窗已发出几次唤醒（上限 [BridgeContract.AWAKE_MAX_PER_WINDOW]）。 */
    @Volatile var awakeCountThisWindow = 0
        private set

    /**
     * 本窗的**唤醒节拍**（ms，0 = 不打节拍）。
     *
     * 只有「BLE 解锁」开的窗才带节拍（`docs/67` 段三：命令已下发、车正在产数，
     * 每 5 s 补一发把产数窗口接上；发数上限按窗口长度动态算，见 [wakeCadenceMaxIdx]）。
     * App 内解锁 / 三击 / NFC 刷卡开的窗**不带** ——
     * 那些来源没有"刚发过车控命令"这个前提，打唤醒纯耗电。
     */
    @Volatile var wakeCadenceMs = 0L
        private set
    /** 本窗累计：收到几帧、其中门值可用几帧、门值超龄几帧（关窗时一行汇总）。 */
    @Volatile var framesThisWindow = 0
        private set
    @Volatile var freshDoorFrames = 0
        private set
    /**
     * `framesThisWindow` 里**门值不可用**（超龄）的那部分。
     *
     * 2026-12-09（5.1.16）口径修正：它**只**统计「收到了一帧车况、但门值超龄」。
     * 以前 `time=0` 空壳帧、`age>1天` 的坏帧、`NoData`、`Rejected` 也走同一个
     * `onStaleFrame()` 自增（`docs/98` D / `docs/103` ②），于是关窗汇总会出现
     * 「共读 12 次：门值可用 2、超龄 14」这种自相矛盾的数（2+14≠12）。那些"没收到帧"
     * 的 tick 现在走 [onUnusableTick]，单独记为 [noFrameTicks]。
     */
    @Volatile var staleDoorFrames = 0
        private set
    /** 本窗「没拿到可用车况」的 tick 数：空壳帧 / 坏时间戳 / 无数据 / 云端拒绝。 */
    @Volatile var noFrameTicks = 0
        private set

    // ---- 帧内容指纹（2026-12-05 11:13 排查用，只影响日志）----
    //
    // 【要回答的问题】11:13 那窗 60 s 拿到 19 帧新鲜门值，全是 `门=0`，人却站在车边
    //   （rssi -47）。到底是「门确实没开」还是「云端在发一份冻结快照，只是 time 和锁位
    //   跟着走」？光看单帧的数字分不出来。
    //
    // 【判据】同一个窗口内：
    //   · 不同 `time` 数 ≫ 内容变体数，且最长连续同内容很长 ⇒ 时间在走、内容不动
    //     ⇒ 云端给的是冻结快照，`leftFrontDoor` 不可信（第三方 3.20.38 同一口径）。
    //   · 内容变体数与时间数同量级 ⇒ 每帧都是真新数据，`门=0` 就是「门真的没开」。
    // 指纹只取参与判定的字段，避免 105 字段里无关项（电量小数、里程）造成假变体。
    private val seenTimes = HashSet<Long>()
    private val seenFps = HashSet<String>()
    private var lastFp: String? = null
    private var fpStreak = 0
    private var fpMaxStreak = 0
    // 快照时间线（按到达顺序，最多留 64 条）+ 相邻两份快照之间的最大空档。
    // 用途：门开只持续几秒~十几秒，若落在「两份快照之间」必然漏；这一行能直接量出盲区多大。
    private val snapTimes = ArrayList<Long>()
    private var snapMaxGapMs = 0L

    /** 记一帧的内容指纹（只在时间戳可信的帧上调用）。 */
    fun observeFrame(timeSec: Long, fp: String) {
        if (seenTimes.add(timeSec)) {
            val prev = snapTimes.lastOrNull()
            if (prev != null) {
                val gap = (timeSec - prev) * 1000L
                if (gap > snapMaxGapMs) snapMaxGapMs = gap
            }
            if (snapTimes.size < 64) snapTimes.add(timeSec)
        }
        seenFps.add(fp)
        if (fp == lastFp) {
            fpStreak++
            if (fpStreak > fpMaxStreak) fpMaxStreak = fpStreak
        } else {
            fpStreak = 0
            lastFp = fp
        }
    }

    /** 当前连续同内容帧数（STATUS 行用）。 */
    val fpRepeatNow: Int get() = fpStreak

    private fun resetFp() {
        seenTimes.clear()
        seenFps.clear()
        lastFp = null
        fpStreak = 0
        fpMaxStreak = 0
        snapTimes.clear()
        snapMaxGapMs = 0L
    }

    /**
     * 最近一次「拿到新鲜门值」的时刻（窗口级，跨 tick 累计）。
     *
     * 【为什么要它（2026-12-05 A 的配套）】取帧改成「一次触发 + 同 serial 轮询」后，
     * 云端会先回几秒 `code=29 暂无车况数据`（车机还没推上来）。这段时间**不能算陈旧**，
     * 否则旧的「连续 5 次陈旧就关窗」会在 5~6 s 把 60 s 窗口提前关掉 —— 那正是
     * 12-05 09:38「上电未确认」的直接成因。
     *
     * 不能用"距本次触发多久"代替：会话每 10 s 重新触发一次，宽限会被无限刷新，
     * 陈旧计数永远启动不了。所以这里记的是**窗口内最后一次真正新鲜的时刻**。
     */
    @Volatile private var lastFreshAt = System.currentTimeMillis()
    val lastFreshAtMs: Long get() = lastFreshAt

    /**
     * 本窗触发来源（`app` / `nfc` / `triple`）。
     * 以前只在 `onUnlockCommand` 里临时用来写日志、没有留存；「解锁未锁车提醒」要按来源
     * 决定发不发（用户拍板只做三击），所以在开窗时记下来（docs/45 §3）。
     */
    @Volatile private var windowSource: String = ""
    /** 最近一次新鲜帧里的左前门锁值（2=已锁 / 1=未锁），与它所属帧的时间戳。 */
    @Volatile private var lastLockFl: Int? = null
    @Volatile private var lastLockTs: Long = 0L

    /**
     * **本窗内是否见过「未锁」（锁=1）**。
     *
     * 只服务于关窗时的一条判断：`UNLOCK_NO_EFFECT`（"解锁很可能未被车端执行"）原本只看
     * 「关窗那一刻锁=2」，但车在解锁后**会自动回锁**（2026-11-29 实车：11:43:31 解锁成功、
     * 11:47:27 车自己回锁 4 min 后），于是"解锁明明生效了"被误报成"未执行"。
     *
     * 锁值只有两种：2=已锁 / 1=未锁。本窗内出现过 1 ⇒ 那次解锁一定执行过，
     * 结束时看到 2 只能说明车又锁上了，不能说明解锁失败。所以它是「误报抑制」，不是新判据：
     * 没见过 1 时行为与原来完全一致。
     */
    @Volatile private var sawUnlockedInWindow = false

    /**
     * 开窗。
     *
     * @param wakeCadenceMs 开窗期唤醒节拍周期（0 = 不带节拍）。**2026-12-08 起四条链
     *   （App / NFC / 三击 / BLE）一律传 {@link BridgeContract#WAKE_CADENCE_PERIOD_MS}**：
     *   它们在本阶段是同一件事（已解锁、开窗等 `leftFrontDoor`），旧口径「只有 BLE 带节拍」
     *   已作废 —— 不带节拍时只剩 `maybeAwake` 被动兜底，门值整窗错过是实测问题。
     *   保留 0 默认值只为探针/未来"确实不该唤醒"的窗口留口子。
     */
    fun onUnlock(
        event: com.bydhooker.autostart.model.UnlockEvent,
        wakeCadenceMs: Long = 0L,
    ) {
        val now = event.ts
        if (isWindowOpen(now)) {
            // Q4 裁定：同窗重复解锁 → 刷新截止时间；**不是新窗口**——
            // alreadySent / lastLf / staleStreak / awakeCount 不重置
            windowDeadlineTs = now + ConfigStore.windowSeconds * 1000L
            // 顺延时把节拍补上：同一窗先由 App 解锁开（无节拍），又被 BLE 解锁顺延，
            // 这时命令确实发过了，该按 BLE 的规则补唤醒。
            if (wakeCadenceMs > 0L && this.wakeCadenceMs <= 0L) {
                this.wakeCadenceMs = wakeCadenceMs
            }
            EventLog.info(
                "WINDOW_REFRESH",
                "再次解锁或刷卡，等待窗口顺延 ${ConfigStore.windowSeconds} 秒（不是新窗口、不会重复下发）",
            )
            IslandReporter.report(
                IslandEvent.TYPE_REFRESH, now, windowDeadlineTs, event.source, 0L,
            )
            // 自愈：若开窗那一下 `StatusPoller.start()` 因数据源未注入而失败，
            // 顺延时补一次（start 本身幂等，已有在跑的 future 不会重复起线程）。
            // 否则会出现「窗口开着、一帧车况都不拉」，用户再击一次也救不回来。
            StatusPoller.start()
            return
        }
        // 新窗口
        windowDeadlineTs = now + ConfigStore.windowSeconds * 1000L
        windowStartTs = now
        alreadySent = false
        lastLf = null
        staleStreak = 0
        awakeCountThisWindow = 0
        framesThisWindow = 0
        freshDoorFrames = 0
        staleDoorFrames = 0
        noFrameTicks = 0
        resetFp()
        // 宽限期从开窗起算：刚开窗的前 10 s 拿到「暂无数据」不算陈旧（见 lastFreshAt 注释）
        lastFreshAt = now
        windowSource = event.source
        this.wakeCadenceMs = wakeCadenceMs
        lastLockFl = null
        lastLockTs = 0L
        sawUnlockedInWindow = false
        EventLog.info("WINDOW_OPEN", "开始 ${ConfigStore.windowSeconds} 秒等待，寻找开门动作")
        IslandReporter.report(
            IslandEvent.TYPE_OPEN, now, windowDeadlineTs, event.source, 0L,
        )

        StatusPoller.start()
    }

    fun isWindowOpen(now: Long = System.currentTimeMillis()): Boolean =
        windowDeadlineTs > now

    /** 本窗跨度（秒）= 截止 − 起点；含 Q4 顺延。仅供日志与节拍上限推导。 */
    val windowSpanSec: Long
        get() = if (windowStartTs <= 0L || windowDeadlineTs <= windowStartTs) 0L
        else (windowDeadlineTs - windowStartTs) / 1000L

    /**
     * 本窗开窗期唤醒的**发数上限**——按实际窗口长度动态算（`docs/67` D7/D8）。
     *
     * 【为什么不再用固定 6/12】固定值是按 60 s 默认窗口算出来的；用户可把窗口调到 10~180 s，
     * 固定值在 180 s 时只覆盖到命令后 60 s，后半段等于没有节拍（`docs/71` §7.1 记过这个缺陷）。
     * 现在按 `windowDeadlineTs - windowStartTs` 算：窗口多长就发多少发，短窗自然少发。
     *
     * 【Q4 顺延的影响】同窗重复解锁只刷新 `windowDeadlineTs`，于是上限随之后移——
     * 这是有意的：窗口被拉长了，采样空档也变长，节拍该跟到底。
     *
     * @param periodMs 节拍周期（[wakeCadenceMs]，0 = 不打节拍 ⇒ 返 0）
     * @param firstMs  第一发的起点（命令后多少 ms）
     * @return 发数上限；窗口未开或无节拍时返 0
     */
    fun wakeCadenceMaxIdx(periodMs: Long, firstMs: Long): Int {
        if (periodMs <= 0L) return 0
        if (windowStartTs <= 0L || windowDeadlineTs <= windowStartTs) return 0
        val span = windowDeadlineTs - windowStartTs
        if (span <= firstMs) return 1
        return ((span - firstMs) / periodMs).toInt() + 1
    }

    /**
     * 窗口剩余毫秒（关窗时返回 0）。
     *
     * 供 M1 轮询给「取一帧车况」设预算：单帧最坏 3 次 HTTP，旧实现下单帧可达 39 s，
     * 若不限预算，一次卡顿就能把整个窗口（默认 60 s）拖掉大半。
     */
    fun remainingMs(now: Long = System.currentTimeMillis()): Long =
        (windowDeadlineTs - now).coerceAtLeast(0L)

    /**
     * 窗口关闭（超时/复核结束）：状态清零 + 释放窗口期线程池（零常驻）。
     *
     * 【2026-12-05 10:15 起不再有「数据持续陈旧」这一种】陈旧只影响"门值能不能用"，
     * 不能替用户决定"这窗结束了"—— 两次实车都是窗口刚开 12 s 就被陈旧关掉，
     * 而人其实正站在车边、门马上就要拉开。
     *
     * 架构 C 第三期：原 `WindowWakeLock.release` / `HostWindowKeeper.close` 已随
     * 整套 B 架构保活删除。窗口现在只靠进程内定时器跑，执行者本身就在触发现场。
     */
    fun closeWindow(reason: String) {
        // 必须在重置前读：已下发时岛由 VERIFY_OK / VERIFY_PENDING 终态收尾，
        // 若这里再发 CLOSE，会把刚切到 S2 的勾动画立刻 cancel（docs/37 §8.10）。
        val sent = alreadySent
        // 未锁车提醒的三个判据也只能在重置前取（docs/45 §3）
        val src = windowSource
        val lockFl = lastLockFl
        val lockTs = lastLockTs
        // UNLOCK_NO_EFFECT 的误报抑制依据（见 sawUnlockedInWindow 注释）
        val sawUnlocked = sawUnlockedInWindow
        // 关窗汇总（2026-12-05）：只在这一刻读一次，随后清零
        val frames = framesThisWindow
        val freshN = freshDoorFrames
        val staleN = staleDoorFrames
        val noFrameN = noFrameTicks
        val silentMs = (System.currentTimeMillis() - lastFreshAt).coerceAtLeast(0L)
        // 内容指纹（须在 resetFp 之前读）
        val timeVariants = seenTimes.size
        val contentVariants = seenFps.size
        val maxRepeat = fpMaxStreak
        val maxGapMs = snapMaxGapMs
        // 末 12 份快照的时间点（HH:mm:ss）：直观看出"多久才来一份新快照"
        val timeline = if (snapTimes.size <= 12) snapTimes
        else snapTimes.subList(snapTimes.size - 12, snapTimes.size)
        val tl = timeline.joinToString(" ") {
            java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(it * 1000L))
        }
        windowDeadlineTs = 0L
        windowStartTs = 0L
        alreadySent = false
        lastLf = null
        staleStreak = 0
        awakeCountThisWindow = 0
        framesThisWindow = 0
        freshDoorFrames = 0
        staleDoorFrames = 0
        noFrameTicks = 0
        resetFp()
        windowSource = ""
        this.wakeCadenceMs = 0L
        lastLockFl = null
        lastLockTs = 0L
        sawUnlockedInWindow = false
        StatusPoller.stop()
        // 15 §3.4：线程池只在窗口期存在。用优雅关池（不打断在途复核）
        NetExecutor.shutdown()
        EventLog.info("WINDOW_CLOSE", reason)
        // 取帧质量汇总：一眼分清「车没上报」「取帧有问题」「门确实没开」
        // （2026-12-05 10:15：窗口 12 s 就被判"数据持续陈旧"关掉，日志里没有任何
        //  一帧可用门值 —— 事后只能靠逐行数日志，太费劲）
        if (frames > 0) {
            EventLog.info(
                "WINDOW_STATS",
                // 「次数」不是「份数」：TTL=2 s 后每个串号会被 tick 读到两次（第二次是
                // 1.5 s 节流内的同快照回放），所以后面才要单列「不同时间戳/内容变体」。
                "本窗共收到车况 $frames 份（含同快照回放）：门值可用 $freshN 份、门值超龄 $staleN 份" +
                    "（合计 $frames 份）；另有 $noFrameN 个 tick 没拿到车况（空壳/坏时间戳/无数据/被拒）；" +
                    "最后一次可用门值 ${silentMs / 1000}s 前；" +
                    "不同时间戳 $timeVariants 个、内容变体 $contentVariants 种、" +
                    "最长连续同内容 $maxRepeat 帧；快照最大空档 ${maxGapMs / 1000}s" +
                    // 一眼可读的结论：时间在走但内容不动 ⇒ 云端发的是冻结快照
                    if (timeVariants >= 5 && contentVariants <= 2)
                        "｜⚠时间在走、内容不动 = 云端冻结快照，门值不可信"
                    else "",
            )
            // 快照时间线：门开只持续几秒，落在两份快照之间就必然漏（2026-12-05 11:13 实测
            // 58 s 只有 6 份快照、空档最大 20 s —— 加密轮询没用，同一份快照会被看 8 遍）
            if (timeVariants >= 2) {
                EventLog.info("WINDOW_SNAPS", "快照时间点（末 12 份）：$tl")
            }
        } else {
            EventLog.info("WINDOW_STATS", "本窗一帧车况都没取到（取帧侧问题或车端全程沉默；"
                + "没拿到车况的 tick $noFrameN 个）")
        }
        // 2026-11-25 实车：BLE 触发的那次解锁「云端受理但车端没执行」，
        // 窗口 10 s 内当然等不到开门，日志里只有一句 GATE_SKIP「门未开」，
        // 从现象看不出根因（会误以为是门没开）。这里把"车还锁着"单独说出来。
        //
        // 2026-11-29 实车补一条否定条件：车会**自动回锁**。当天 11:43:31 解锁成功、
        // 锁=1 持续近 4 min，11:47:27 车自己回锁；11:47:50 关窗时锁=2 ⇒ 报
        // 「解锁很可能未被车端执行」，与事实相反。所以本窗内见过锁=1 时不报，
        // 只留一条 DEBUG 说明"看到过、不是没生效"，否则下次排查会以为漏了日志。
        if (!sent && reason == "超时" && lockFl == 2) {
            if (sawUnlocked) {
                EventLog.debug(
                    "UNLOCK_NO_EFFECT",
                    "关窗时车为锁定态，但本窗内出现过锁=1（解锁已执行，之后车自动回锁）→ 不判失败",
                )
            } else {
                EventLog.warn(
                    "UNLOCK_NO_EFFECT",
                    "窗口超时时车仍为锁定态：上一条解锁很可能未被车端执行（云端受理≠执行，冷车唤醒慢时常见）",
                )
            }
        }
        if (!sent) {
            // 未下发就关窗（窗口超时 / 数据陈旧 / 未开门）：切 S3「上电未确认」，
            // 短展示后退出。用户定稿 S3 要覆盖 SEND_FAIL / VERIFY_PENDING / 窗口未命中。
            IslandReporter.report(
                IslandEvent.TYPE_FAIL, System.currentTimeMillis(), 0L, "", 0L,
            )
        }
        maybeWarnUnlocked(sent = sent, reason = reason, src = src, lockFl = lockFl, lockTs = lockTs)
    }

    /**
     * 解锁未锁车提醒（`docs/45`，2026-11-25 用户拍板口径）。
     *
     * 五个条件全中才发，一个不中就不发 —— 宁可漏报也不要误报噪音：
     * ① `!sent`：全程未下发（未开门 ⇒ 未上电）；
     * ② `reason == "超时"`：自然到期才算；「数据持续陈旧」说明锁值也不可信，
     *    「复核完成」已上电；
     * ③ `src == "triple"`：本期只做三击电源键（App 解锁/NFC 刷卡时人就在车边）；
     * ④ `lockFl == 1`：左前门锁未锁（2=已锁，rt-result-1 实测；1 由 M2 的 2→1 边沿反推）；
     * ⑤ 锁值新鲜：`now - lockTs <= FRAME_DOOR_MAX_AGE_SEC`（G-5「未知/陈旧值不触发」）。
     *
     * 展示链失败绝不影响业务：`IslandReporter.report` 内部已全吞异常 + 子线程。
     */
    private fun maybeWarnUnlocked(sent: Boolean, reason: String, src: String, lockFl: Int?, lockTs: Long) {
        try {
            if (sent || reason != "超时" || src != "triple") return
            if (lockFl != 1) return
            val ageLimitMs = BridgeContract.FRAME_DOOR_MAX_AGE_SEC.toLong() * 1000L
            val now = System.currentTimeMillis()
            if (lockTs <= 0L || now - lockTs > ageLimitMs) {
                EventLog.debug(
                    "UNLOCK_WARN", "跳过：锁值不新鲜（age=${(now - lockTs) / 1000}s，上限=${ageLimitMs / 1000}s）",
                )
                return
            }
            EventLog.info(
                "UNLOCK_WARN", "三击解锁后 ${ConfigStore.windowSeconds}s 未开门且车未锁，发提醒",
            )
            IslandReporter.report(
                IslandEvent.TYPE_UNLOCKED_WARN, now, 0L, src, 0L,
            )
        } catch (_: Throwable) {
            // 提醒是附加功能，任何异常都不允许波及业务
        }
    }

    /** Gate 下发成功后置位（G-7；由执行器在 T05 接入时调用）。 */
    fun markSent() {
        alreadySent = true
    }

    fun markAwakeCalled() {
        awakeCountThisWindow++
    }

    fun onLfObserved(lf: Int) {
        lastLf = lf
    }

    /**
     * 新鲜帧里的左前门锁值（`docs/45`）。
     *
     * 只在**新鲜帧**调用（陈旧帧整帧丢弃，锁值同样不可信，与 `lastLf` 同一口径）。
     * `fl == null`（字段缺失）时**保留上一次的值但不刷新时间戳** —— 让它自然变陈旧，
     * 由 `maybeWarnUnlocked` 的新鲜度检查挡掉，而不是当成 0 去误判。
     */
    fun onLockObserved(fl: Int?, ts: Long) {
        if (fl == null) return
        lastLockFl = fl
        lastLockTs = ts
        // 锁=1（未锁）出现过一次就够：解锁已执行，之后车回锁也不能推翻这个事实
        if (fl == 1) sawUnlockedInWindow = true
    }

    /** 收到一帧车况、但**门值超龄不可用**（`freshN + staleN == frames` 由它保证）。 */
    fun onStaleFrame() {
        staleStreak++
        staleDoorFrames++
    }

    /**
     * 这个 tick **没拿到可用车况**：`time=0` 空壳 / `age>1天` 坏时间戳 / `NoData` / `Rejected`。
     *
     * 2026-12-09（5.1.16）从 [onStaleFrame] 拆出来：这些 tick 根本没有帧进 [framesThisWindow]，
     * 却一直往 [staleDoorFrames] 里加，于是关窗汇总会出现「共读 12 次：可用 2、超龄 14」
     * 这种 2+14≠12 的矛盾数（`docs/98` D、`docs/103` ②）。`staleStreak` 照旧自增 ——
     * 它管的是 `age>1天` 那条 WARN 的限流，语义不变。
     */
    fun onUnusableTick() {
        staleStreak++
        noFrameTicks++
    }

    fun onFreshFrame() {
        staleStreak = 0
        lastFreshAt = System.currentTimeMillis()
        freshDoorFrames++
    }

    /** 每收到一帧有效时间戳的车况就计一次（关窗汇总用）。 */
    fun onFrameSeen() {
        framesThisWindow++
    }
}

