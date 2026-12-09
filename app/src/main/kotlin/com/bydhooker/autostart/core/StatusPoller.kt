package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.model.Credential
import com.bydhooker.autostart.model.FetchOutcome
import com.bydhooker.autostart.model.StatusFrame
import java.util.concurrent.ScheduledFuture

/**
 * 车况轮询（`15` §4.1 ④ / §5 G-2..G-5d）。
 *
 * 数据来源：[StatusSource]（watch 通道 `vehicleRealTimeRequest/Result`；
 * 网络构造在 WatchRequest，T03 随 NetExecutor 集成注入——接口先行使状态机
 * 可独立单测）。
 *
 * 流程（每个 tick）：
 * 1. 取帧（[StatusSource.poll]，**一次触发 + 同 serial 轮询**；2026-12-05 A）
 * 2. 按结论分流（2026-12-05 B）：
 *    · [FetchOutcome.NoData] —— 云端已受理、车机还没把数据推上来。**不是失败**：
 *      宽限期（[BridgeContract.RT_READY_WAIT_MS]）内不判陈旧，只在触发满
 *      [BridgeContract.RT_AWAKE_AFTER_MS] 时唤醒车端一次；
 *    · [FetchOutcome.Rejected] —— 云端明确拒绝（224/2），本 tick 停手、计陈旧；
 *    · [FetchOutcome.Failed] —— 网络/HTTP/解密真故障，不判陈旧（G-9：单次失败不重试）；
 *    · [FetchOutcome.Frame] —— 进来判定。
 * 3. **帧龄按字段判**（2026-12-05 取帧/用帧分离，取代 G-3 的「整帧丢弃」）：
 *    · `timeSec<=0` 或 age>1 天 → 时间戳不可信，整帧丢弃、staleStreak++；
 *    · 门值超 `FRAME_DOOR_MAX_AGE_SEC`（固定 30 s）→ 默认降级 null（G-5 未知不触发），但**只对
 *      「首帧即开」生效**；出现 `0→1` 沿时按边沿采信（[BridgeContract.DOOR_EDGE_ON_STALE]）；
 *    · 门锁超 30 s → 不更新 lockTs；`powerGear` 超 30 s → 降级 null（不做 G-6 跳过）。
 * 4. 新鲜帧 → Gate.evaluate → HIT/SKIP（GATE_HIT 带 initial/edge 分类）
 * 5. 窗口超时 → closeWindow("超时")
 *
 * 【为什么不再整帧丢弃】车休眠时服务端只会反复给同一份旧快照（12-04 实测 16.8 分钟前的
 * 数据 + `code=29`），丢掉就等于白查一次；而慢变量在旧帧里照样可信。取帧层也
 * 不再为「不够新鲜」重试 —— 那会在 600 ms 内连发 3~8 次请求，踩服务端限流。
 *
 * 【为什么"暂无数据"不再算失败】12-05 09:38 那次「上电未确认」：窗口开了 60 s，却在
 * 12 s 时被「连续 5 次数据陈旧」关掉，而真正原因是取帧层每秒重新触发、每次都撞在
 * "车机还没推上来"的空窗里。第三方实现（`qinl-car 3.26.116`）的注释写得很直白：
 * 「云端受理了但暂时没数据 —— 继续等，不算失败」。现在照此办理。
 *
 * 【★ 2026-12-05 10:15 再翻一次：**不再因陈旧关窗**】同样的 60 s 窗，10:15:55 开、
 * 10:16:07 就被「数据持续陈旧」关掉（12 s），而那一整段 `time` 冻在 09:51:18、
 * `doorLockFL` 却从 2 变成 1（记录在刷新）。用户 10:16 就站在车边（rssi -43）。
 * 结论：陈旧只说明「门值现在不可用」，不说明「这窗没戏」—— 关窗权只留给
 * 超时、命中、云端明确拒绝；陈旧只驱动唤醒节奏。`staleStreak` 不再有阈值语义。
 */
object StatusPoller {

    /** 网络数据源（实现见 WatchRequest；T03 骨架注入）。 */
    interface StatusSource {
        /**
         * 同步取一次车况；失败返回 null（调用线程 = NetExecutor）。
         *
         * @param budgetMs 本次取帧的时间预算（毫秒）；0 = 不设限。
         *   窗口执行器应传「窗口剩余时间」，避免一帧耗光整个窗口
         *   （单帧最坏 3 次 HTTP，旧实现下可达 39 s，而 NFC-M2 窗口只有 15 s）。
         */
        fun fetch(cred: Credential?, budgetMs: Long = 0L): StatusFrame?

