package com.bydhooker.autostart.ble

import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
import com.bydhooker.autostart.bridge.BridgeContract

/**
 * 会话编排：**一次接近 = 一个会话**（连接 → 认证 → 订阅车况 → 指令 → 等证据 → 保活 → 断开）。
 *
 * 这一层替换掉的是旧的"开窗 60 s + 每轮换号唤醒 + 云端轮询取帧"模型。旧模型的问题不是慢，
 * 而是**数据不在本地**：门开 3 s 漏检、落锁要 12 s 复核、档位/启动态全靠云端冻结快照。
 * 本地订阅 `0x28`（2 Hz）之后，这些判据都有一手真值，窗口与换号节拍就没有存在意义了。
 *
 * 设计约束（每条都由既有事故倒推）：
 *
 * 1. **车机单连接**：同一时刻只允许一个会话。有活动连接时第二次建链会把正在进行的认证
 *    整个冲掉（qinl 实测）。所以请求一律排队，绝不并发。
 * 2. **车机掐链 ≠ 失败**：`docs/109` G12 —— "未主动断开 + 无回执"只能判**无证据**，
 *    不能判成功。类型在 [BleCmdTracker.Outcome] 里区分，别在调用方合并成 boolean。
 * 3. **会话中途重发随机数挑战 = 会话作废**：车机用 `2A D6` 重新挑战，
 *    此时旧会话的密钥已废，任何继续写帧都是白发（qinl 3.20.33）。
 * 4. **保活是有上限的**：会话结束后主动断开，不做常连（常连会和官方 App 抢连接）。
 *
 * 纯逻辑：不碰 Android、不建线程、所有时间由调用方给 `now`。
 */
