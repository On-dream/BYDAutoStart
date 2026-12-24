package com.bydhooker.autostart.ble

/**
 * GATT 连接层（**纯逻辑 + 抽象传输，无 Android 依赖**，可 JVM 回归）。
 *
 * 这一层只做四件事：建链、发现服务、开通知、串行写帧。业务（认证/控车/车况）全在上层。
 * 之所以要单独成层并抽象掉 `BluetoothGatt`，是因为历史上最贵的三类故障都在**这一层**：
 *
 * 1. **`autoConnect=true` 全盘皆错**：车机广播用 RPA 隐私地址，10~20 s 换一次，
 *    白名单里那条永远过期 ⇒ qinl 现场记录 164 次地址变更、**0 次连接**。
 *    → 这里固定 `autoConnect=false`，[BleGattIo.connect] 的实现方不许改。
 * 2. **写帧是 `WRITE_TYPE_NO_RESPONSE`**：链路层没有确认，部分 ROM 连
 *    `onCharacteristicWrite` 都不回调；同一时刻 GATT 只允许挂一笔操作，栈会直接
 *    `writeCharacteristic()==false`（≠ 失败，是"通道忙"）。qinl 现场因此丢过"熄火/关窗"两条帧。
 *    → 这里做成**队列 + 固定间隔 + 栈拒收退避重试**，不依赖回调推进。
 * 3. **`discoverServices()` 回调偶发丢失**：等 1.2 s 还在 DISCOVERING 就补发一次（同连接只多一个
 *    ATT 请求），上限 2 次；**CCCD 写失败必须重连、不能重写**（上一笔在途时后续写全部失败，
 *    服务表提交被打断，下一条连接会拿到空服务表）。
 *
 * 时钟约定：**所有 `now` 必须是同一个单调时钟**（Android 侧用 `SystemClock.elapsedRealtime()`）。
 * 用墙上时间会在 NTP 校正/时区切换时把超时算成负数。
 */