        /**
         * 同一次取帧，但带「为什么没有」（M1 窗口用；默认实现退化为 [fetch]）。
         *
         * @param allowTrigger 是否允许换号（2026-12-09 / F2）。周期制里只有「开新一轮的那个
         *   tick」传 true，其余 tick 一律 false = 只读不催（见 `StatusPoller.tick`）。
         */
        fun poll(
            cred: Credential?,
            budgetMs: Long = 0L,
            allowTrigger: Boolean = true,
        ): FetchOutcome =
            fetch(cred, budgetMs)?.let { FetchOutcome.Frame(it) } ?: FetchOutcome.Failed("unknown")

        /**
         * 本进程最近一次**成功触发**（`vehicleRealTimeRequest` 拿到新号）的时刻（ms）；0 = 无会话。
         *
         * 2026-12-09（5.1.11 / F3）：两轮间隔从这里起算，不再用「本轮起点」——
         * 起点记在唤醒之前、触发发生在唤醒之后，差一个唤醒 HTTP，会被换号地板挡回。
         */
        fun lastTriggerAtMs(): Long = 0L

        /** remoteAwakeRequest（G-4/A7）。默认 = 无此能力。 */
        fun awake(cred: Credential?): Boolean = false

        /** 关窗时清取帧会话（无状态实现可不覆写）。 */
        fun reset() {}
    }

    @Volatile var source: StatusSource? = null

    @Volatile private var future: ScheduledFuture<*>? = null

    /**
     * 轮询链是否在跑（2026-12-09，5.1.13）。
     *
     * 自排程下 `future` 每个 tick 都会换成新的一次性任务，中间存在「已完成」的空窗 ⇒
     * 不能再拿 `future?.isDone == false` 判重（否则 `WindowManager.onUnlock` 的顺延自愈
     * 会开出第二条链）。
     */
    @Volatile private var running = false

    /**
     * 低于这个剩余预算就不再取帧，直接收窗。
     *
     * 【为什么要有（2026-11-29 实车日志）】原实现 `budget = min(剩余, 12 s)`，
     * 窗口只剩 1 s 时照样发请求 —— `fetchFreshStatus` 里一次 rtRequest + 一次 rtResult
     * 的最短连接/读取超时是 600/900 ms，预算 1 s 等于**注定超时**，于是每次关窗前都多一条
     * `NET_TIMEOUT 网络超时，本次不下发`。它没有任何信息量（窗口本来就要关了），
     * 却和真正的网络故障混在同一个标签里，排查时非常误导。
     *
     * 取 2 s：刚好容下一次「request + result」往返（各按最短超时计 0.6/0.9 s）加启动余量；
     * 再短就不可能在本 tick 内拿到可用帧。窗口收尾这 2 s 即使真命中门开，下发 start
     * 也来不及，丢掉不损失业务。
     */
    private const val MIN_FETCH_BUDGET_MS = 2_000L

    /** 上次真正发唤醒请求的时间（全局地板 [BridgeContract.AWAKE_MIN_GAP_MS]）。 */
    @Volatile private var lastAwakeAt = 0L
    /** 只为「被地板挡下」的日志去重（按 lastAwakeAt 记，一个地板窗口只记一条）。 */
    @Volatile private var awakeSkipLoggedAt = 0L

    // 【2026-12-08 5.1.5】这里原本是 `cadenceIdx` + `maybeCadenceAwake()`
    // （命令后 +3 s 起、每 5 s 一发的固定节拍）。用户要求改为「每一次取帧前先打一发唤醒」
    // ⇒ 节拍器整体删除，理由与实测证据见 `tick()` 里的注释与 `docs/88`。
    // `WindowManager.wakeCadenceMs` / `wakeCadenceMaxIdx()` 仍保留（`maybeAwake` 用它判
    // "本窗走节拍、不走自愈"，虽然节拍已不存在，但保留该判断可让 maybeAwake 继续不介入）。

    /**
     * 本轮（周期）的起始时刻；`0` = 本轮已结束 / 尚未开始。
     *
     * 【2026-12-08 5.1.6 周期制】一轮 = 换号 + 唤醒 → 只读不催 → 拿到有效车况或满 10 s。
     * 见 [tick] 里的口径说明。
     */
    @Volatile private var cycleStartAt = 0L

    /** 本窗第几轮（只进日志，便于按轮复盘）。 */
    @Volatile private var cycleNo = 0

    /** 「旧帧不能结束本轮」这条日志的去重锚（按帧 time，避免每 tick 刷一条）。 */
    @Volatile private var headSkipLoggedTime = 0L