class BleSessionManager(
    private val cfg: Config,
    /** 造一条链路。生产环境用 `BleLinkAndroid.open(...)`，回归用假传输。 */
    private val newLink: (log: (String) -> Unit) -> BleLink,
    private val log: (String) -> Unit = {},
) : BleLink.Listener {

    data class Config(
        /** 钥匙材料（dk hex，32 字符）。 */
        val dkHex: String,
        /** keyNo 候选（云端号 / 自学习号 / 相邻号）。 */
        val keyNoCandidates: IntArray = intArrayOf(0),
        /**
         * 认证成功后要订阅的状态帧。`0x28` 是 2 Hz 主力，`0x32` 给锁位真值，
         * `0x36` 给位域电源/档位（6.3.12 docs/137：对齐 legacy 的 4 类）。
         */
        val subscribeTypes: IntArray = intArrayOf(0x28, 0x23, 0x32, 0x36),
        /** 订阅后等第一帧的上限。**一到第一帧就不再等**（快于固定等待）。
         *
         * 为什么不能只用一个固定 wait：三条订阅帧本身要按写间隔排队（约 200ms/条），
         * 车机开始推状态最早也要 ~600ms；固定等 600ms 会在"刚好还没推上来"时就开始动作，
         * 于是闸门读到"档位未知" —— 表现是上电被莫名拒绝。 */
        val subscribeSettleMs: Long = 1_200L,
        /** 会话空闲保活上限。超过就主动断开。 */
        val keepAliveMs: Long = 90_000L,
        /** 动作等证据的总预算（与 [BleCmdTracker.timeoutMs] 同步）。 */
        val actionTimeoutMs: Long = 12_000L,
        /** 档位读不到时是否仍允许上电。默认**不允许**（保守），由宿主按需打开。 */
        val allowPowerOnWithoutGear: Boolean = false,
        /** 字节语义档案。缺省 = 未标定（锁位不判、档位按二手映射）。 */
        val calib: BleCalibration = BleCalibration.DEFAULT,
    ) {
        fun toSummary(): String = "订阅=${subscribeTypes.joinToString(",") { "0x%02X".format(it) }}" +
            " 保活=${keepAliveMs}ms 标定=${if (calib.measured) "实测" else "默认"}"
    }

    enum class State { IDLE, LINKING, AUTHING, SETTLING, READY, ACTING, LINK_ONLY }

    /** 请求来源（只用于日志与去重策略，不参与判据）。 */
    enum class Source { BLE_NEAR, APP, NFC, TRIPLE_KEY, CLOUD, BLE_LEAVE }

    class Request(
        val action: Int,
        val source: Source,
        val at: Long,
        /** 6.1.31：请求级结果回调（BleFlow 编排离车链/解锁收敛用）；全局 [onResult] 仍照常触发。 */
        val onDone: ((Result) -> Unit)? = null,
    )

    class Result(
        val action: Int,
        val source: Source,
        /** **只有"看到证据"才为 true**。无证据/被拒都是 false。 */
        val ok: Boolean,
        val evidence: String,
        val ms: Long,
        /** 6.1.31：控车帧是否真的进了写队列（区分"没发出"与"发出但无证据"）。 */
        val sent: Boolean = false,
    ) {
        override fun toString(): String =
            "动作=0x${String.format(java.util.Locale.US, "%02X", action)} 来源=$source " +
                "结果=${if (ok) "成功" else "未确认"} ${ms}ms：$evidence"
    }

    // ───────────── 对外状态 ─────────────

    var state: State = State.IDLE
        private set

    val store = BleStatusStore(cfg.calib)
    val tracker = BleCmdTracker().also { it.timeoutMs = cfg.actionTimeoutMs }

    var onResult: ((Result) -> Unit)? = null
    var onState: ((State) -> Unit)? = null

    /** 6.1.31：控车帧真正进了写队列（供岛 `UNLOCK_SEND` 等"已发出"上报）。 */
    var onActionSent: ((Request) -> Unit)? = null

    /**
     * 6.1.33：连接态 RSSI 回调（成功读数，`readRemoteRssi`，`docs/110` §6）。
     *
     * 与 legacy 探针同口径：tick 里每 250 ms 叫一次 `link.requestRssi`（BleLink 内部 500 ms 节流），
     * 读数常驻滚动喂给离开确认趋势缓冲（`BleFlow` 的 [com.bydhooker.autostart.ble.flow.LeaveCheckFlow]）。
     * 设备被连上后停止广播，连接期间唯一的信号来源就是这条。
     */
    var onLinkRssi: ((rssi: Int, at: Long) -> Unit)? = null

    /** 6.1.33：会话关闭回调（链路原因 + 时刻）→ DkPort → BleFlow（离开确认断链兜底/收尾）。 */
    var onSessionClosed: ((reason: BleLink.CloseReason, at: Long) -> Unit)? = null

    /**
     * 6.3.7：LINK_ONLY 结束（超时 / 被车机踢断）且云端未受理时回调 → 上层进入预热抑制。
     */
    var onLinkOnlyEnded: ((String) -> Unit)? = null

    /** 6.3.12（docs/137）：离开确认冷启动（Source.BLE_LEAVE）认证通过 → 上层拉起 LEAVE_CHECK。 */
    var onLeaveSessionReady: ((Long) -> Unit)? = null

    /** 6.3.12：本次 onClosed 是否「LINK_ONLY 结束且云端未受理」（上层不记断连冷却，走预热抑制）。 */
    @Volatile
    var lastCloseWasLinkOnly: Boolean = false
        private set

    /** 最近一条连接态 RSSI（`Int.MIN_VALUE` = 还没读到过）。排障用。 */
    @Volatile
    var lastLinkRssi: Int = Int.MIN_VALUE
        private set

    /**
     * 每收到一条**已组装的完整帧**回调一次（at, type, 原始 hex）。
     *
     * 只给探针用：生产路径不设置（默认 null，零开销）。与 `log` 分开是因为
     * 探针要的是**逐帧原始字节**，而不是人话日志 —— 后者会丢字段、丢顺序。
     */
    var onFrameRecord: ((Long, Int, String) -> Unit)? = null

    /**
     * 闸门覆盖：返回非 null 表示**拒绝**并给出理由。null = 放行。
     * 不给就用 [defaultGate]（档位/上电的最小保护）。
     */
    var gateOverride: ((Int, BleStatusStore.Snapshot) -> String?)? = null

    private var link: BleLink? = null
    private var auth: BleAuthFsm? = null
    private var assembler = BleFrameCodec.Assembler()
    private var lastNow = 0L

    /** 6.1.31：无动作会话（预热/云端兜底后重连锁定车况）——队列为空也建链并停留 READY。 */
    private var holding = false
    private var holdUntil = 0L
    /** 6.3.7：无动作会话的来源（BLE_NEAR=预热；CLOUD=云端受理后重连）。 */
    private var holdSource: Source? = null
    /** 6.3.7：LINK_ONLY 保持连接截止（elapsedRealtime）。 */
    private var linkOnlyUntil = 0L
    /** 6.3.7：本次 LINK_ONLY 是否已被云端受理（受理后不再触发预热抑制）。 */
    private var linkOnlyCloud = false
    private var pendingLinkOnlyWhy: String? = null
    /** 6.3.11（docs/136）：LINK_ONLY 云端受理后拆旧重建的 CLOUD 停留截止（onClosed 后据此立即 reopen）。 */
    private var pendingCloudHoldUntil = 0L

    /** 6.3.12（docs/137）：认证成功时刻（会话过期判定：>45 s 先同连接重认证再发控车帧）。 */
    private var authOkAt = 0L
    /** 6.3.12：重认证进行中（为挂起动作服务）；与预热握手失败转 LINK_ONLY 区分。 */
    private var reauthActive = false
    private var reauthDeadline = 0L
    /** 6.3.12：预热握手失败的同连接重试（对齐 legacy 最多 2 次重试、1.5 s 间隔）。 */
    private var warmRetries = 0
    private var warmRetryAt = 0L
    /** 6.3.12：状态订阅 5 轮续订排程（对齐 legacy：0.8/12/45/150/300 s，interval 4/5 交替）。 */
    private var subDone = 0
    private var subBaseAt = 0L
    private var subNextAt = 0L
    /** 6.3.12：133/云端断链 2 s×3 自动重连（对齐 legacy relink）。 */
    private var relinkAt = 0L
    private var relinkAttempts = 0
    private var relinkSource: Source? = null
    private var relinkHoldUntil = 0L
    private var relinkHolding = false

    private val queue = ArrayDeque<Request>()
    private var current: Request? = null
    private var currentSent = false
    private var actAt = 0L
    private var settleUntil = 0L
    private var lastActiveAt = 0L
    private var ctrlCounter = 0
    private var statusFramesInSession = 0
    private var authOk = false
    private var rssiRx = 0
    private var lastRssiAt = 0L
    private var invalidReason: String? = null
    /** 本次会话的随机数（认证成功后填入；控车/订阅帧靠它派生会话密钥）。 */
    private var carRnd: ByteArray? = null
    private var appRnd: ByteArray? = null

    val isBusy: Boolean get() = state != State.IDLE || relinkAt > 0L
    /** 6.3.12：133/云端断链后的 2 s 退避重连进行中（会话未彻底结束）。 */
    val isRelinking: Boolean get() = relinkAt > 0L
    val queueSize: Int get() = queue.size

    /** 已认证（READY/ACTING/SETTLING 阶段成立）。 */
    val isAuthenticated: Boolean get() = authOk

    /** 6.1.33：链路就绪（服务发现+CCCD 完成；读 RSSI 的前提）。 */
    val isLinkReady: Boolean get() = link?.isReady == true

    /** 链路当前就绪且已认证，可作为本地控车会话使用。 */
    val isUsable: Boolean get() = authOk && link?.isReady == true &&
        (state == State.READY || state == State.ACTING)

    /** 可直接接收控车请求（READY）。 */
    val isLocalUsable: Boolean get() = authOk && state == State.READY && link?.isReady == true

    init {
        // 6.1.31：0x24 回执解析与 legacy 探针同口径（so 的官方解析函数）。
        tracker.ackParser = { f ->
            try {
                val pl = f.payload16
                val echo = BtJniUtils.parseCmdType(pl).toInt() and 0xFF
                val result = BtJniUtils.parseCtrlCmdResult(pl).toInt() and 0xFF
                echo to result
            } catch (_: Throwable) {
                null
            }
        }
    }

    // ───────────── 请求入口 ─────────────

    /**
     * 投递一个动作。返回 false = 队列满（**不要**当成功，也不要静默丢）。
     *
     * 为什么要排队而不是拒绝并发的第二条：四条链（BLE 接近 / App / NFC / 三击）
     * 可能在同一秒内触发，其中一条在飞时另一条应当等它，而不是抢连接。
     */
    fun request(
        action: Int,
        source: Source,
        now: Long,
        onDone: ((Result) -> Unit)? = null,
    ): Boolean {
        lastNow = now
        if (queue.size >= MAX_QUEUE) {
            log("请求队列满，拒绝 action=0x${h2(action)}（来源=$source）")
            return false
        }
        holding = false
        holdUntil = 0L
        queue.addLast(Request(action, source, now, onDone))
        log("收到请求 action=0x${h2(action)} 来源=$source（队列 ${queue.size}，状态=$state）")
        pump(now)
        // 6.1.31：空闲 READY 会话（预热/保活中）直接起动作，别等下一次 tick ——
        // 旧代码只有 SETTLING→READY 与 finishAction 会调 startNextAction，READY 后新请求会卡在队列里。
        if (state == State.READY && current == null && queue.isNotEmpty()) startNextAction(now)
        return true
    }

    /**
     * 6.1.31：建立**无动作会话**（DK 族预热 / 云端兜底解锁后重连锁定车况）。
     *
     * 与 [request] 的区别：队列为空也建链、认证、订阅，停在 READY 直到 [holdMs] 到期或
     * 期间来了真实请求（[request] 会清掉 hold 并复用同一会话）。
     *
     * @return true = 本次发起了新链路；false = 已有会话/链路在建立
     */
    fun open(now: Long, source: Source, holdMs: Long): Boolean {
        lastNow = now
        if (state != State.IDLE || link != null || relinkAt > 0L) return false
        // 6.3.12：离开确认冷启动（BLE_LEAVE）不设预热停留超时——窗口由 LeaveCheckFlow 60 s 管理；
        // 仅保留 keepAlive 兜底（READY 的 hold 截止判定排除 BLE_LEAVE）。
        holding = true
        holdSource = source
        holdUntil = now + holdMs.coerceAtLeast(1_000L)
        warmRetries = 0
        warmRetryAt = 0L
        log("无动作会话建链（$source，停留上限 " + (if (source == Source.BLE_LEAVE) "无（由上层控制器管）" else "${holdMs}ms") + "）")
        pump(now)
        return state == State.LINKING || state == State.AUTHING || state == State.SETTLING
    }

    /**
     * 6.3.12（docs/137）：云端解锁受理时本地已认证（READY/SETTLING）→ **复用现有连接**进门窗口
     * （对齐 legacy `adoptCloudUnlock`）：取消预热停留截止（否则会按预热 60 s 提前断链，
     * 早于云端门窗口截止），保留会话给门位/电源复核与后续落锁链。
     */
    fun adoptCloudUnlock(now: Long, windowDeadline: Long): Boolean {
        if (state != State.READY && state != State.SETTLING) return false
        if (!authOk || link?.isReady != true) return false
        holding = false
        holdUntil = 0L
        holdSource = Source.CLOUD
        pendingLinkOnlyWhy = null
        log(
            "云端解锁已受理 → 复用已认证本地会话进入门窗口（不拆链，state=$state" +
                (if (windowDeadline > now) "，窗口截止 +${(windowDeadline - now) / 1000}s" else "") + "）",
        )
        return true
    }

    /**
     * 6.3.11（docs/136）：LINK_ONLY 云端解锁已受理 → **拆旧重建**（旧连接已不可信）。
     *
     * 12-24 15:12 实车：原连接重启认证无任何应答，车机 8 s 后 status=19 对端终止；
     * 随后新建连接 1.7 s 认证通过。故不再在原连接上重试，直接关旧链路并在 onClosed 后
     * 以 Source.CLOUD 立即重新建链（hold 到云端门窗口截止）。
     *
     * 6.3.12（docs/137）：放宽到所有「未认证/非就绪」状态（LINKING/AUTHING/LINK_ONLY/ACTING），
     * 对齐 legacy `AUTHING/其他 → 拆旧重建 Intent.CLOUD`；READY/SETTLING 走 [adoptCloudUnlock]，
     * IDLE 由上层直接 `open(CLOUD)`。
     */
    fun rebuildForCloud(now: Long, windowDeadline: Long): Boolean {
        if (state == State.IDLE || state == State.READY || state == State.SETTLING) return false
        val holdUntilTs = if (windowDeadline > now) windowDeadline else now + CLOUD_HOLD_FALLBACK_MS
        val st = state
        linkOnlyCloud = true
        pendingCloudHoldUntil = holdUntilTs
        relinkAt = 0L
        log("云端解锁已受理 → 拆旧重建（state=$st，关旧链路，新建 CLOUD 会话）")
        val l = link
        if (l != null) {
            l.close(now)
        } else {
            // 理论不应出现（非 IDLE 却无 link）：直接按重建打开
            pendingCloudHoldUntil = 0L
            holding = true
            holdSource = Source.CLOUD
            holdUntil = holdUntilTs
            pump(now)
        }
        return true
    }

    /** 6.3.12：取消待执行的 133 退避重连（云端受理重连/主动收尾时调用）。 */
    fun cancelRelink() {
        relinkAt = 0L
        relinkSource = null
        relinkHoldUntil = 0L
        relinkHolding = false
    }

    /** 6.3.7：顺延 LINK_ONLY 保持截止（M2 云端上电已发出 → 顺延到上电复核截止）。 */
    fun extendLinkOnly(deadline: Long) {
        if (state == State.LINK_ONLY && deadline > linkOnlyUntil) linkOnlyUntil = deadline
    }

    /** 推进：链路心跳、认证时钟、证据超时、保活、队列。建议 200~500 ms 调一次。 */
    fun tick(now: Long) {
        lastNow = now
        link?.tick(now)
        // 6.1.33：连接态 RSSI **唯一发动机**（与 legacy 探针同口径）：节流在 BleLink 内部
        // （rssiMinIntervalMs=500），tick 每 250 ms 叫一次即可，未就绪/前一笔未回自然被挡下。
        link?.requestRssi(now)

        // 6.3.12：重认证超时（为挂起动作重认证迟迟不成功 → 作废动作并断链，对齐 legacy 36 s）
        if (reauthActive && reauthDeadline > 0L && now >= reauthDeadline) {
            reauthActive = false
            reauthDeadline = 0L
            val why = "重认证超时（${REAUTH_WAIT_MS}ms）→ 挂起动作作废"
            log(why)
            failAll(why, now)
            link?.close(now)
            return
        }
        // 6.3.12：预热握手失败后同连接重试（1.5 s 间隔，最多 2 次；对齐 legacy）
        if (state == State.AUTHING && warmRetryAt > 0L && now >= warmRetryAt && link?.isReady == true) {
            warmRetryAt = 0L
            assembler = BleFrameCodec.Assembler()
            log("预热握手重试（第 $warmRetries 次）开始")
            beginAuth(now)
        }
        // 6.3.12：133/云端断链后的延迟重连（保留队列与 hold 口径）
        if (relinkAt > 0L && state == State.IDLE && now >= relinkAt) {
            val attempt = relinkAttempts
            val src = relinkSource
            val until = relinkHoldUntil
            val wasHolding = relinkHolding
            relinkAt = 0L
            relinkSource = null
            relinkHoldUntil = 0L
            relinkHolding = false
            holding = wasHolding
            holdSource = src
            holdUntil = until
            log("自动重连（第 $attempt/${RELINK_LIMIT} 次）发起" + (if (src != null) "|source=$src" else ""))
            pump(now)
        }
        // 6.3.12：状态订阅 5 轮续订（对齐 legacy：0.8/12/45/150/300 s，interval 4/5 交替）
        stepStateSub(now)

        when (state) {
            State.AUTHING -> auth?.tick(now)
            State.SETTLING -> {
                val n = statusCount()
                if (n > 0 || now >= settleUntil) {
                    statusFramesInSession = n
                    log("订阅等待结束：收到状态帧 $n 条" +
                        if (n == 0) "（车机可能拒订，后续只能靠回执/状态翻转判断）" else "")
                    setState(State.READY)
                    startNextAction(now)
                }
            }
            State.ACTING -> {
                val out = tracker.onTick(now)
                if (out != null) finishAction(out, now)
            }
            State.READY -> {
                if (holding && holdSource != Source.BLE_LEAVE && queue.isEmpty() && now >= holdUntil) {
                    log("无动作会话停留 ${holdUntil - lastActiveAt}ms 到期，主动断开")
                    link?.close(now)
                } else if (now - lastActiveAt > cfg.keepAliveMs) {
                    log("会话空闲 ${now - lastActiveAt}ms 超过保活上限，主动断开")
                    link?.close(now)
                }
            }
            State.LINK_ONLY -> {
                if (now >= linkOnlyUntil) {
                    pendingLinkOnlyWhy = "LINK_ONLY 保持连接到点（" + (LINK_ONLY_MS / 1000) + "s）→ 断开"
                    log("LINK_ONLY 保持连接到点 → 断开")
                    link?.close(now)
                }
            }
            else -> Unit
        }
        if (state == State.IDLE && relinkAt <= 0L) pump(now)
    }

    /** 主动收尾（例如人已确认走远、或上层要腾出连接给云端）。 */
    fun close(now: Long, why: String = "上层主动收尾") {
        lastNow = now
        log("收尾：$why")
        relinkAt = 0L
        relinkSource = null
        relinkHoldUntil = 0L
        relinkHolding = false
        link?.close(now)
    }

    fun snapshot(now: Long): BleStatusStore.Snapshot = store.refresh(now)

    // ───────────── 链路回调 ─────────────

    override fun onReady(at: Long) {
        lastNow = at
        if (state != State.LINKING) return
        setState(State.AUTHING)
        // 6.4.9（docs/150）：离开确认不要求握手成功 —— 链路就绪即可取连接态 RSSI，立刻通知上层进入 LEAVE_CHECK；
        // 握手在后台继续（成功则本地落锁帧可用，失败不影响 LEAVE_CHECK）。
        if (holding && holdSource == Source.BLE_LEAVE) {
            try {
                onLeaveSessionReady?.invoke(at)
            } catch (t: Throwable) {
                log("离开确认会话就绪回调异常：" + t.javaClass.simpleName)
            }
        }
        beginAuth(at)
    }

    /** 6.3.7：起一轮认证（首次建链与 LINK_ONLY 云端受理后重启共用）。 */
    private fun beginAuth(at: Long) {
        ctrlCounter = 0
        authOk = false
        invalidReason = null
        statusFramesInSession = 0
        subDone = 0
        subBaseAt = 0L
        subNextAt = 0L

        val fsm = BleAuthFsm(
            dkHex = cfg.dkHex,
            cfg = BleAuthFsm.AuthConfig(
                keyNoCandidates = cfg.keyNoCandidates,
                // 主类型向库要（qinl 同口径）；库不可用时退回实测值。
                rndRespType = soCode({ BtJniUtils.getBtResponseCodeExchangeRandom() }, 0x2A),
                authRespType = soCode({ BtJniUtils.getBtResponseCodeNewBtKeyAuth() }, 0x2B),
            ),
            // 6.2.6（用户拍板）：单次应答等待 9 s，与 legacy 版本帧等待统一（深睡车机给够回包窗口）。
            tuning = AuthTuning.productionDefaults(),
            // AppRnd 帧交给库造：随机数由库生成，帧格式/CRC 口径都不需要我们再猜。
            appRndFrameOf = { no ->
                try {
                    BtJniUtils.createAppRndFrame(no.toByte())
                } catch (t: Throwable) {
                    log("AUTH/SO 造 AppRnd 异常：" + t.javaClass.simpleName)
                    null
                }
            },
            // 认证结果交给库解析（我们手算的是 body[0]，库解析才是基准）。
            authCodeOf = { payload16 ->
                try {
                    BtJniUtils.parseAuthResultFrame(payload16)
                } catch (t: Throwable) {
                    log("AUTH/SO 解析认证结果异常：" + t.javaClass.simpleName)
                    null
                }
            },
            io = { frame ->
                val r = link?.send(frame, lastNow)
                // 只有"入队"才算发出；队列满/未就绪必须如实返回 false，
                // 否则认证状态机会以为帧已经出去了，白白等一个永远不会来的应答。
                r == BleLink.SendResult.QUEUED
            },
            log = { tag, msg -> log("AUTH/$tag $msg") },
            onFinished = { outcome -> onAuthFinished(outcome) },
        )
        auth = fsm
        log("链路就绪，开始认证（候选 keyNo=${cfg.keyNoCandidates.joinToString(",")}）")
        fsm.start(at)
    }

    override fun onNotify(data: ByteArray, at: Long) {
        lastNow = at
        val frames = try { assembler.feed(data) } catch (_: Throwable) { emptyList() }
        for (f in frames) {
            try {
                onFrameRecord?.invoke(at, f.type, f.hex())
            } catch (_: Throwable) {
            }
            val a = auth
            if (state == State.AUTHING && a != null) {
                // 6.3.12（docs/137）：认证期间的状态帧也喂状态库（对齐 legacy onNotify 先解析状态帧再喂 FSM）
                if (isStatusType(f.type)) store.onFrame(f, at)
                a.onFrame(f, at)
                continue
            }
            // 会话中途车机重新挑战 ⇒ 旧密钥作废（qinl 3.20.33）。别继续写帧了。
            if (f.type == BleFrameCodec.Type.RANDOM_RESP && authOk) {
                invalidReason = "车机重发随机数挑战（会话已作废）"
                log("⚠ $invalidReason，立即结束本会话")
                val out = if (tracker.isActive) tracker.abort(invalidReason!!) else null
                if (out != null) finishAction(out, at)
                link?.close(at)
                return
            }
            store.onFrame(f, at)
            if (tracker.isActive) {
                val out = tracker.onFrame(f, store.snapshot(), at)
                if (out != null) finishAction(out, at)
            }
        }
    }

    override fun onClosed(reason: BleLink.CloseReason, at: Long) {
        lastNow = at
        val wasLinkOnly = state == State.LINK_ONLY
        val wasHolding = holding
        val savedHoldUntil = holdUntil
        val priorSource = holdSource
        val wasAuthOk = authOk
        val hadActiveAction = tracker.isActive
        log("链路结束：${reason.text}")
        lastCloseWasLinkOnly = wasLinkOnly && !linkOnlyCloud
        if (hadActiveAction) {
            finishAction(tracker.abort("链路结束（${reason.text}）"), at)
        }
        auth = null
        link = null
        assembler = BleFrameCodec.Assembler()
        authOk = false
        authOkAt = 0L
        reauthActive = false
        reauthDeadline = 0L
        warmRetries = 0
        warmRetryAt = 0L
        subDone = 0
        subBaseAt = 0L
        subNextAt = 0L
        carRnd = null
        appRnd = null
        holding = false
        holdUntil = 0L
        holdSource = null
        rssiRx = 0
        lastRssiAt = 0L
        setState(State.IDLE)
        // ★ 6.3.12（docs/137）：133 / 云端认链前非主动断链 → 同会话 2 s 后自动重连（≤3 次），
        //   对齐 legacy `LegacyDirectProbe.onClosed` 的 relink：保留队列与 hold 口径，
        //   不回调上层（避免把可自愈的断链误判为会话结束/触发云端兜底）。
        val code = (reason as? BleLink.CloseReason.Status)?.code
        val cloudLinkLost = priorSource == Source.CLOUD && !wasAuthOk && reason !is BleLink.CloseReason.Normal
        val canRelink = (code == 133 || cloudLinkLost) && !hadActiveAction && !wasLinkOnly &&
            pendingCloudHoldUntil <= 0L && relinkAttempts < RELINK_LIMIT
        if (canRelink) {
            relinkAttempts++
            relinkAt = at + RELINK_GAP_MS
            relinkSource = priorSource
            relinkHolding = wasHolding
            relinkHoldUntil = when {
                priorSource == Source.CLOUD ->
                    savedHoldUntil.takeIf { it > at } ?: (at + RELINK_GAP_MS + CLOUD_HOLD_FALLBACK_MS)
                wasHolding ->
                    savedHoldUntil.takeIf { it > at + RELINK_GAP_MS }
                        ?: (at + RELINK_GAP_MS + BridgeContract.BLE_WARM_WINDOW_MS)
                else -> 0L
            }
            log(
                (if (code == 133) "连接 133" else "链路中断（${reason.text}，未认证）") +
                    " → ${RELINK_GAP_MS / 1000}s 后自动重连（第 $relinkAttempts/$RELINK_LIMIT 次）",
            )
            pendingLinkOnlyWhy = null
            linkOnlyCloud = false
            linkOnlyUntil = 0L
            return
        }
        relinkAttempts = 0
        relinkSource = null
        relinkHoldUntil = 0L
        relinkHolding = false
        relinkAt = 0L
        // 队列里还没轮到的请求：如实上报"没发出"，不要留着一个永远不醒的 Future
        while (queue.isNotEmpty()) {
            val r = queue.removeFirst()
            deliver(r, Result(r.action, r.source, false, "会话结束，该动作未执行（${reason.text}）", at - r.at))
        }
        // 6.1.33：通知上层会话关闭（离开确认断链兜底 / 落锁链收尾 / 门窗口落岛），与 legacy onClosed 同口径。
        try {
            onSessionClosed?.invoke(reason, at)
        } catch (t: Throwable) {
            log("会话关闭回调异常：" + t.javaClass.simpleName + "|" + t.message)
        }
        // 6.3.7：LINK_ONLY 结束（超时 / 被车机踢断）且云端未受理 → 上层进入预热抑制
        if (wasLinkOnly && !linkOnlyCloud) {
            val why = pendingLinkOnlyWhy ?: ("LINK_ONLY 链路断开：" + reason.text)
            try {
                onLinkOnlyEnded?.invoke(why)
            } catch (t: Throwable) {
                log("LINK_ONLY 结束回调异常：" + t.javaClass.simpleName)
            }
        }
        pendingLinkOnlyWhy = null
        linkOnlyCloud = false
        linkOnlyUntil = 0L
        // 6.3.11（docs/136）：云端受理后拆旧重建 —— onClosed 后立即以 CLOUD 重新建链。
        if (pendingCloudHoldUntil > 0L) {
            val until = pendingCloudHoldUntil
            pendingCloudHoldUntil = 0L
            holding = true
            holdSource = Source.CLOUD
            holdUntil = until
            log("拆旧完成 → 立即重建 CLOUD 会话（停留至门窗口截止）")
        }
        pump(at)
    }

    override fun onWriteFailed(frame: ByteArray, why: String, at: Long) {
        lastNow = at
        // 认证阶段的写失败由 auth 的 io 返回值处理；这里只关心控车帧
        if (state == State.ACTING) {
            finishAction(BleCmdTracker.Outcome.NoEvidence("控车帧没写出去：$why"), at)
        }
    }

    /**
     * 6.1.33：连接态 RSSI（与 legacy 探针 onRssi 同口径：每 4 条打印一行，常驻喂上层趋势缓冲）。
     * 成功读数先交 [onLinkRssi]（缓冲滚动 + 跌破 B 自动拉起离开确认），再按节流打印。
     */
    override fun onRssi(rssi: Int, ok: Boolean, at: Long) {
        lastNow = at
        if (!ok) return
        lastLinkRssi = rssi
        rssiRx++
        try {
            onLinkRssi?.invoke(rssi, at)
        } catch (t: Throwable) {
            log("连接态 RSSI 回调异常：" + t.javaClass.simpleName)
        }
        // 500 ms 一帧会把日志刷爆：每 4 条打一行（≈2 s），格式照 legacy §13 判读口径
        if (rssiRx == 1 || rssiRx % 4 == 0) {
            log("连接态 RSSI|src=link rssi=" + rssi + "|间隔=" + (if (lastRssiAt == 0L) 0 else at - lastRssiAt) + "ms")
        }
        lastRssiAt = at
    }

    // ───────────── 内部流程 ─────────────

    private fun onAuthFinished(outcome: BleAuthFsm.AuthOutcome) {
        val at = lastNow
        if (!outcome.ok) {
            log("认证失败：${outcome.reason} ${outcome.detail}（${outcome.elapsedMs}ms）")
            // 6.4.9（docs/150）：离开确认不要求握手成功 —— 认证失败不拆链，保持连接仅取连接态 RSSI
            if (holding && holdSource == Source.BLE_LEAVE) {
                log("离开确认握手失败（" + outcome.reason + "）→ 保持连接仅取连接态 RSSI（不影响 LEAVE_CHECK）")
                auth = null
                warmRetryAt = 0L
                return
            }
            // 6.3.12：为挂起动作做的重认证失败 → 动作作废并断链（不转 LINK_ONLY，对齐 legacy）
            if (reauthActive) {
                reauthActive = false
                reauthDeadline = 0L
                val why = "重认证失败：${outcome.reason}"
                failAll(why, at)
                link?.close(at)
                return
            }
            // 6.3.12（docs/137）：预热会话握手失败 → 先把 legacy 的同连接重试补齐
            //   （最多 2 次、1.5 s 间隔；深睡车机 3×9 s≈30 s 窗口），再保持连接仅取 RSSI（LINK_ONLY）。
            if (holding && holdSource == Source.BLE_NEAR && link?.isReady == true) {
                if (warmRetries < WARM_AUTH_RETRIES) {
                    warmRetries++
                    warmRetryAt = at + WARM_AUTH_RETRY_GAP_MS
                    auth = null
                    log("预热握手失败（${outcome.reason}）→ ${WARM_AUTH_RETRY_GAP_MS / 1000}s 后同连接重试（第 $warmRetries/$WARM_AUTH_RETRIES 次）")
                    return
                }
                failAll("预热握手失败（LINK_ONLY 保持连接）", at)
                auth = null
                warmRetries = 0
                warmRetryAt = 0L
                linkOnlyUntil = at + LINK_ONLY_MS
                linkOnlyCloud = false
                pendingLinkOnlyWhy = null
                setState(State.LINK_ONLY)
                log("预热握手失败（重试用尽）→ 保持连接仅取 RSSI（LINK_ONLY " +
                    (LINK_ONLY_MS / 1000) + "s；命中改走云端解锁）")
                return
            }
            failAll("认证失败：${outcome.reason}", at)
            link?.close(at)
            return
        }
        authOk = true
        authOkAt = at
        reauthActive = false
        reauthDeadline = 0L
        warmRetries = 0
        warmRetryAt = 0L
        linkOnlyCloud = false
        linkOnlyUntil = 0L
        pendingLinkOnlyWhy = null
        relinkAttempts = 0
        log("认证成功（keyNo=${outcome.keyNo} ${outcome.elapsedMs}ms，keyNo 尝试 ${outcome.keyNoTries} 次）")

        val car = outcome.carRnd8
        val app = outcome.appRnd8
        if (car == null || app == null) {
            failAll("认证成功但没拿到随机数（材料异常）", at)
            link?.close(at)
            return
        }
        // 会话密钥材料：控车/订阅帧都要它们，会话结束即作废
        carRnd = car
        appRnd = app
        // 保活从这里开始算：认证成功即"会话已建立"，不能等到第一次动作才开始计时
        lastActiveAt = at
        // 6.3.12（docs/137）：状态订阅对齐 legacy —— 认证通过即排 5 轮续订（0.8/12/45/150/300 s），
        // 不再一次性发完（legacy 实证单轮只推 ~20 s，60 s 门窗口后段会盲）。
        startStateSub(at)
        settleUntil = at + cfg.subscribeSettleMs
        setState(State.SETTLING)
        // 6.3.12：离开确认冷启动会话（Source.BLE_LEAVE）→ 通知上层拉起 LEAVE_CHECK
        if (holdSource == Source.BLE_LEAVE) {
            try {
                onLeaveSessionReady?.invoke(at)
            } catch (t: Throwable) {
                log("离开确认会话就绪回调异常：" + t.javaClass.simpleName)
            }
        }
    }

    private fun startNextAction(now: Long) {
        if (state != State.READY) return
        if (current != null) return
        if (reauthDeadline > 0L) return
        // 6.3.12（docs/137）：会话超过 45 s 先同连接重认证再发控车帧
        //   （legacy 实证：629 s 后的旧会话 0x24 回执 result=1 但车不执行）。
        if (queue.isNotEmpty() && authOk && authOkAt > 0L && now - authOkAt > SESSION_MAX_MS) {
            val action = queue.firstOrNull()?.action ?: 0
            reauthActive = true
            reauthDeadline = now + REAUTH_WAIT_MS
            log(
                "会话已 " + ((now - authOkAt) / 1000) + "s（上限 " + (SESSION_MAX_MS / 1000) +
                    "s）→ 先重认证再发 cmd=0x" + h2(action),
            )
            setState(State.AUTHING)
            beginAuth(now)
            return
        }
        val req = queue.removeFirstOrNull() ?: return
        current = req
        currentSent = false
        lastActiveAt = now

        val snap = store.refresh(now)
        val refuse = gateOf(req.action, snap)
        if (refuse != null) {
            log("闸门拒绝 action=0x${h2(req.action)}：$refuse")
            current = null
            deliver(req, Result(req.action, req.source, false, "闸门拒绝：$refuse", now - req.at))
            startNextAction(now)
            return
        }

        val expect = BleCmdTracker.expectOf(req.action)
        if (tracker.begin(req.action, expect, snap, now)) {
            current = null
            log("action=0x${h2(req.action)} 发送前状态已满足，不写帧")
            deliver(
                req,
                Result(req.action, req.source, true, "发送前已满足（$expect）：${snap.summary()}", now - req.at, sent = true)
            )
            startNextAction(now)
            return
        }

        ctrlCounter++
        val frame = BleFrameCodec.ctrlFrame(cfg.dkHex, carRnd!!, appRnd!!, req.action, ctrlCounter)
        if (frame == null) {
            tracker.cancel()
            current = null
            deliver(req, Result(req.action, req.source, false, "控车帧构造失败（材料异常）", now - req.at))
            startNextAction(now)
            return
        }
        val r = link?.send(frame, now)
        if (r != BleLink.SendResult.QUEUED) {
            tracker.cancel()
            current = null
            deliver(req, Result(req.action, req.source, false, "写队列拒绝（$r）", now - req.at))
            startNextAction(now)
            return
        }
        currentSent = true
        actAt = now
        setState(State.ACTING)
        try {
            onActionSent?.invoke(req)
        } catch (_: Throwable) {
        }
        log("控车帧已入队 action=0x${h2(req.action)} counter=$ctrlCounter，等证据（预算 ${cfg.actionTimeoutMs}ms）")
    }

    // ───────────── 6.3.12：状态订阅 5 轮续订（对齐 legacy STATE_SUB_AT）─────────────

    private fun startStateSub(at: Long) {
        subDone = 0
        subBaseAt = at
        subNextAt = at + STATE_SUB_AT[0]
        log(
            "状态订阅排程：节拍 " + STATE_SUB_AT.joinToString("/") + "ms（共 " +
                STATE_SUB_AT.size + " 轮，interval " + STATE_SUB_INTERVAL_LO + "/" +
                STATE_SUB_INTERVAL_HI + " 交替，类型 " +
                cfg.subscribeTypes.joinToString(",") { "0x" + h2(it) } + "）",
        )
    }

    /** tick 驱动：到点发一轮续订；链路不在就绪态或正在握手就顺延到下一 tick（不丢轮）。 */
    private fun stepStateSub(now: Long) {
        if (!authOk || subNextAt <= 0L || now < subNextAt) return
        if (state == State.AUTHING || state == State.LINKING || state == State.IDLE) return
        if (link?.isReady != true) return
        if (subDone >= STATE_SUB_AT.size) {
            subNextAt = 0L
            return
        }
        val round = subDone + 1
        val interval = if (round % 2 == 1) STATE_SUB_INTERVAL_LO else STATE_SUB_INTERVAL_HI
        sendStateSubRound(now, round, interval)
        subDone = round
        subNextAt = if (subDone < STATE_SUB_AT.size) subBaseAt + STATE_SUB_AT[subDone] else 0L
        if (subNextAt == 0L) log("状态订阅续订完成（${STATE_SUB_AT.size} 轮发完）")
    }

    private fun sendStateSubRound(at: Long, round: Int, interval: Int) {
        val car = carRnd
        val app = appRnd
        if (car == null || app == null) return
        var sent = 0
        for (t in cfg.subscribeTypes) {
            val f = BleFrameCodec.subscribeFrame(cfg.dkHex, car, app, true, interval, t)
            if (f == null) {
                log("状态订阅第 $round/${STATE_SUB_AT.size} 轮 0x${h2(t)} 构造失败")
                continue
            }
            val r = link?.send(f, at)
            if (r == BleLink.SendResult.QUEUED) sent++
            log("状态订阅第 $round/${STATE_SUB_AT.size} 轮 0x${h2(t)} interval=${interval}s → $r")
        }
        log("状态订阅第 $round/${STATE_SUB_AT.size} 轮完成：已发 $sent/${cfg.subscribeTypes.size} 条")
    }

    private fun isStatusType(t: Int): Boolean =
        t == 0x23 || t == 0x28 || t == 0x32 || t == 0x36 || t == 0x27

    private fun finishAction(outcome: BleCmdTracker.Outcome, now: Long) {
        val req = current ?: return
        val sent = currentSent
        current = null
        currentSent = false
        val ok = outcome is BleCmdTracker.Outcome.Ok
        log("动作结束 action=0x${h2(req.action)} → ${outcome.text}")
        deliver(req, Result(req.action, req.source, ok, outcome.text, now - req.at, sent))
        if (state == State.ACTING) setState(State.READY)
        lastActiveAt = now
        startNextAction(now)
    }

    private fun failAll(why: String, now: Long) {
        holding = false
        holdUntil = 0L
        val out = if (tracker.isActive) tracker.abort(why) else null
        if (current != null && out != null) finishAction(out, now)
        currentSent = false
        while (queue.isNotEmpty()) {
            val r = queue.removeFirst()
            deliver(r, Result(r.action, r.source, false, why, now - r.at))
        }
        current = null
    }

    /** 6.1.31：结果同时通知全局回调与请求级回调（BleFlow 编排用）。 */
    private fun deliver(req: Request, r: Result) {
        try {
            onResult?.invoke(r)
        } catch (_: Throwable) {
        }
        try {
            req.onDone?.invoke(r)
        } catch (t: Throwable) {
            log("请求回调异常：" + t.javaClass.simpleName + "|" + t.message)
        }
    }

    private fun pump(now: Long) {
        if (relinkAt > 0L) return
        if (state == State.IDLE && (queue.isNotEmpty() || holding) && link == null) {
            lastNow = now
            // 建链工厂可能直接失败（蓝牙进程里没有 Context / 适配器关闭 / 地址为空）。
            // 必须在这里兜住：否则请求会永远留在队列里，下一次命中又叠一条，最后队列满。
            val l = try {
                newLink(log)
            } catch (t: Throwable) {
                failAll("建链失败：${t.javaClass.simpleName}|${t.message}", now)
                return
            }
            l.listener = this
            link = l
            assembler = BleFrameCodec.Assembler()
            store.reset()
            if (!l.start(now)) {
                link = null
                failAll("建链失败（适配器不可用或已有连接）", now)
            } else {
                setState(State.LINKING)
            }
        }
    }

    private fun setState(s: State) {
        if (state == s) return
        state = s
        onState?.invoke(s)
    }

    /**
     * 默认闸门：**只做"会伤车"的最小拦截**，其余交给宿主。
     *
     * - 上电：档位必须读到且为 P（读不到就拒绝 —— 除非 cfg 明确允许）。`D`/`R` 位上去电
     *   是我们绝对不该做的动作。
     * - 纯锁车：车还在上电时拒绝（qinl 现场"锁车不熄火"就是这个场景，锁完人走了车还着着）。
     *   真要"落锁+下电"，宿主应当排队 LOCK → AC_OFF。
     * - 解锁：**档位已知且不是 P 时拒绝**。这是本地版的"车速门禁"：
     *   旧链路用云端车速（>2 km/h 不解锁），本地拿不到车速，但档位是更好的等价物 ——
     *   D/R/N 位上人不可能在车外正常靠近，此时解锁是误触发或危险动作。
     *   档位读不到时**放行**（"读不到时放行"口径），否则第一次使用就永久解不了锁。
     */
    private fun gateOf(action: Int, snap: BleStatusStore.Snapshot): String? {
        gateOverride?.let { return it(action, snap) }
        return when (action) {
            BleFrameCodec.Cmd.UNLOCK -> when {
                snap.gear == null -> null
                snap.gear.isPark -> null
                else -> "档位是 ${snap.gear}（车未停稳/未挂 P）→ 拒绝解锁"
            }
            BleFrameCodec.Cmd.POWER_ON -> when {
                snap.power == Tri.ON -> null
                snap.gear == null ->
                    if (cfg.allowPowerOnWithoutGear) null else "档位读不到（未订阅/未标定）→ 拒绝上电"
                !snap.gear.isPark -> "档位是 ${snap.gear}，不是 P → 拒绝上电"
                else -> null
            }
            BleFrameCodec.Cmd.LOCK ->
                if (snap.power == Tri.ON) "车仍在上电（${snap.powerWhy}）→ 拒绝纯锁车" else null
            else -> null
        }
    }

    private fun h2(v: Int): String = String.format(java.util.Locale.US, "%02X", v and 0xFF)

    /**
     * 向库要一个"应答码"常量（如随机数应答 / 新钥匙认证结果的主类型）。
     *
     * 库没加载、符号缺失、加固导致返回异常 ⇒ 退回 [fallback]（实测值）。
     * 不把异常抛出去：认证跑不起来时，上层要看到的是"认证失败 + 原因"，
     * 而不是一个从构造器里冒出来的 UnsatisfiedLinkError。
     */
    private fun soCode(get: () -> Byte, fallback: Int): Int = try {
        get().toInt() and 0xFF
    } catch (_: Throwable) {
        fallback
    }

    /** 已收到的状态帧总数（四类合计）。用来判断"订阅到底生效了没有"。 */
    private fun statusCount(): Int =
        store.frameCount(0x28) + store.frameCount(0x23) + store.frameCount(0x32) + store.frameCount(0x36)

    companion object {
        const val MAX_QUEUE = 4

        /** 6.3.7：预热握手失败后的 LINK_ONLY 保持连接时长（用户拍板 1 分钟，同 BridgeContract.BLE_WARM_LINK_ONLY_MS）。 */
        const val LINK_ONLY_MS = 60_000L

        /** 6.3.7：云端受理但未带门窗口截止（M2）时的无动作会话停留上限（同 BLE_WARM_WINDOW_MS）。 */
        private const val CLOUD_HOLD_FALLBACK_MS = 60_000L

        /** 6.3.12（docs/137）：会话过期线（认证成功起 45 s，控车前过期先重认证，同 legacy）。 */
        const val SESSION_MAX_MS = 45_000L
        /** 6.3.12：重认证等待上限（3 次 9 s 握手 + 余量，同 legacy REAUTH_WAIT_MS=36 s）。 */
        const val REAUTH_WAIT_MS = 36_000L
        /** 6.3.12：预热握手失败同连接重试次数（legacy 同款 2 次重试，共 3 次尝试）。 */
        private const val WARM_AUTH_RETRIES = 2
        private const val WARM_AUTH_RETRY_GAP_MS = 1_500L
        /** 6.3.12：状态订阅 5 轮续订节拍（同 legacy/qinl STATE_SUB_AT）。 */
        private val STATE_SUB_AT = longArrayOf(800L, 12_000L, 45_000L, 150_000L, 300_000L)
        private const val STATE_SUB_INTERVAL_LO = 4
        private const val STATE_SUB_INTERVAL_HI = 5
        /** 6.3.12：133/云端断链自动重连（2 s 间隔，最多 3 次，同 legacy relink）。 */
        private const val RELINK_LIMIT = 3
        private const val RELINK_GAP_MS = 2_000L
    }
}