class BleLink(
    private val io: BleGattIo,
    private val log: (String) -> Unit = {},
) {

    // ───────────── 可调参数（探针可改；默认值来自 qinl 实车口径） ─────────────

    /** 建链总预算。qinl 现场 1~2 s 正常；8 s 是"发了 connectGatt 等回调"的上限。 */
    var connectTimeoutMs: Long = 8_000L

    /** 服务发现补发间隔：到点还在 DISCOVERING 就再发一次 discoverServices。 */
    var discoverRetryAfterMs: Long = 1_200L

    /** 服务发现总预算。 */
    var discoverTimeoutMs: Long = 4_000L

    /** 开通知（CCCD）预算。超时/失败一律重连，不在这里重写。 */
    var subscribeTimeoutMs: Long = 2_000L

    /** 两笔写之间的最小间隔（覆盖上一帧空口重传窗口）。qinl `WRITE_IDLE_MS` = 200 ms。 */
    var writeGapMs: Long = 200L

    /**
     * 就绪后**第一帧**之前的等待。
     *
     * 为什么单独一个常量：CCCD 那笔写还在途中时，Android 框架的 `mDeviceBusy` 仍是 true，
     * 紧接着的第一笔写会被栈直接拒收 —— qinl 现场表现是"每一轮唤醒①都被丢掉"，
     * 车机少叫一嗓子就整轮认证没反应（PLATE_0011 连六次超时）。
     * 认证层的 200ms 间隔是**帧与帧**的节奏，救不了"第一帧"；所以这里必须单独留够。
     */
    var firstWriteDelayMs: Long = 260L

    /** 收到 `onCharacteristicWrite(成功)` 后可以缩短到的间隔（通道确实空了）。 */
    var writeGapAfterCallbackMs: Long = 40L

    /** 栈拒收（`write()` 返回 false）的重试次数与退避序列。qinl：5 次、90/180/360/720/720。 */
    var writeRetryMax: Int = 5
    var writeBackoffMs: LongArray = longArrayOf(90, 180, 360, 720, 720)

    /**
     * 连接态 RSSI 的最小间隔（小米栈有频率限制，个别车机被连续读会掉链）。
     *
     * 2026-12-13（`docs/110` §9.1 实测）：50/50 成功、实际间隔中位 **506 ms**（请求间隔设 500），
     * 所以从 600 收到 500 —— 连接态判据需要 2~3 帧凑趋势，600 ms 会让"3 帧跨 2 s"更吃力。
     */
    var rssiMinIntervalMs: Long = 500L

    /** RSSI 连续失败到这个次数就整个会话停用（退回广播判据）。 */
    var rssiDisableAfterFails: Int = 3

    // ───────────── 状态 ─────────────

    enum class State { IDLE, CONNECTING, DISCOVERING, SUBSCRIBING, READY, CLOSED }

    /** 断开/失败的分类。**探针要原样记录**，不能只记"断了"。 */
    sealed class CloseReason {
        abstract val text: String

        /** 我们主动断（会话收尾）。 */
        object Normal : CloseReason() { override val text = "主动断开" }

        /** 建链/发现/订阅超时。 */
        data class Timeout(val stage: State, val budgetMs: Long) : CloseReason() {
            override val text: String
                get() = "超时（$stage，预算 ${budgetMs}ms）"
        }

        /** 车机/协议栈报的断开状态码（19 = 对端终止；8 = 超时；133 = GATT_ERROR，Android 常见）。 */
        data class Status(val code: Int) : CloseReason() {
            override val text: String
                get() = "断开 status=$code" + when (code) {
                    0 -> "（正常）"
                    8 -> "（连接超时）"
                    19 -> "（对端终止）"
                    133 -> "（GATT_ERROR）"
                    else -> ""
                }
        }

        /** 本地栈直接失败（connectGatt 返回空、服务表为空、CCCD 写失败）。 */
        data class Io(val why: String) : CloseReason() { override val text = "本地失败：$why" }
    }

    enum class SendResult {
        /** 已入队（含"立刻发出"和"排队等待"两种，看 [Stats.writesOk] 变化即可区分）。 */
        QUEUED,
        /** 队列满（上层应当把这当作"本轮没发出去"，不要假装成功）。 */
        REJECTED_BUSY,
        /** 链路还没就绪。 */
        REJECTED_NOT_READY,
    }

    interface Listener {
        /** 服务发现 + CCCD 都成功，可以开始认证/写帧。 */
        fun onReady(at: Long) {}
        /** 收到车机通知（原始分片，组装在 [BleFrameCodec.Assembler]）。 */
        fun onNotify(data: ByteArray, at: Long) {}
        /** 链路结束（**只会回调一次**）。 */
        fun onClosed(reason: CloseReason, at: Long) {}
        /** 某一帧重试用尽仍写不出去（业务层要据此判定"这条指令没发出去"）。 */
        fun onWriteFailed(frame: ByteArray, why: String, at: Long) {}

        /**
         * 连接态 RSSI 回调（`readRemoteRssi` 的结果，`docs/110` §6）。
         *
         * 【为什么必须转发上来】设备被连上后**会停止广播**（实测 12-13：连接后广播 0 条），
         * 连接期间唯一的信号来源就是这条。上层要把它当"收到一帧信号"喂给状态机，
         * 否则 20 s 后状态机会判"人走远"并就地把车锁了 —— 人正在往车走，车却锁了。
         *
         * @param rssi 读数；[ok]=false 时无意义（本次作废，上层回落广播口径）
         */
        fun onRssi(rssi: Int, ok: Boolean, at: Long) {}
    }

    var listener: Listener? = null

    var state: State = State.IDLE
        private set

    private var lastNow = 0L
    private var userClosing = false

    private var connectAt = 0L
    private var discoverAt = 0L
    private var subscribeAt = 0L
    private var discoverTries = 0

    private val queue = ArrayDeque<ByteArray>()
    private var channelFreeAt = 0L
    private var backoffUntil = 0L
    private var retries = 0

    private var lastRssiAt = 0L
    private var rssiFails = 0
    private var rssiDisabled = false

    private var closeReason: CloseReason? = null

    /** 探针/排障用的计数。**不要**把它们当业务判据。 */
    class Stats {
        var connects = 0
        var notifyFrames = 0
        var notifyBytes = 0
        var writesOk = 0
        var writeRejected = 0
        var writesDropped = 0
        var writeCallbacks = 0
        var writeCallbackFails = 0
        var rssiRequests = 0
        var rssiOk = 0
        var rssiFails = 0
        var lastRssi = Int.MIN_VALUE
        var readyAt = 0L
        var closeAt = 0L

        override fun toString(): String =
            "连接=$connects 通知=${notifyFrames}帧/${notifyBytes}B 写成功=$writesOk " +
                "栈拒收=$writeRejected 丢弃=$writesDropped 写回调=$writeCallbacks(失败=$writeCallbackFails) " +
                "RSSI=${rssiRequests}次(成功=$rssiOk 失败=$rssiFails 最近=$lastRssi)"
    }

    val stats = Stats()

    val isReady: Boolean get() = state == State.READY

    val closedReason: CloseReason? get() = closeReason

    // ───────────── 生命周期 ─────────────

    /** 开始建链。已在活动中返回 false（车机单连接，第二条会冲掉第一条的认证）。 */
    fun start(now: Long): Boolean {
        if (state != State.IDLE) {
            log("建链被拒：当前状态=$state（车机单连接，必须等前一条结束）")
            return false
        }
        lastNow = now
        state = State.CONNECTING
        connectAt = now
        stats.connects++
        if (!io.connect()) {
            fail(CloseReason.Io("connect() 返回 false（适配器不可用/已有关闭中的连接）"), now)
            return false
        }
        log("建链开始（autoConnect 必须为 false）")
        return true
    }

    /**
     * 推进心跳：超时判定 + 服务发现补发 + 写队列推进。
     *
     * 调用节奏建议 200~500 ms（与 qinl 的轮询同量级；ACI 的写入间隔由内部计时保证，
     * 不依赖这个调用频率）。
     */
    fun tick(now: Long) {
        lastNow = now
        when (state) {
            State.CONNECTING -> {
                if (now - connectAt > connectTimeoutMs) {
                    fail(CloseReason.Timeout(State.CONNECTING, connectTimeoutMs), now)
                }
            }
            State.DISCOVERING -> {
                val elapsed = now - discoverAt
                if (discoverTries < 2 && elapsed >= discoverRetryAfterMs) {
                    discoverTries++
                    log("服务发现无回调，补发一次 discoverServices（第 $discoverTries 次）")
                    if (!io.discover()) {
                        // 补发失败不代表链路死，继续等原预算
                        log("补发 discoverServices 返回 false")
                    }
                }
                if (now - connectAt > connectTimeoutMs + discoverTimeoutMs) {
                    fail(CloseReason.Timeout(State.DISCOVERING, discoverTimeoutMs), now)
                }
            }
            State.SUBSCRIBING -> {
                if (now - subscribeAt > subscribeTimeoutMs) {
                    fail(CloseReason.Io("CCCD 写超时（必须重连，不能重写）"), now)
                }
            }
            State.READY -> flush(now)
            State.IDLE, State.CLOSED -> Unit
        }
    }

    /** 入队一帧（20B 整帧）。返回结果要如实往上报，别把 QUEUED 当"已执行"。 */
    fun send(frame: ByteArray, now: Long): SendResult {
        lastNow = now
        if (state != State.READY) return SendResult.REJECTED_NOT_READY
        if (queue.size >= MAX_QUEUE) {
            log("写队列满（${queue.size}），本帧拒绝入队")
            return SendResult.REJECTED_BUSY
        }
        queue.addLast(frame)
        flush(now)
        return SendResult.QUEUED
    }

    /** 主动收尾。之后不再有任何回调（[Listener.onClosed] 只发一次）。 */
    fun close(now: Long, reason: CloseReason = CloseReason.Normal) {
        lastNow = now
        if (state == State.CLOSED) return
        userClosing = true
        terminate(reason, now)
    }

    /** 认证期提连接优先级（HIGH）。实现方不支持时返回 false，不影响主流程。 */
    fun raisePriority(): Boolean {
        val ok = try { io.raisePriority() } catch (_: Throwable) { false }
        log("连接优先级 → HIGH（认证期）｜request=$ok")
        return ok
    }

    /** 认证完成降回 BALANCED（qinl 同款：LIVE 后不保持 HIGH，避免 RSSI 轮询被拒）。 */
    fun relaxPriority(): Boolean {
        val ok = try { io.relaxPriority() } catch (_: Throwable) { false }
        log("连接优先级 → BALANCED（认证完成）｜request=$ok")
        return ok
    }

    fun requestRssi(now: Long): Boolean {
        lastNow = now
        if (state != State.READY) return false
        if (rssiDisabled) return false
        if (lastRssiAt > 0 && now - lastRssiAt < rssiMinIntervalMs) return false
        lastRssiAt = now
        stats.rssiRequests++
        if (!io.readRssi()) {
            // 读失败不掉链是常态；计一次失败，连续失败就整个会话停用
            onRssiFailed()
            return false
        }
        return true
    }

    // ───────────── 传输层回调（由 BleGattIo 实现方调用） ─────────────

    fun onConnected(now: Long) {
        lastNow = now
        if (state != State.CONNECTING) {
            log("忽略连接回调：状态=$state")
            return
        }
        state = State.DISCOVERING
        discoverAt = now
        discoverTries = 1
        log("已连接，开始服务发现")
        // 6.1.18（qinl 3.20.44 同款）：认证期把连接优先级提到 HIGH（interval 7.5~15ms），
        // 服务发现/CCCD/握手往返更快，也降低「连上后久不认证被车机踢」的概率。
        raisePriority()
        if (!io.discover()) {
            fail(CloseReason.Io("discoverServices() 返回 false（服务表可能为空）"), now)
        }
    }

    fun onServicesDiscovered(ok: Boolean, now: Long) {
        lastNow = now
        if (state != State.DISCOVERING) return
        if (!ok) {
            fail(CloseReason.Io("服务发现失败（status≠0）"), now)
            return
        }
        state = State.SUBSCRIBING
        subscribeAt = now
        log("服务发现完成，开始写 CCCD 开通知")
        if (!io.subscribe()) {
            fail(CloseReason.Io("CCCD 写入请求即失败（必须重连）"), now)
        }
    }

    fun onSubscribed(ok: Boolean, now: Long) {
        lastNow = now
        if (state != State.SUBSCRIBING) return
        if (!ok) {
            fail(CloseReason.Io("CCCD 写失败（必须重连，不能重写）"), now)
            return
        }
        state = State.READY
        stats.readyAt = now
        channelFreeAt = now + firstWriteDelayMs
        log("链路就绪（可认证/写帧，首帧等 ${firstWriteDelayMs}ms 避开 CCCD 在途）")
        listener?.onReady(now)
    }

    fun onWriteResult(ok: Boolean, now: Long) {
        lastNow = now
        stats.writeCallbacks++
        if (ok) {
            // 通道确实空了，允许缩短下一帧间隔
            channelFreeAt = now + writeGapAfterCallbackMs
            backoffUntil = 0L
            retries = 0
        } else {
            // NO_RESPONSE 下这条路很少走到；当作"通道忙"处理，下一拍重试
            stats.writeCallbackFails++
            log("写回调失败（status≠0）→ 按通道忙退避")
            backoffUntil = now + nextBackoff()
        }
    }

    fun onNotify(data: ByteArray, now: Long) {
        lastNow = now
        stats.notifyFrames++
        stats.notifyBytes += data.size
        listener?.onNotify(data, now)
    }

    fun onRssi(rssi: Int, ok: Boolean, now: Long) {
        lastNow = now
        if (!ok) {
            onRssiFailed()
            listener?.onRssi(rssi, false, now)
            return
        }
        stats.rssiOk++
        stats.lastRssi = rssi
        listener?.onRssi(rssi, true, now)
    }

    /** 车机或栈报的断开。`userClosing` 已经置位时按主动断开处理。 */
    fun onDisconnected(status: Int, now: Long) {
        lastNow = now
        if (state == State.CLOSED) return
        val reason = if (userClosing) CloseReason.Normal else CloseReason.Status(status)
        terminate(reason, now)
    }

    // ───────────── 内部 ─────────────

    private fun flush(now: Long) {
        if (state != State.READY) return
        if (queue.isEmpty()) return
        if (now < channelFreeAt) return
        if (now < backoffUntil) return
        val frame = queue.first()
        if (io.write(frame)) {
            queue.removeFirst()
            stats.writesOk++
            retries = 0
            backoffUntil = 0L
            channelFreeAt = now + writeGapMs
        } else {
            stats.writeRejected++
            retries++
            if (retries > writeRetryMax) {
                queue.removeFirst()
                stats.writesDropped++
                val why = "栈拒收 ${writeRetryMax + 1} 次仍未写出（通道一直忙）"
                log("写帧失败：$why，丢弃该帧")
                listener?.onWriteFailed(frame, why, now)
                retries = 0
                backoffUntil = 0L
                channelFreeAt = now + writeGapMs
            } else {
                backoffUntil = now + nextBackoff()
                log("写被栈拒收（第 $retries 次），${backoffUntil - now}ms 后重试")
            }
        }
    }

    private fun nextBackoff(): Long {
        val i = (retries - 1).coerceIn(0, writeBackoffMs.size - 1)
        return writeBackoffMs[i]
    }

    private fun onRssiFailed() {
        rssiFails++
        stats.rssiFails++
        if (!rssiDisabled && rssiFails >= rssiDisableAfterFails) {
            rssiDisabled = true
            log("连接态 RSSI 连续 $rssiFails 次失败 → 本会话停用，退回广播判据")
        }
    }

    private fun fail(reason: CloseReason, now: Long) = terminate(reason, now)

    private fun terminate(reason: CloseReason, now: Long) {
        if (state == State.CLOSED) return
        state = State.CLOSED
        closeReason = reason
        stats.closeAt = now
        queue.clear()
        try {
            io.disconnect()
        } catch (_: Throwable) {
            // 断开时的异常不影响结论
        }
        try {
            io.close()
        } catch (_: Throwable) {
        }
        log("链路结束：${reason.text}")
        // 全程统计：排查"车机零应答"时，写成功/写回调/通知帧数/RSSI 是核心证据
        // （写成功但无通知 = 帧出了栈但车机没理；有通知 = 数据在动，看解析）
        log("链路统计：$stats")
        listener?.onClosed(reason, now)
    }

    companion object {
        /** 写队列上限。业务上同一时刻最多一两条指令在飞，8 已经足够。 */
        const val MAX_QUEUE = 8
    }

    /**
     * 抽象传输层。真机实现见 `BleLinkAndroid`（`BluetoothGatt`），回归用假实现。
     *
     * 契约（实现方必须遵守，违反了上层会静默退化）：
     * - [connect] 必须用 `autoConnect=false` + `TRANSPORT_LE`；
     * - [write] 必须用 `WRITE_TYPE_NO_RESPONSE`，返回 false 表示"栈拒收（通道忙）"，**不是**链路断了；
     * - [subscribe] 失败必须让上层重连，**不要在 [subscribe] 内部重写**；
     * - 回调从 Binder 线程直接进来，实现方自己保证顺序（Android 侧是单 Binder 线程）。
     */
    interface BleGattIo {
        fun connect(): Boolean
        fun discover(): Boolean
        fun subscribe(): Boolean
        fun write(chunk: ByteArray): Boolean
        fun readRssi(): Boolean
        fun disconnect()
        fun close()

        /** 6.1.18：连接优先级 HIGH（认证期）。默认不实现（回归假实现可忽略）。 */
        fun raisePriority(): Boolean = false

        /** 6.1.18：认证完成降回 BALANCED。 */
        fun relaxPriority(): Boolean = false
    }
}