    /**
     * 「这一轮拿到有效车况了吗」（2026-12-08 用户口径；2026-12-09 加时间下限）。
     *
     * 判据 = `time>0` **且** 门/锁值不是 `null` **且** `time ≥ 窗口开启 −
     * [BridgeContract.ROUND_FRAME_SKEW_SEC]`。
     *
     * 【第三条为什么必须有（F1，5.1.11）】窗口刚开时车还在深睡，云端手里只有睡着前的旧快照，
     * 而它字段齐全（门=0、锁=2）⇒ 按前两条就算「有效」⇒ 本轮当场结束。2026-12-09 07:24 实测：
     * 窗口 +0.4 s 读到 `age=1146 s` 的旧帧，本轮 0.4 s 收工，接下来 3 s 空转 + 到期再换一次号，
     * 把第一发唤醒刚启动的采样作废 —— 窗口头白烧 3~4 s，采样密度掉到 5 s/份。
     *
     * 加下限后旧帧不成立 ⇒ 本轮不结束 ⇒ 同一个 serial 连读到「本窗产出的」那份采样。
     * ⚠ 这条只管「本轮何时结束」，**不参与 Gate**：超龄帧的 `0→1` 边沿照旧采信。
     */
    private fun isUsableFrame(f: StatusFrame): Boolean {
        if (f.timeSec <= 0L || f.leftFrontDoor == null || f.doorLockFL == null) return false
        val floorSec = WindowManager.windowStartTs / 1000 -
            BridgeContract.ROUND_FRAME_SKEW_SEC
        return f.timeSec >= floorSec
    }

    @Synchronized
    fun start() {
        // ★ 5.1.13：改用 `running` 判重，不再看「future 是否完成」。
        // 自排程下 `future` 每个 tick 都换成新的一次性任务，中间存在「已完成」的空窗，
        // 拿它判重会让 `WindowManager.onUnlock` 的顺延自愈再开**第二条链**。
        if (running) return
        if (source == null) {
            EventLog.error("POLL", "StatusSource 未注入（WatchRequest 未就绪）")
            return
        }
        // tick = 轮内读节拍，**固定 1 s**（2026-12-08 5.1.10）。
        //
        // 以前这里读 `ConfigStore.pollIntervalMs`（当时语义 = tick）。现在那个值改指
        // 「两轮最小间隔」（滑块 2.5/3.5/4.5 s），若继续拿它当 tick，轮内就只剩 1 次读 ——
        // 而车端「唤醒 → 新帧」实测要 2 000 ms（`docs/90` §8），等于每轮必然撞 10 s 上限。
        // 1 s 同时是 `vehicleRealTimeResult` 的服务端节流下限（[BridgeContract.RT_POLL_GAP_MS]）。
        //
        // ★ 5.1.13：改**自排程**（`scheduleOnce` + 按起点对齐），不再用
        // `scheduleWithFixedDelay` —— 后者的 1 s 从「上一次跑完」算起，加上每次取帧
        // 0.5~2 s，真实周期漂到 1.78 s，把「轮间隔」的地板量化成 4 s（`docs/96`）。
        cycleStartAt = 0L
        cycleNo = 0
        headSkipLoggedTime = 0L
        running = true
        scheduleNext(0L)
        EventLog.debug(
            "POLL",
            "轮询启动：tick=${BridgeContract.RT_POLL_GAP_MS}ms（自排程、按起点对齐），"
                + "每轮间隔=${ConfigStore.pollCycleMinMs}ms"
                + "（周期制：每轮换号+唤醒一次，"
                + "满 ${BridgeContract.POLL_CYCLE_MAX_MS / 1000}s 或拿到有效车况即开下一轮）",
        )
    }

    @Synchronized
    fun stop() {
        running = false
        try {
            future?.cancel(false)
        } catch (_: Throwable) {
        } finally {
            future = null
            // 周期状态随窗口一起清零：下一个窗口必须从「第 1 轮」重新开始
            cycleStartAt = 0L
            cycleNo = 0
            headSkipLoggedTime = 0L
        }
        // 关窗即清取帧会话：下一个窗口必须从新触发开始，不能复用上一个窗口的结论
        try {
            source?.reset()
        } catch (_: Throwable) {
        }
    }

    /**
     * 排下一次 tick（2026-12-09，5.1.13）。
     *
     * `tick()` 末尾用 `delay = max(0, 起点 + 1000 − 现在)` 调它 —— 取帧耗时只吃掉自己那一格，
     * 不再像 `scheduleWithFixedDelay` 那样「等跑完再等 1 s」（实测漂到 1.78 s/次，`docs/96`）。
     *
     * `@Synchronized` 与 [stop] 同一把锁：关窗那一刻若正巧在排下一格，
     * 「检查 running → 排程」会被串行化，不会排出「窗口已关还在跑」的孤儿 tick。
     */
    @Synchronized
    private fun scheduleNext(delayMs: Long) {
        if (!running) return
        val f = NetExecutor.scheduleOnce({ tick() }, delayMs)
        future = f
        if (f == null) {
            // 线程池已关（关窗竞态）：停掉链，避免「窗口已关还在跑」
            running = false
            EventLog.debug("POLL", "排下一次 tick 失败（线程池已关），轮询链终止")
        }
    }

    private fun tick() {
        val tickStart = System.currentTimeMillis()
        try {
            tickBody(tickStart)
        } catch (t: Throwable) {
            EventLog.warn("POLL_ERR", "轮询内部异常：${t.javaClass.simpleName}")
        } finally {
            // 对齐 1 s 网格：本 tick 的取帧耗时只影响它自己那一格
            if (running) {
                scheduleNext(
                    tickStart + BridgeContract.RT_POLL_GAP_MS - System.currentTimeMillis(),
                )
            }
        }
    }

    /** 单个 tick 的主体（原 `tick()` 的整段逻辑，口径一字未改）。 */
    private fun tickBody(now: Long) {
        run {
            if (!WindowManager.isWindowOpen(now)) {
                // 60 s 窗口到期：走统一关窗（清内存态 + 释放线程池 + WINDOW_CLOSE 日志）
                WindowManager.closeWindow("超时")
                return
            }
            val cred = CredentialVault.current()
            if (cred == null) {
                // 没有凭据时取帧必然失败，原来会每秒打一条 NET_TIMEOUT（假故障）。
                // 开窗瞬间凭据通常已就位，这里只作兜底说明。
                EventLog.debug("BRIDGE_UNAVAILABLE", "无凭据，本 tick 不取帧（先打开一次官方 App）")
                return
            }
            // 预算：本帧最多占 12 s，且不超过窗口剩余 —— 单帧最坏 3 次 HTTP，
            // 不限预算时一次卡顿就能拖掉大半个 60 s 窗口（详见 fetchFreshStatus 注释）
            val remain = WindowManager.remainingMs(now)
            if (remain < MIN_FETCH_BUDGET_MS) {
                // 收尾这 2 s 拉不出可用帧，硬拉只会打一条必然超时的 NET_TIMEOUT（见常量注释）
                WindowManager.closeWindow("超时")
                return
            }
            val budget = minOf(remain, 12_000L)
            val src = source
            if (src == null) {
                EventLog.error("POLL", "StatusSource 未注入（WatchRequest 未就绪）")
                return
            }
            // ★ 2026-12-08（5.1.6，用户口径）：改成**周期制**，不再是「每个 tick 都唤醒」。
            //
            //   一轮 = 【换新号 + 打一发唤醒】→ 之后每个 tick **只取帧、不再唤醒** →
            //          拿到一份「有效车况」或满 [BridgeContract.POLL_CYCLE_MAX_MS] ⇒ 本轮结束
            //          → 下一 tick 开新一轮。
            //
            // 【为什么】`remoteAwakeRequest` 的语义是「让车端报一次」，一次唤醒对应一份新采样
            // （实测 3~10 s，`docs/65` §7）；而 tick 是 1~2 s。5.1.5 那种「每读一次就催一次」
            // 60 s 窗要打约 30 发，绝大多数催在车端还没报完的空档上。周期制把「读」与「催」解耦：
            // 一轮只催一次，中间靠多读去接那份采样。
            //
            // 【每轮都换号】用户明确要求。新号绑定的是「这一轮唤醒之后」的采样；复用旧号只会
            // 回放唤醒前的快照 —— 17:02 与 19:50 两次 33~34 s 盲区都是这个成因
            // （`docs/81` / `docs/87`）。
            //
            // ⚠️ 【两轮之间有最小间隔】= 设置页「轮询间隔」滑块（3/4/5 s），运行时值
            // 走 `ConfigStore.pollCycleMinMs`（clamp 到 3~5 s）。
            // 没有它会出事：云端回放冻结快照时那一帧**也算**「有效车况」（`time>0`、
            // 门=0、锁=2 全部非 null）⇒ 1~2 s 就结束一轮 ⇒ 换号/唤醒打成风暴，
            // 而「换号快于车机上传窗口」正是 5.0.26 失败的成因（`docs/68`）。
            // 下限 3 s 同时保证「轮间隔 > 换号地板(2.5 s) + 唤醒耗时」。
            // （5.1.11 起 `isUsableFrame` 加了「不早于本窗」的下限，只挡住**跨窗**的旧快照；
            //   本窗内的冻结快照仍能结束本轮 —— 所以这道地板不能省。）
            //
            // 停止条件只剩两条：① 已命中并下发（马上要上电了）② 夜间未开「夜间可用」。
            //
            // ★ 2026-12-09（5.1.11 / F2）：**只有开新一轮的这个 tick 允许换号**，
            //   其余 tick 一律「只读不催」（`allowTrigger = false`）。见下面 `poll` 的调用。
            var roundStartedNow = false
            if (!WindowManager.alreadySent && !BleConfig.nightBlocked()) {
                val needNewCycle = cycleStartAt <= 0L ||
                    (now - cycleStartAt >= BridgeContract.POLL_CYCLE_MAX_MS)
                // ★ F3：地板从「上一次**成功触发**」算，不从「本轮起点」算。
                //
                // 轮起点记在唤醒**之前**，触发发生在唤醒**之后**，中间隔着 0.2~1.5 s 的
                // `remoteAwakeRequest`。用起点算的话，MIN（3 s）与换号地板（2.5 s）之间
                // 那 0.5 s 余量会被唤醒耗时吃掉 ⇒ 落点被地板挡回 ⇒ 那一轮唤醒白打、一帧没取
                // （`Failed stage=trigger`，07:24:38 那种）。
                val sinceLastTrigger = src.lastTriggerAtMs().let {
                    if (it <= 0L) Long.MAX_VALUE else now - it
                }
                if (needNewCycle && sinceLastTrigger >= ConfigStore.pollCycleMinMs) {
                    // 换号放在唤醒之前：新号必须绑「唤醒之后」的采样（docs/87 的教训）
                    src.reset()
                    cycleStartAt = now
                    roundStartedNow = true
                    cycleNo++
                    val woke = WakeGate.awake(cred, "第 $cycleNo 轮（换新号后）", force = true)
                    if (woke) WindowManager.markAwakeCalled()
                    EventLog.debug(
                        "POLL",
                        "第 $cycleNo 轮开始：已换新号 + " + (if (woke) "已唤醒" else "唤醒未发出")
                            + "，本轮到拿到有效车况或满 "
                            + "${BridgeContract.POLL_CYCLE_MAX_MS / 1000} s 为止（期间只读不催）",
                    )
                }
            }
            when (val o = src.poll(cred, budget, allowTrigger = roundStartedNow)) {
                is FetchOutcome.Frame -> {
                    onFrame(cred, o.frame, now)
                    // 拿到有效车况 ⇒ 本轮结束，下一 tick 开新一轮（换号 + 唤醒）。
                    // 「有效」= time>0 且门/锁值非 null **且不早于本窗**（F1，见 isUsableFrame）
                    if (cycleStartAt > 0L && isUsableFrame(o.frame)) {
                        cycleStartAt = 0L
                        EventLog.debug(
                            "POLL",
                            "第 $cycleNo 轮结束：已拿到有效车况（time=${o.frame.timeSec}，"
                                + "门=${o.frame.leftFrontDoor}，锁=${o.frame.doorLockFL}）"
                                + "，下一 tick 开新一轮",
                        )
                    } else if (cycleStartAt > 0L && o.frame.timeSec > 0L &&
                        o.frame.leftFrontDoor != null && o.frame.doorLockFL != null &&
                        headSkipLoggedTime != o.frame.timeSec
                    ) {
                        // F1 的观测点：字段齐全但早于本窗 ⇒ 上一窗/休眠前的快照，不能结束本轮。
                        // 去重按帧 time：同一份旧帧连读 3~4 次只记一条。
                        headSkipLoggedTime = o.frame.timeSec
                        EventLog.debug(
                            "POLL",
                            "第 $cycleNo 轮：这份快照早于本窗开启"
                                + "（time=${o.frame.timeSec} < 本窗 ${WindowManager.windowStartTs / 1000}"
                                + "−${BridgeContract.ROUND_FRAME_SKEW_SEC}s）⇒ 不结束本轮，继续连读",
                        )
                    }
                }
                is FetchOutcome.NoData -> onNoData(cred, o, now)
                is FetchOutcome.Rejected -> onRejected(o.code)
                // ★ 2026-12-08（用户要求）：`stage == "trigger"` **不是故障**，降级 DEBUG。
                //
                // 它只说明「换号被 [BridgeContract.RT_TRIGGER_MIN_GAP_MS] 地板挡回了一次」——
                // 周期制里这是**预期内**的节奏事件（尤其本轮起始之后夹着一发唤醒 HTTP，
                // 落点差几十毫秒就会踩到地板）。挂在 `NET_TIMEOUT` 的 WARN 上会和真正的
                // 网络故障混在一起，排查时极易被误读成「网络超时导致没取到车况」。
                // 真正的网络/HTTP/解密故障仍走 WARN。
                //
                // ★ 2026-12-09（F2）新增 `noTrigger`：轮间空档不许换号、手里又没号
                // （极少：TTL 到点）。同样不是故障，安静跳过。
                is FetchOutcome.Failed -> if (o.stage == "trigger") {
                    EventLog.debug(
                        "RT_SESSION",
                        "本轮换号被地板挡下（距上次触发不足 "
                            + "${BridgeContract.RT_TRIGGER_MIN_GAP_MS}ms），本 tick 不取帧",
                    )
                } else if (o.stage == "noTrigger") {
                    EventLog.debug(
                        "RT_SESSION",
                        "轮间空档：不换号且手里无可用号，本 tick 不取帧（等下一轮）",
                    )
                } else {
                    EventLog.warn(
                        "NET_TIMEOUT",
                        "取车况失败（${o.stage}），本 tick 不判定、不下发",
                    )
                }
            }
        }
    }

    /** 拿到帧：帧龄分档 → Gate → 下发/复核 → 关窗（原 tick 主体，一字未改口径）。 */
    private fun onFrame(cred: Credential?, frame: StatusFrame, now: Long) {
        val age = now / 1000 - frame.timeSec
        // ★ 2026-12-05「取帧/用帧分离」：**超龄帧照收**，新鲜度按字段判（用户拍板）。
        //
        // 为什么不再整帧丢弃：车休眠时服务端只会反复给同一份旧快照，整帧丢掉等于
        // 白查一次；而 `powerGear` 这种慢变量在旧帧里照样可信。取帧层也不再为
        // 「不够新鲜」重试（那会在 600 ms 内连发 3~8 次请求，踩服务端限流）。
        //
        // 唯一的整帧丢弃：**时间戳本身不可信** —— `timeSec<=0`（服务端没给 time，
        // rtResult 现在置 0）或 age > 1 天。这类不是旧数据，是没有时间锚点的数据。
        // ★ 2026-12-09（5.1.12）：`time=0` 的空壳帧与「时间戳异常」**拆成两条日志**。
        //
        // 空壳 = 新号刚建立、车机还在「采数 → 加密 → 上传」，没有任何字段可信，属**预期现象**
        // （周期制下每轮第一次读几乎必然命中）。旧写法把它和「时钟坏了」混在一条 WARN 里，
        // 还会打出 `age=1796784000s` 这种天文数字 —— age 是 `now − 0` 算出来的，
        // 排查时极容易被误读成时钟故障（2026-12-09 10:39 那窗每轮 1 条，共 5 条，`docs/94` §5）。
        // 复核侧早就是这个口径（`车况无时间戳（time=0，车机未上报）→ 不采信`），这里对齐。
        if (frame.timeSec <= 0L) {
            // 5.1.16：没拿到可用车况 ⇒ 记 noFrameTicks（不再混进门值超龄计数）
            WindowManager.onUnusableTick()
            EventLog.debug("STATUS", "车况无时间戳（time=0，车机未上报）→ 整帧丢弃，本 tick 不判定")
            maybeAwake(cred, "暂无车况（time=0）")
            return
        }
        if (age > BridgeContract.FRAME_GARBAGE_AGE_SEC) {
            WindowManager.onUnusableTick()
            // 限流：车沉默时这类帧每 2 s 一条，全落 WARN 会把 256 KB 日志刷满（12-04 已有先例）
            val n = WindowManager.staleStreak
            if (n <= 3 || n % 15 == 0) {
                EventLog.warn(
                    "STATUS",
                    "车况时间戳不可信（time=${frame.timeSec}，age=${age}s），整帧丢弃（第 ${n} 次）",
                )
            }
            maybeAwake(cred, "连续帧时间戳不可信")
            return
        }
        WindowManager.onFrameSeen()
        // 2026-12-05 11:13：记内容指纹（判「时间在走、内容不动」的冻结快照）
        WindowManager.observeFrame(
            frame.timeSec,
            "${frame.leftFrontDoor}/${frame.doorLockFL}/${frame.powerGear}/" +
                "${frame.vehicleState}/${frame.speedKmh}",
        )
        // 2026-12-08（5.1.10）：「数据龄上限」滑块删除，门值帧龄改为固定常量（取值仍 30 s）
        val doorLimit = BridgeContract.FRAME_DOOR_MAX_AGE_SEC.toLong()
        val doorFresh = age <= doorLimit
        val lockFresh = age <= BridgeContract.FRAME_MAX_AGE_LOCK_SEC
        val powerFresh = age <= BridgeContract.FRAME_MAX_AGE_POWER_SEC

        // 边沿判定需要「上一帧」的门值，先取旧值再更新（原实现传 null → 永远 initial）
        val prevLf = WindowManager.lastLf
        val lf = frame.leftFrontDoor
        // ★ 2026-12-05 10:15 实测后新增：超龄帧里只认「0→1 沿」。
        //
        // 那次的铁证：`time` 一直停在 09:51:18（age≈1480 s），同一段时间里
        // `doorLockFL` 却从 2 变成 1（解锁已执行）—— 记录在刷新，`time` 却不跟着走。
        // 按帧龄一律弃门值 ⇒ `leftFrontDoor` 的 0→1 永远看不到，60 s 窗等于白开。
        //
        // 边沿本身是活证据（冻结快照的字段不会自己变），所以：
        //   · 新鲜门值：照旧（含「首帧即开」）；
        //   · 超龄门值：**只**认 prev==0 && now==1 这一种，且要求同帧锁位不是「已锁」
        //     （第三方口径：解锁后锁位仍是 2 ⇒ 云端没刷新，门值不可信）。
        // 开关：`BridgeContract.DOOR_EDGE_ON_STALE`，置 false 即退回旧口径。
        val edgeOnStale = BridgeContract.DOOR_EDGE_ON_STALE && !doorFresh && lf == 1 &&
            prevLf == 0 && frame.doorLockFL != null && frame.doorLockFL != 2
        val useDoor = doorFresh || edgeOnStale

        if (doorFresh) {
            WindowManager.onFreshFrame()
        } else {
            // 门值不可用 ⇒ 仍计入陈旧计数，但**不再据此关窗**（见下）
            WindowManager.onStaleFrame()
            EventLog.debug(
                "STATUS",
                "门值超龄：age=${age}s > ${doorLimit}s（不参与门开判定，帧仍用于其他字段）",
            )
            maybeAwake(cred, "门值连续超龄（age=${age}s）")
        }
        // 门值一律记下来（时间戳可信即可）：超龄帧的「上一份是 0」是边沿判定的另一半证据。
        // G-5d 的原意是「不许把陈旧值当现状」，不是「不许记历史」。
        if (lf != null) WindowManager.onLfObserved(lf)
        // 门锁仅供「解锁未锁车提醒」使用（docs/45）：只在帧龄够新时更新
        if (lockFresh) WindowManager.onLockObserved(frame.doorLockFL, now)
        // powerGear 超龄 ⇒ 降级为 null：宁可多发一次 start，也不能拿旧快照的
        // 「已上电」把上电跳掉（那是「开门不上电」的直接原因）
        val eff = frame.copy(
            leftFrontDoor = if (useDoor) lf else null,
            powerGear = if (powerFresh) frame.powerGear else null,
        )
        // STATUS 观测日志：M1 门开取值（doorOpenValue=1）至今**无实测样本**，
        // 每次轮询落一行，供真车核对「关门/开门时 leftFrontDoor 到底是几」
        EventLog.debug(
            "STATUS",
            "车况：time=${frame.timeSec}，age=${age}s，门=${frame.leftFrontDoor}，锁=${frame.doorLockFL}" +
                "，powerGear=${frame.powerGear}，已上电=${frame.powerGear == 3}" +
                // 连续同内容帧数 > 0 ⇒ 这一帧和上一帧字段完全相同（只有 time 变了）。
                // 一段窗口里这个数一直很大，就是「云端冻结快照」的铁证。
                (if (WindowManager.fpRepeatNow > 0) "，同内容+${WindowManager.fpRepeatNow}" else "") +
                (if (doorFresh && lockFresh && powerFresh) "" else
                    "（超龄：门${if (doorFresh) "用" else "弃"} 锁${if (lockFresh) "用" else "弃"}" +
                        " 电${if (powerFresh) "用" else "弃"}）") +
                (if (edgeOnStale) "｜超龄帧但门值出现 0→1，按边沿采信" else ""),
        )
        val v = Gate.evaluate(
            eff,
            lastLf = prevLf,
            alreadySent = WindowManager.alreadySent,
            doorOpenValue = ConfigStore.doorOpenValue,
        )
        if (v.hit) {
            // `18` §7.1：GATE_HIT 只显示命中项中文（不列 initial/edge 模板值）
            val kindText = if (v.rule.endsWith("initial")) "首帧即开" else "由关变开"
            EventLog.info("GATE_HIT", "检测到主驾门开，条件成立（$kindText）")
            // G-7：先置位，防止复核期间窗口内重复命中
            WindowManager.markSent()
            // ★ T05/M1 执行器接入（此前仅 markSent、从不下发）
            //   同一 NetExecutor 线程内串行：下发 → 复核（A4），结束即关窗
            if (cred == null) {
                EventLog.warn(
                    "BRIDGE_UNAVAILABLE",
                    "无法连接业务层：请先打开一次比亚迪官方 App",
                )
            } else if (CommandSender.sendStart(cred)) {
                CommandSender.verify(cred)
            }
            WindowManager.closeWindow("复核完成")
        } else {
            EventLog.debug("GATE_SKIP", "未满足条件：${v.reason}")
        }
    }

    /**
     * 「云端已受理、暂无车况数据」。
     *
     * **宽限期内不当失败** —— 这是 A 的配套：车机推送要 3~6 s，这段时间里每个 tick 都会
     * 拿到 `code=29`。若照旧计陈旧，「连续 5 次」会在 5~6 s 把 60 s 窗口提前关掉，
     * 表现就是 12-05 09:38 那次「上电未确认」（车其实还没醒）。
     *
     * 宽限期用**窗口级**的「多久没拿到过新鲜门值」算，而不是"距本次触发多久" ——
     * 会话每 10 s 会重新触发，用后者会让宽限永远重新开始、陈旧计数永远不启动。
     */
    private fun onNoData(cred: Credential?, o: FetchOutcome.NoData, now: Long) {
        val silentMs = (now - WindowManager.lastFreshAtMs).coerceAtLeast(0L)
        val detail = "code=${o.code.ifEmpty { "-" }}，触发后 ${o.sessionAgeMs / 1000}s"
        if (silentMs < BridgeContract.RT_READY_WAIT_MS) {
            EventLog.debug("STATUS", "暂无车况数据（$detail）；车机还没推上来，继续等（不判陈旧）")
            if (silentMs >= BridgeContract.RT_AWAKE_AFTER_MS) {
                maybeAwake(cred, "触发后 ${silentMs / 1000}s 仍无车况")
            }
            return
        }
        // 宽限期用完仍无数据：进入自愈节奏（唤醒 + 计陈旧），但**不再据此关窗**
        EventLog.debug("STATUS", "暂无车况数据（$detail）；已 ${silentMs / 1000}s 没有可用门值")
        maybeAwake(cred, "连续 ${silentMs / 1000}s 无新鲜车况")
        WindowManager.onUnusableTick()
    }

    /** 云端明确拒绝（224/2）：本 tick 停手，计陈旧（**不关窗**，等窗口自然到期）。 */
    private fun onRejected(code: String) {
        EventLog.warn("STATUS", "云端拒绝车况请求（code=$code，网络繁忙/频次），本 tick 停止追问")
        WindowManager.onUnusableTick()
    }

    /**
     * 唤醒车端（G-4/A7）。**本窗最多 [BridgeContract.AWAKE_MAX_PER_WINDOW] 次 + 全局 30 s 地板**。
     *
     * 2026-12-05 之前这条链路是断的：`WatchClient.awake` 里只有一行假日志，
     * `WatchRequest.awake` 从来没被调用过。所以"连续 3 轮拿不到新鲜门值就唤醒车端"
     * 这条自愈设计从未真正生效 —— 12-05 那些"车沉默"的场景里一次唤醒都没发出去。
     *
     * 12-05 10:15 再实测：窗口一开就唤醒成功（HTTP 200），**之后 50 s 车端依旧一帧不推**，
     * 直到 10:17:03 下发落锁指令才醒 ⇒ 一次不够，本窗补第二次（地板仍挡着不会打爆云端）。
     */
    private fun maybeAwake(cred: Credential?, why: String) {
        // 【2026-12-08 起这条路实际已不再走到】四条链开窗都带节拍（wakeCadenceMs > 0）
        // ⇒ 这里恒 return。保留它，只为"不带节拍的窗口"（探针 / 未来新增来源）兜底。
        //
        // 原口径（2026-12-06）：带节拍的窗口不用这条自愈路径 —— 节拍是固定周期，
        // 再按"读到旧帧"临时补发会让实际唤醒频率失控、打乱 `docs/67` D7 的时序；
        // 当时非 BLE 窗口（App/三击/NFC）照旧走这里。
        if (WindowManager.wakeCadenceMs > 0L) return
        if (WindowManager.awakeCountThisWindow >= BridgeContract.AWAKE_MAX_PER_WINDOW) return
        // 时间节奏：开窗后（或上次唤醒后）至少 [RT_AWAKE_AFTER_MS] 才叫第一次。
        // 旧实现在"开窗第一帧就超龄"时立刻发唤醒 —— 那会儿车端多半还没来得及被唤醒，
        // 等于白打一发；留 6 s 给"召回 + 车机推送"这条链路。
        val now0 = System.currentTimeMillis()
        val sinceWindow = now0 - WindowManager.windowStartTs
        val sinceAwake = if (lastAwakeAt <= 0L) Long.MAX_VALUE else now0 - lastAwakeAt
        if (WindowManager.awakeCountThisWindow == 0 &&
            sinceWindow < BridgeContract.RT_AWAKE_AFTER_MS
        ) {
            return
        }
        if (WindowManager.awakeCountThisWindow > 0 &&
            sinceAwake < BridgeContract.AWAKE_MIN_GAP_MS
        ) {
            return
        }
        val now = System.currentTimeMillis()
        val sinceLast = now - lastAwakeAt
        if (lastAwakeAt > 0L && sinceLast < BridgeContract.AWAKE_MIN_GAP_MS) {
            if (awakeSkipLoggedAt != lastAwakeAt) {
                awakeSkipLoggedAt = lastAwakeAt
                EventLog.debug(
                    "AWAKE",
                    "跳过唤醒（$why）：距上次唤醒 ${sinceLast / 1000}s，" +
                        "未满 ${BridgeContract.AWAKE_MIN_GAP_MS / 1000}s 地板",
                )
            }
            return
        }
        WindowManager.markAwakeCalled()
        lastAwakeAt = now
        // 2026-12-06：统一走 WakeGate（含 3 s 去重），否则它与节拍/复核唤醒会互相穿插
        WakeGate.awake(cred, why)
    }

    /** 保留给历史日志文案引用；实际发送已收归 [WakeGate]。 */
    @Suppress("unused")
    object WatchClient {
        fun awake(cred: Credential?) {
            WakeGate.awake(cred, "外部调用")
        }
    }
}
