package com.bydhooker.autostart.ble.legacy

import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
import com.bydhooker.autostart.ble.BleCalibration
import com.bydhooker.autostart.ble.BleFrameCodec
import com.bydhooker.autostart.ble.BleLink
import com.bydhooker.autostart.ble.flow.BleGates
import com.bydhooker.autostart.ble.flow.BleIslands
import com.bydhooker.autostart.ble.flow.DoorPowerFlow
import com.bydhooker.autostart.ble.flow.LeaveCheckFlow
import com.bydhooker.autostart.ble.flow.LeaveLockFlow
import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.hook.ble.BleCarBt
import com.bydhooker.autostart.hook.ble.LeaveExitFallback

/**
 * legacy 族的**直连探针会话**（跑在模块 App 进程）。
 *
 * 【这一趟的目的不是"能控车"，是"拿到车机的真实应答字节"】
 * 2026-12-10 已知事实：
 * - 本车 legacy 族（云端 proto=0/0，pwd 28 hex，无 dk）；
 * - so 的握手帧造帧函数注册**不稳定**（01:15 那轮 17/17 全可造 / 01:33 那轮全挂），
 *   所以 [LegacyJniFrames] 逐项撞重载；6.1.13 起不再发软件兜底帧（车机不认）；
 * - so 控车帧 `createCtrlCmdFrameWithUserInfo(byte, uid11, pwdHex)` 实测可造且随 cmd 变化
 *   （userId 传认证实际用过的车主号，qinl 3.21.48 实锤；"10" 只是当年探测的占位值）。
 *
 * 流程：建链 → 唤醒×2 → 版本 → KA → UserId → Pwd（[LegacyAuthFsm] 驱动）→
 * 握手通过后发控车帧 → 全程逐帧记录（hex 进探针 CSV）。
 *
 * 【为什么不用 BleCmdTracker】它判证据靠 DK 族的状态帧（0x32 锁位/0x36 档位），
 * legacy 协议的车况帧类型与偏移都未实测 —— 第一趟硬套会得到一片"无证据"假结论。
 * 所以这里只做**超时观察**：控车帧发出去后把窗口内的每个应答帧原样记下来，判码留给人工。
 *
 * 【安全】握手帧全部是无损帧；控车帧只在人按键时下发。闸门不在此层（探针要测车机行为）。
 */
class LegacyDirectProbe(
    private val frames: LegacyAuthFsm.Frames,
    private val framesReport: () -> String,
    private val log: (String) -> Unit,
) : BleLink.Listener {

    class Config(
        val phone: String,
        val pwd: String,
        /**
         * pwd **只有材料这一把**（就是这个 `pwd` 字段）。
         *
         * ★ 2026-12-11 16:53 实车定案（`legacy.txt` + `events.log` 同日互证）：
         * - 材料 pwd 那几轮：控车回执 `结果=1`，**车真的动了**（门位 0x29/0x20 → 落锁 0x00）；
         * - `md5(登录密码)[0:14]` 那几轮：认证阶段就 `isUserInfoAuthPass=41` 被拒。
         *
         * 所以 md5 **不是备选、是错的**，已彻底移除 —— 连同「自动换候选」与页面上的切换按钮。
         * 历史那套不只是无效：它会在控车成功后 3.5s 自己切到 md5、重认证拿 41、
         * 把已经成功的会话打成 FAIL（16:53:25 成功 → 16:54:19 FAIL 就是这么来的）。
         */
        /** 控车动作码（legacy 族；与 DK 同表：解锁 05 / 锁车 07 / 上电 02）。 */
        val ctrlCmdUnlock: Int = 0x05,
        val ctrlCmdLock: Int = 0x07,
        /** 控车观察窗：发帧后记录多久之内的所有应答。 */
        val ctrlObserveMs: Long = 12_000L,
        /**
         * 控车帧第 2 参 `userId` —— **就是 11 位手机号**（2026-12-11 反编译定案）。
         *
         * 12-10 我曾据 qinl 源码一句注释「userId 传 "10"」把默认值改成 "10"，
         * **那是错的，已回滚**。反编译 qinl 3.21.26 的 `LegacyBleFrames.uidCandidates()`
         * （dex2.txt 0e246c）看得清清楚楚，候选只有三类，且**每一类都要求 11 位**：
         * ```
         * 1. CredentialManager.get("ble_watch_phone")  → okPhone11() 才收
         * 2. watchPhoneCands()                         → 同样只收 11 位
         * 3. CredentialManager.get("byd_username")     → 同样只收 11 位
         * 4. 三类全空才退化：取 "ble_watch_user_id" 前 11 位当 superId 切片，
         *    且自己注明「本车实测预期 code=40」—— 即退化会拿到错误码。
         * ```
         * 控车调用点是 `resolveLoginCandidates().first.firstOrNull()`，也就是上面第一个手机号。
         * 所以这里留空、由 `ifEmpty { phone }` 落到手机号，正是 qinl 的行为。
         *
         * 佐证：探针 `ctrlUserMatrix` 证明 userId 确实进密文（四种取值四种帧），
         * 但"进密文"不等于"该传别的值"—— qinl 传的也是手机号。
         */
        val ctrlUserId: String = "",
        /**
         * 解锁后到下发上电的**开门检测窗口**（`docs/110` §4.4）。6.1.16 起由 [LegacyNear]
         * 从设置页「等待窗口」滑块（`ConfigStore.windowSeconds`，10~120 s）算好传进来；
         * 探针页仍用默认 60 s。窗口内每秒**读缓存**门位（不主动 GATT read），门开即单发上电。
         */
        val doorWindowMs: Long = 60_000L,
        /**
         * 连接态判离开的阈值 **B**（连接口径，`docs/110` §6.3）。由 [LegacyNear] 在 attach 时
         * 从 `BleConfig.leaveBFor(enter)` 算好传进来 —— 探针这层不碰屏幕状态/口袋阈值。
         */
        val leaveB: Int = -75,
        /** 判离开的逐帧回弹容差（dB）。 */
        val leaveTrendTolDb: Int = BridgeContract.BLE_LEAVE_TREND_TOLERANCE_DB,
    )

    /** 本条会话的**目的**（`docs/110` §4.1 / §5.1）。认证通过后按它决定停在哪个相位。 */
    enum class Intent {
        /** 探针/手动控车：认证通过即 READY，等指令。 */
        COMMAND,

        /** **预热**：认证通过即 WARMING，不发任何控车帧，等连接态 RSSI 达 enter。 */
        WARM,

        /** **离开确认**：认证通过即 LEAVE_CHECK，等 3 帧递减趋势。 */
        LEAVE,

        /**
         * **云端兜底解锁后的本地重连**（6.1.25）：解锁/上电指令已由云端发出，
         * 认证通过**不再发本地控车帧**，直接进入门窗口（`UNLOCKED`）：
         *  · M1：等本地状态帧主驾门开 → 云端上电（`RUNENGINENODRIVE`）→ 本地复核 `powerGear==3`；
         *  · M2：云端上电由 `BleLocalExec` 按解锁完成间隔发出，进入后等本地复核 `powerGear==3`。
         * 状态（门位/档位/电源）全部走本地状态帧，不用云端取帧。
         */
        CLOUD,
    }

    /** 每条原始记录（探针导出用）。 */
    class Record(val at: Long, val dir: String, val tag: String, val hex: String)

    enum class Phase {
        IDLE, LINKING, AUTHING, READY, ACTING, FAIL,

        /**
         * **预热态**（`docs/110` §2）：已建连、已认证、已订阅，但尚未达到解锁条件。
         * 不设信号阈值 —— 认出本车广播就建连。最长存活 [WARM_WINDOW_MS]，
         * 到点未达条件就断开、进入冷却。
         */
        WARMING,

        /**
         * **已解锁 + 开门检测窗口**（§4.4）：解锁回执确认后进入，每秒读缓存门位，
         * 主驾门开 → 单发上电；`powerGear==3` 或窗口到 → 断连。
         */
        UNLOCKED,

        /**
         * **离开确认**（§5.1）：维护最近 3 条链路 RSSI，均 < B、跨度 ≥2 s、逐帧递减
         * 三条同时成立才落锁。
         */
        LEAVE_CHECK,

        /**
         * **仅保持连接取 RSSI**（6.3.7，用户拍板）：预热握手单次 9 s 超时后不重试、不断链、
         * 不进冷却，停在 LINK_ONLY 保持 GATT + 500 ms 连接态 RSSI（接近判定照常），
         * 不订阅状态帧。保持 [LINK_ONLY_MS]（60 s），期间云端解锁受理（M1 开窗 / M2 上电复核）
         * 则顺延到窗口/复核结束；到点断链并由上层进入「预热抑制」。
         */
        LINK_ONLY,
    }

    var phase: Phase = Phase.IDLE
        private set

    val records = ArrayList<Record>()
    var authOutcome: LegacyAuthFsm.Outcome? = null
        private set
    var ctrlNote: String? = null
        private set
    var authOk = false
        private set

    // ───────────── 状态帧（订阅后车机连推）─────────────
    //
    // 车机**不会主动推**车况：qinl 源码原文「认证通过后自动订阅车况帧，车机按 interval 连推
    // —— 档位、启动熄火、车门、锁态全在帧里。这是车况实时反馈的根」。
    // 这解释了我们历次 report 的「0x23/0x28/0x32/0x36 一帧都没来」：不是不推，是没订。

    /** 最近一次状态帧里的电源挡位（-1=未知；3=已上电）。 */
    @Volatile
    var lastPowerGear: Int = -1
        private set

    /** 最近一次状态帧里的档位态（-1=未知；1=P 2=R 3=N 4=D）。 */
    @Volatile
    var lastGearState: Int = -1
        private set

    private var stateFrameAt = 0L
    private var stateRx = 0

    // ── 状态订阅续订（6.1.14，对齐 qinl STATE_SUB_AT）──
    // 10:36 实证：只发一轮订阅时车机只推 ~20s（0x23 从 10:36:00 推到 10:36:20 就停），
    // 60s 门窗口的后 40s 全是盲区（用户开门在 10:36:2x，根本没收到状态帧 → 没上电）。
    // qinl 的订阅不是一次性的：0.8/12/45/150/300s 五轮续订，interval 4/5 交替。
    private var subDone = 0          // 已发轮数（下一轮 = subDone + 1）
    private var subBaseAt = 0L       // 认证通过时刻（节拍基准）
    private var subNextAt = 0L       // 下一轮续订时刻（0 = 无待办）

    /**
     * 每种状态帧上一次的**语义签名**（6.1.19 起不再比整帧 hex）。
     * 0x23 的 pl[8..] 是每帧都变的滚动字段，整帧 hex 比较会让 changed 恒真→每帧一行刷爆日志；
     * 这里只记语义字段，只有语义变化才留全字段+hex。
     */
    private val lastStateSig = HashMap<Int, String>()

    // ───────────── 靠近解锁：预热 / 窗口 / 离开（`docs/110`）─────────────

    /** 本会话目的；认证通过后据此决定停在哪个相位。 */
    private var intent: Intent = Intent.COMMAND

    /** 主动/被动断开的时刻（0 = 从未断过）。`LegacyNear` 用它算断连冷却。 */
    @Volatile
    var closedAt: Long = 0L
        private set

    private var warmDeadline = 0L

    /** 6.3.7：LINK_ONLY 保持连接截止（elapsedRealtime；0=不在 LINK_ONLY）。 */
    private var linkOnlyDeadline = 0L

    /**
     * 6.3.7：LINK_ONLY 结束（超时断链 / 被车机踢断）且**云端未受理**时回调 → 上层进入预热抑制。
     * 由 [com.bydhooker.autostart.ble.direct.LegacyNear] 注入（→ `BleFlow.suppressWarm`）。
     */
    var onLinkOnlyEnded: ((String) -> Unit)? = null

    /** 6.3.7：本会话是否以 LINK_ONLY 结束（上层据此跳过 60 s 断连冷却，改由预热抑制接管）。 */
    @Volatile
    var endedFromLinkOnly = false
        private set

    /** 建连→认证的硬上限时刻（6.1.10）；0=未设。见 [CONNECT_DEADLINE_MS]。 */
    private var connectDeadline = 0L

    /**
     * **解锁指令是否真的下发过**（6.1.11，用户 2026-12-14 口径）。
     *
     * 常驻离开检查只在它为 true 时生效 —— 「只是预热、没下发解锁指令」的连接上
     * 不做自动落锁（人只是路过/预热，车还锁着，锁没有意义）。命中被闸门拦下
     * （accepted=true 但没发帧）时它保持 false，行为与口径一致。
     */
    @Volatile
    var unlockDispatched = false
        private set

    /**
     * 生产链自动行为开关（6.1.12 起含两件事）：① 常驻离开检查（6.1.11）；
     * ② 下电指令后 1s 自动跟关窗（6.1.12）。
     * 生产链（[com.bydhooker.autostart.ble.direct.LegacyNear]）置 true；
     * 探针页不置（诊断工具不该自己锁车/关窗）。
     */
    @Volatile
    var prodAuto = false

    /**
     * 6.1.30：M1 云端兜底 —— 门窗口截止（elapsedRealtime；0=未注入）。
     * 引擎只负责把受理时刻的截止转交给共享 [DoorPowerFlow]；窗口打开/到期/上电全在控制器里。
     */
    private var cloudWindowDeadlineOverride = 0L

    /** 6.1.30：注入云端受理时刻算出的门窗口截止（见 [cloudWindowDeadlineOverride]）。 */
    fun setCloudWindowDeadline(deadlineElapsed: Long) {
        cloudWindowDeadlineOverride = deadlineElapsed
    }

    /** 主驾门位（null = 未知）。来自 0x23 / 0x28 的车门位图，口径见 [BleCalibration]。 */
    @Volatile
    private var doorOpenCache: Boolean? = null

    /** 最近一次门位原始字节（日志用）。 */
    @Volatile
    private var doorRaw: Int = -1

    /** 最近一次下发的控车指令（用于识别解锁回执）。 */
    private var ctrlCmd = 0

    /** 解锁下发的墙钟时刻（UNLOCK_SEND 时记；UNLOCK_OK 的 elapsed 用）。 */
    private var unlockSentWall = 0L

    // ───────────── 6.1.32：共享业务控制器（门窗口/上电 + 离车落锁链，唯一一份在 ble/flow）─────────────
    /** 落锁链在等 0x24 回执时的回调（由 [LeaveLockFlow.Host.sendLock] 登记，onNotify 0x24 触发）。 */
    private var leaveLockAckSink: ((Boolean, Int, String, Long) -> Unit)? = null

    private val doorPower = DoorPowerFlow(object : DoorPowerFlow.Host {
        override fun powerGear(now: Long): Int = powerGearFresh(now)
        override fun doorOpen(now: Long): Boolean? = driverDoorOpen(now)
        override fun doorRawText(): String = if (doorRaw < 0) "未知" else "0x" + h2(doorRaw)
        override fun btConnected(): Boolean = try {
            BleCarBt.connected()
        } catch (_: Throwable) {
            false
        }

        override fun hasPowerExecutor(): Boolean = onPowerRequest != null
        override fun requestCloudPower(why: String, onAccepted: (Boolean) -> Unit) {
            onPowerRequest?.invoke(why) { accepted -> onAccepted(accepted) }
        }

        override fun scheduleClose(now: Long, delayMs: Long) {
            closeAt = now + delayMs
        }

        override fun closeNow(now: Long) {
            this@LegacyDirectProbe.closeNow(now)
        }

        override fun log(msg: String) {
            this@LegacyDirectProbe.log(msg)
        }
    })

    private val leaveLock = LeaveLockFlow(object : LeaveLockFlow.Host {
        override fun powerGear(now: Long): Int = powerGearFresh(now)
        override fun lastStateFrameAt(now: Long): Long = stateFrameAt
        override fun sendOff(now: Long): Boolean = writeCmd(BleFrameCodec.Cmd.AC_OFF, now)
        override fun sendLock(
            now: Long,
            onResult: (ok: Boolean, result: Int, evidence: String, at: Long) -> Unit,
        ): Boolean {
            val ok = writeCmd(BleFrameCodec.Cmd.LOCK, now)
            if (ok) leaveLockAckSink = onResult
            return ok
        }

        override fun sendCloseWindow(now: Long) {
            writeCmd(BleFrameCodec.Cmd.CLOSE_WINDOW, now)
        }

        override fun scheduleClose(now: Long, delayMs: Long) {
            closeAt = now + delayMs
        }

        override fun markAttempted(why: String) {
            try {
                com.bydhooker.autostart.hook.ble.BleAutoLock.markAttempted(why)
            } catch (_: Throwable) {
            }
        }

        override fun onLocked() {
            try {
                com.bydhooker.autostart.core.BleHitDetector.onLocked()
            } catch (_: Throwable) {
            }
        }

        override fun notifyLeaveCloud(why: String) {
            this@LegacyDirectProbe.notifyLeaveCloud(why)
        }

        override fun log(msg: String) {
            this@LegacyDirectProbe.log(msg)
        }
    })

    /**
     * 6.1.33：离开确认（LEAVE_CHECK）共享控制器 —— 窗口/三帧递减趋势/安静期/门禁/云端兜底一次通知
     * 统一在 `ble/flow/LeaveCheckFlow`（legacy 与 DK 同一份）；探针只负责相位与收发。
     */
    private val leaveCheck = LeaveCheckFlow(object : LeaveCheckFlow.Host {
        override fun log(msg: String) {
            this@LegacyDirectProbe.log(msg)
        }

        override fun localPowerGear(now: Long): Int = powerGearFresh(now)

        override fun leaveB(): Int? = cfg?.leaveB

        override fun trendTolDb(): Int = cfg?.leaveTrendTolDb ?: 1

        override fun startLeaveLock(now: Long, wantOff: Boolean): Boolean =
            leaveLock.start(now, wantOff)

        override fun scheduleClose(now: Long, delayMs: Long) {
            closeAt = now + delayMs
        }

        override fun closeNow(now: Long) {
            this@LegacyDirectProbe.closeNow(now)
        }

        override fun notifyLeaveCloud(why: String) {
            this@LegacyDirectProbe.notifyLeaveCloud(why)
        }
    })

    /** 云端上电已发出（M2 云端兜底）：交共享门窗口控制器复核 `powerGear==3`。 */
    fun markCloudPowerSent(at: Long) {
        doorPower.markCloudPowerSent(at)
    }

    /** 云端上电未受理/失败：取消本地复核等待（岛已由 sendStart 报 FAIL）。 */
    fun clearCloudPowerSent(why: String) {
        doorPower.clearCloudPowerSent(why)
    }

    // ───────────── 收帧日志的限流账本（2026-12-14）─────────────
    //
    // 【为什么要有】07:53 那次通勤，蓝牙段 2248 行里 **1451 行（64.5%）** 是同一帧打的两遍
    // 完整 hex（`<< car 20B …` + `<< car（握手后应答）…`），256 KB 只够存 17.5 分钟，
    // 结果把"状态机怎么会卡在 TRIGGERED"那段整段裁掉，白查两小时。
    //
    // 现在的口径（**日志必须可信，省略必须自报**）：
    // · 我方发出（`>>`）与控车回执（0x24）与握手阶段的帧：**全留**；
    // · 状态帧（0x23/0x28/0x32/0x36）：同类型每 [RX_LOG_GAP_MS] 或每 [RX_LOG_MAX_FRAMES] 帧留 1 行；
    // · 每隔 [RX_FLUSH_MS] 打一行 `收帧统计`，写明**省略了多少行**——
    //   这样"日志里没看到某帧"永远能分清是"没收到"还是"被限流了"。
    private val rxCount = HashMap<Int, Int>()
    private var rxLogged = 0
    private var rxTrimmed = 0
    private var lastRxLogAt = 0L
    private var lastRxFlushAt = 0L

    /** 本会话已见过的车机帧类型（只用来打"首次出现"那一行摘要）。 */
    private val typeSeen = HashSet<Int>()

    /** 门位口径（`doorOpenMask` / 置位=开）。默认值即实测值，见 `BleCalibration`。 */
    var calib: BleCalibration = BleCalibration.DEFAULT

    /**
     * 收到一条**成功的连接态 RSSI** 时回调（`docs/110` §6.2 的"喂信号"）。
     *
     * 只给 rssi，不给时刻：探针走的是 `elapsedRealtime`（[com.bydhooker.autostart.ble.direct.BleDirect]
     * 的 ticker 时钟），而状态机走 `currentTimeMillis`。混用会把断帧计时算成负数，所以由
     * [com.bydhooker.autostart.ble.direct.LegacyNear] 自己取墙钟再喂。
     */
    var onLinkSignal: ((Int) -> Unit)? = null

    /**
     * LEAVE_CHECK 期间链路断了（`docs/110` §5.3）：视为已离开，但**仍需过其他保护判据**，
     * 所以这里只通知上层走云端落锁 + 复核，不在探针里发帧。
     */
    var onLeaveLinkLost: ((String) -> Unit)? = null

    /**
     * 请求**云端上电**（`RUNENGINENODRIVE`）—— 6.1.6 起生产上电不再发本地帧
     * （qinl 3.24.18 + 12:28 实车：legacy 车机不认 0x02；云端是唯一能达成上电的通道）。
     *
     * 由 [LegacyNear] 注入 `BleLocalExec.cloudPowerOn`；回调参数 = 云端是否受理（code==0）。
     * 探针页（不注入）时为 null：门开只记日志，不发任何东西 —— 探针的手动按钮照旧发本地帧。
     */
    var onPowerRequest: ((String, java.util.function.Consumer<Boolean>) -> Unit)? = null

    /**
     * 档位态（带新鲜度）。超时或从没收到过 → -1（未知）。
     *
     * 判据用途：**只有 P(1) 算停稳**，R(2)/N(3)/D(4) 一律不解锁
     * （2026-12-13 用户口径：N 也算在行驶 —— 等红灯挂 N、坡上溜车、被拖车都可能）。
     * 这是本地"车速判据"的替代品，不需要云端、不需要唤醒等 12 秒。
     */
    fun gearStateFresh(now: Long): Int =
        if (lastGearState >= 0 && stateFrameAt > 0 && now - stateFrameAt <= STATE_FRESH_MS) {
            lastGearState
        } else {
            -1
        }

    /** 电源挡位（带新鲜度）；-1 = 未知。 */
    fun powerGearFresh(now: Long): Int =
        if (lastPowerGear >= 0 && stateFrameAt > 0 && now - stateFrameAt <= STATE_FRESH_MS) {
            lastPowerGear
        } else {
            -1
        }

    private var link: BleLink? = null
    private var fsm: LegacyAuthFsm? = null
    private var assembler = LegacyAssembler()
    private var cfg: Config? = null
    private var lastNow = 0L
    private var ctrlDeadline = 0L
    private var acting = false
    /** 握手同连接重试：已试次数 / 下次重试时刻（0=无待办）。 */
    private var retries = 0
    private var retryAt = 0L

    /** 最后一次握手成功的时刻（控车前的会话新鲜度基准）。 */
    private var authOkAt = 0L

    /** 因会话过期而挂起的控车指令（0=无）：重认证通过后自动补发。 */
    private var pendingCtrl = 0
    private var pendingCtrlAt = 0L

    /** 生效的 pwd（28 字符 hex）—— 只有一个来源：材料。 */
    val currentPwd: String
        get() = cfg?.pwd.orEmpty()

    /** pwd 来源标签（固定「材料」；字段保留是为了日志/界面文案不用改）。 */
    val currentPwdFrom: String
        get() = "材料"

    /**
     * ~~控车发出一把 pwd 之后，若还有没试过的候选，就安排过几秒用下一把再发一次~~
     *
     * ★ 2026-12-11 删除（16:53 实车定案）：md5 候选是错的（认证恒 41），
     * 而"自动重发"会在成功后 3.5s 把会话切到 md5 → 重认证失败 → 阶段 FAIL。
     * 车已经动了，却因为自己切了一把坏钥匙把状态打回失败 —— 纯自伤。
     * 现在 pwd 只有材料一把，这个调度器没有任何存在意义，整块移除。
     */

    /**
     * ~~切到下一个 pwd 候选并重认证~~ —— 已移除（2026-12-11）。
     *
     * 曾经的逻辑：车不动时手动换「md5(登录密码)」再试。
     * 16:53 实车证明 md5 那把在认证阶段就被车机拒（41），从来没有一次通过；
     * 而材料那把一旦认证通过 + 控车回执 `结果=1`，车就会动。
     * 所以这里不存在"该换一把"的场景，保留一个永远失败的切换入口只会误导排查。
     */

    companion object {
        /**
         * 会话时效上限。超过它就重认证再控车。
         *
         * 依据（19:46 实车）：握手后 629.6s 发的解锁，车机回 `0x24 结果=1` 却不动车。
         * 取 45s 是保守值：qinl 的会话保持也是"几十秒级"，而重认证一次只要 1.2~1.8s，
         * 探针场景完全不心疼这点时间。
         */
        private const val SESSION_MAX_MS = 45_000L

        /**
         * 重认证等待上限：超时就把挂起的控车作废并说明原因（不让用户干等）。
         * 6.1.23：12 s → 24 s。握手 3 次尝试（6.5 s × 3）+ 两次 1.5 s 间隔 ≈ 22.5 s，
         * 12 s 会在第 2 次重试跑到一半时把挂起解锁作废（12-16 15:14 实证只跑了 1.5 次）。
         * 6.2.6：24 s → 36 s。单次版本等待 6 s → 9 s 后，3 次尝试 + 2×1.5 s 间隔 ≈ 30 s
         * （12-19 19:48 实测 3×6 s 合计约 23 s，含启动/收尾开销），留 6 s 余量再作废挂起控车。
         */
        private const val REAUTH_WAIT_MS = 36_000L

        /**
         * **建连→认证** 的硬上限（6.1.10，docs/111 §17）：超过它还没认证通过就拆链。
         *
         * 防僵尸连接的兜底：认证失败拆链（[onNotify] FAIL 分支）是主路，这里是"握手卡死/
         * FSM 超时失灵"时的最后防线 —— 18:51 实证一条认证失败的连接活了 39 分钟
         * （FAIL 相位无拆除逻辑 + RSSI 轮询把 GATT 一直喂活）。
         */
        private const val CONNECT_DEADLINE_MS = 90_000L

        /**
         * 6.3.7：预热握手失败后的 **LINK_ONLY 保持连接时长**（用户拍板 1 分钟）。
         * 与 [BridgeContract.BLE_WARM_LINK_ONLY_MS] 同值；窗口/上电复核可顺延（见 linkOnlyDeadlineNow）。
         */
        private const val LINK_ONLY_MS = BridgeContract.BLE_WARM_LINK_ONLY_MS

        /**
         * 状态订阅续订节拍（ms，从认证通过起算）—— qinl STATE_SUB_AT 原样照搬：
         * 0.8 / 12 / 45 / 150 / 300 s 五轮；interval 在 4/5 之间交替（qinl 官方 mp.B() 同款）。
         */
        private val STATE_SUB_AT = longArrayOf(800L, 12_000L, 45_000L, 150_000L, 300_000L)
        private const val STATE_SUB_INTERVAL_LO = 4
        private const val STATE_SUB_INTERVAL_HI = 5

        /** 状态帧新鲜度上限：超过就当"未知"（未知放行，与 docs/67 U4 同口径）。 */
        private const val STATE_FRESH_MS = 30_000L

        /** 状态帧逐帧 hex 的最小间隔（同一帧类型）。 */
        private const val RX_LOG_GAP_MS = 2_000L

        /** 状态帧逐帧 hex 的窗口内最大行数（密集推送时的第二道闸）。 */
        private const val RX_LOG_MAX_FRAMES = 10

        /** `收帧统计` 汇总间隔：日志里必须周期性交代"省略了多少"。 */
        private const val RX_FLUSH_MS = 10_000L
    }

    /**
     * 连接级重连（133 = Android GATT_ERROR，栈抽风/车不在可连接态，重试是标准解法，
     * qinl 同款）。[relink] 由 runner 提供：新建一条 BleLink（旧 client 必须丢弃）。
     * 最多 3 次，间隔 2 秒，tick 驱动。
     */
    var relink: ((Long) -> BleLink?)? = null
    private var relinkAttempts = 0
    private var relinkAt = 0L

    fun attach(link: BleLink, cfg: Config, now: Long, intent: Intent = Intent.COMMAND) {
        this.link = link
        link.listener = this
        this.cfg = cfg
        this.intent = intent
        lastNow = now
        assembler = LegacyAssembler()
        retries = 0
        retryAt = 0
        relinkAttempts = 0
        relinkAt = 0
        authOkAt = 0
        pendingCtrl = 0
        closedAt = 0L
        warmDeadline = 0L
        linkOnlyDeadline = 0L
        endedFromLinkOnly = false
        cloudWindowDeadlineOverride = 0L
        connectDeadline = now + CONNECT_DEADLINE_MS
        unlockDispatched = false
        doorPower.reset()
        leaveLock.reset()
        leaveCheck.reset()
        leaveLockAckSink = null
        unlockSentWall = 0L
        subDone = 0
        subBaseAt = 0L
        subNextAt = 0L
        lastStateSig.clear()
        // 6.4.9（docs/150）：连接态 RSSI 按会话清账（onClosed 用它判断本轮有没有拿到连接态）
        lastLinkRssi = Int.MIN_VALUE
        rssiRx = 0
        lastRssiAt = 0L
        ctrlCmd = 0
        doorOpenCache = null
        doorRaw = -1
        // 收帧账本按会话清零：新会话的"首次出现"摘要才有意义
        rxCount.clear()
        typeSeen.clear()
        rxLogged = 0
        rxTrimmed = 0
        lastRxLogAt = 0L
        lastRxFlushAt = 0L
        setPhase(Phase.LINKING)
        log("legacy 会话开始")
        // ★ 2026-12-10 修复（09:18 三轮实测 0 帧、无任何连接日志的根因）：
        //   attach 只挂了 listener，从不发起 GATT 连接 —— DK 生产侧是
        //   BleSessionManager:399 的 l.start(now)。漏了这行，链路永远停在 LINKING，
        //   控车按钮自然一直"握手未通过或链路未就绪"。
        if (!link.start(now)) {
            log("建链没发出去（状态/适配器问题，详见上一条日志）→ 会话终止")
            setPhase(Phase.FAIL)
        }
    }

    fun detach() {
        // ★ 2026-12-10：先关链接再置空 —— 车机是单连接，旧 GATT 不关，
        //   下一轮 connectGatt 会被车机冲掉/拿空服务表（BleLinkAndroid.connect
        //   里的注释就是这个坑）。onClosed 回调在置空后才来也没关系，
        //   detach 后不再收事件。
        val l = link
        if (l != null) {
            try {
                l.close(lastNow, BleLink.CloseReason.Normal)
            } catch (_: Throwable) {
            }
        }
        if (closedAt == 0L) closedAt = lastNow
        link = null
        fsm = null
        acting = false
        relinkAt = 0
        leaveLock.clearOnDetach()
        leaveCheck.onSessionClosed()
        leaveLockAckSink = null
        setPhase(Phase.IDLE)
    }

    /**
     * 会话已经彻底没用：**链路没了或已 CLOSED**，且不在重连退避中。`LegacyNear` 据此回收并起冷却。
     *
     * 注意要把 `link != null 但 state == CLOSED` 也算死 —— `attach` 里 `link.start()` 失败时
     * 相位会落 FAIL，但字段还挂着那条已经关掉的链路；只看 `link == null` 会永远不回收。
     */
    fun isDead(): Boolean =
        (link == null || link?.state == BleLink.State.CLOSED) && relinkAt == 0L &&
            (phase == Phase.FAIL || phase == Phase.IDLE || phase == Phase.READY)

    /** 主驾门是否开（null = 未知 / 缓存超龄）。读缓存，不主动 GATT read（`docs/110` §4.5）。 */
    fun driverDoorOpen(now: Long, maxAge: Long = 15_000L): Boolean? {
        if (stateFrameAt == 0L || now - stateFrameAt > maxAge) return null
        return doorOpenCache
    }

    /**
     * 超级岛事件（纯展示链，全吞异常；失败最多是没岛，绝不影响业务）。
     *
     * @param deadlineMs 从现在起还剩多少 ms（只对 OPEN 有意义；0 = 不带截止）
     * @param elapsedMs  VERIFY_OK / UNLOCK_OK 的耗时
     */
    private fun island(type: String, at: Long, deadlineMs: Long = 0L, elapsedMs: Long = 0L) {
        try {
            // ★ 6.1.9：ts 必须是**墙钟**。探针的 `at` 是 elapsedRealtime（开机毫秒，~1e8 量级），
            //   而 IslandController「只收比上一条新」的守卫拿墙钟（~1.8e12）比 ——
            //   用 at 会把 UNLOCK_*/OPEN/VERIFY/CLOSE 全判成陈旧丢弃（sysui.log 实证 accepted=false）。
            // ★ 6.1.14：deadline 必须也是墙钟。云端 WindowManager 发 OPEN/REFRESH 都带
            //   windowDeadlineTs，IslandPayload 只在 deadline > ts 时才挂倒计时；
            //   以前恒传 0，岛上右侧只剩静态「等待开门」（截图「等待开门 等待开门」）。
            val wall = System.currentTimeMillis()
            val deadlineWall = if (deadlineMs > 0L) wall + deadlineMs else 0L
            com.bydhooker.autostart.island.IslandReporter.report(
                type, wall, deadlineWall, "ble", elapsedMs,
            )
        } catch (_: Throwable) {
        }
    }

    /**
     * 仅解锁三件套（UNLOCK_SEND / UNLOCK_OK / UNLOCK_FAIL；6.1.14 对齐云端）。
     *
     * 云端 BleLocalExec 只在 `!autoPower` 时发这三条：自动上电开着由 M1 的
     * OPEN（倒计时）/ M2 的 SEND 接管，解锁事件插一脚会把「等待开门上电」顶掉
     * （10:36 日志：UNLOCK_OK 后立刻又被 OPEN 覆盖）。
     *
     * @param elapsedMs 传 -1 = 自动算（UNLOCK_SEND 记墙钟，UNLOCK_OK 用 now - unlockSentWall）
     */
    private fun unlockIsland(type: String, at: Long, elapsedMs: Long = -1L) {
        if (ConfigStore.bleAutoPower) return
        val wall = System.currentTimeMillis()
        if (type == com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_SEND) unlockSentWall = wall
        val el = when {
            elapsedMs >= 0L -> elapsedMs
            type == com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_OK &&
                unlockSentWall > 0L -> (wall - unlockSentWall).coerceAtLeast(0L)
            else -> 0L
        }
        island(type, at, 0L, el)
    }

    /**
     * 解锁指令最终**没发出去**（重认证超时作废 / 写失败 / 会话未受理）→ 通知上层回滚命中状态。
     * 由 [com.bydhooker.autostart.ble.direct.LegacyNear] 注入；探针页为 null。
     */
    var onUnlockAbandoned: ((String) -> Unit)? = null

    private fun abandonUnlock(why: String) {
        log("解锁未发出 → 回滚命中状态|$why")
        try {
            onUnlockAbandoned?.invoke(why)
        } catch (t: Throwable) {
            log("解锁回滚回调异常：" + t.javaClass.simpleName)
        }
    }

    fun tick(now: Long) {
        lastNow = now
        link?.tick(now)
        // ★ P1（`docs/110` §6.1）：连接态 RSSI 的**唯一发动机**。
        //   节流在 BleLink 内部（rssiMinIntervalMs=500），这里每 tick（250ms）叫一次即可，
        //   不需要自己算间隔；前一笔没回来时 requestRssi 会自然被节流挡下。
        link?.requestRssi(now)
        if (relinkAt > 0 && now >= relinkAt && phase == Phase.LINKING && link == null) {
            relinkAt = 0
            val l = relink?.invoke(now)
            if (l == null) {
                setPhase(Phase.FAIL)
                log("重连失败（拿不到新链路）")
            } else {
                link = l
                l.listener = this
                assembler = LegacyAssembler()
                fsm = null
                authOutcome = null
                authOk = false
                retries = 0
                retryAt = 0
                connectDeadline = now + CONNECT_DEADLINE_MS
                log("重连（第 $relinkAttempts 次）发起")
                if (!l.start(now)) {
                    log("重连没发出去 → 会话终止")
                    setPhase(Phase.FAIL)
                }
            }
        }
        if (retryAt > 0 && now >= retryAt && link?.isReady == true
            && (phase == Phase.AUTHING || (phase == Phase.LEAVE_CHECK && intent == Intent.LEAVE))
        ) {
            retryAt = 0
            assembler = LegacyAssembler()
            authOutcome = null // 重试的结论要覆盖上一轮失败
            log("握手重试（第 $retries 次）开始")
            startFsm(now)
        }
        // 6.3.7：云端受理后从 LINK_ONLY 重启的握手仍失败 → 保持连接 1.5s 后再试
        if (retryAt > 0 && now >= retryAt && phase == Phase.LINK_ONLY && link?.isReady == true) {
            retryAt = 0
            assembler = LegacyAssembler()
            authOutcome = null
            log("LINK_ONLY 握手重试开始（云端已受理）")
            setPhase(Phase.AUTHING)
            startFsm(now)
        }
        fsm?.tick(now)
        // ★ 6.1.17：FSM 超时（版本/KA/口令应答超时）是在 tick 里判失败并写 outcome 的，
        //   以前只有 onNotify 才读 result() → 超时失败没人消费：不重试，干等 12s 重认证
        //   超时或 90s CONNECT_DEADLINE（12-15 17:09 实证）。现在超时同样走统一处理。
        // 6.4.9：离开确认不要求握手成功 —— LEAVE_CHECK 期间后台握手的结果也要消费（失败不拆链）
        if (phase == Phase.AUTHING || (phase == Phase.LEAVE_CHECK && fsm != null && !authOk)) {
            val o = fsm?.result()
            if (o != null) handleAuthOutcome(o, now)
        }
        // 因会话过期挂起的控车：重认证迟迟不成功就别让用户干等
        if (pendingCtrl != 0 && now - pendingCtrlAt > REAUTH_WAIT_MS) {
            val lost = pendingCtrl
            pendingCtrl = 0
            log("重认证超时（${REAUTH_WAIT_MS}ms）→ 挂起的控车 cmd=0x" + h2(lost) + " 作废，请重试")
            // ★ 6.1.9：解锁最终没发出 ⇒ 回滚 TRIGGERED，否则状态机会一直卡着
            //   （18:51 实证：命中置 TRIGGERED → 认证失败 → 整段不再判解锁）。
            if (lost == BleFrameCodec.Cmd.UNLOCK) {
                unlockIsland(com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_FAIL, now)
                abandonUnlock("重认证超时，挂起的解锁作废")
            }
            // ★ 6.1.10：挂起指令作废后会话已无事可做 → 拆链进冷却。
            //   18:51 实证：留在连接上"干等"的会话活了 39 分钟（僵尸连接）。
            if (!acting) {
                log("挂起指令已作废 → 拆链（不留僵尸连接）")
                closeNow(now)
            }
        }
        if (acting && now >= ctrlDeadline) {
            finishCtrl("观察窗结束（${cfg?.ctrlObserveMs}ms），期间应答见记录")
        }
        // 状态订阅续订（0.8/12/45/150/300s 五轮；链路不在就绪态自动顺延）
        stepStateSub(now)
        // 每 10 s 交代一次"收到什么、省了多少行"，日志被限流也必须可复核
        flushRxStats(now, false)
        runPhaseTimers(now)
    }

    // ───────────── 相位推进（预热 / 门窗口 / 离开确认）─────────────

    /** 落锁后补下电 / 会话收尾的延后时刻（0 = 无待办）。 */
    private var closeAt = 0L

    private fun runPhaseTimers(now: Long) {
        // ★ 6.1.10 兜底：建连后一直没认证通过（FSM 卡死/帧超时失灵）→ 到点拆链。
        //   主路是 onNotify 的"重试用尽即拆链"，这里是最后防线（docs/111 §17）。
        //   6.3.7：LINK_ONLY 有自己的截止（可被窗口顺延），不走 90s 认证兜底。
        if (!authOk && connectDeadline > 0 && now >= connectDeadline && link != null &&
            phase != Phase.LINK_ONLY
        ) {
            log("建连 " + (CONNECT_DEADLINE_MS / 1000) + "s 未完成认证 → 拆链进冷却（兜底）")
            closeNow(now)
            return
        }
        // 6.1.32：离开落锁链（下电 → 等本地 powerGear=1 → 落锁 → 关窗）+ 回执超时 + 关窗
        // 统一由共享 LeaveLockFlow 驱动（legacy / DK 同一份业务）。
        leaveLock.tick(now)
        if (closeAt > 0 && now >= closeAt) {
            closeAt = 0
            closeNow(now)
            return
        }
        when (phase) {
            // READY 也要管：预热会话若因"会话超 45s"被 sendCtrl 触发过一次重认证，
            // 收尾时相位会落到 READY —— 那时窗口仍然要生效，否则连接会一直挂着。
            Phase.WARMING, Phase.READY -> if (intent == Intent.WARM && warmDeadline > 0 &&
                now >= warmDeadline
            ) {
                log(
                    "连接窗口到（" + (BridgeContract.BLE_WARM_WINDOW_MS / 1000) +
                        "s 未达解锁条件）→ 断开，进入冷却",
                )
                closeNow(now)
            }

            // 6.1.32：门窗口 / 门开上电 / 本地复核统一由共享 DoorPowerFlow 驱动。
            Phase.UNLOCKED -> doorPower.tick(now)

            // 6.1.33：离开确认（窗口到期 / 三帧递减趋势 / 安静期 / 门禁 / 落锁链）统一由共享 LeaveCheckFlow 驱动。
            Phase.LEAVE_CHECK -> leaveCheck.tick(now)

            // 6.3.7：LINK_ONLY 保持连接仅取 RSSI；截止到点断开（上层进入预热抑制）。
            // 若云端已受理进入 M1 门窗口 / M2 上电复核，截止由 linkOnlyDeadlineNow() 顺延。
            Phase.LINK_ONLY -> {
                val d = linkOnlyDeadlineNow()
                if (d > 0L && now >= d) {
                    log("LINK_ONLY 保持连接到点（窗口/复核已结束）→ 断开")
                    closeNow(now)
                }
            }

            else -> Unit
        }
    }

    /** 6.3.7：LINK_ONLY 有效截止 = max(基础 60s, 云端受理门窗口截止, 门窗口/上电复核截止)。 */
    private fun linkOnlyDeadlineNow(): Long {
        var d = linkOnlyDeadline
        if (cloudWindowDeadlineOverride > d) d = cloudWindowDeadlineOverride
        val dp = doorPower.linkOnlyHoldDeadline()
        if (dp > d) d = dp
        return d
    }

    /**
     * 6.3.7：云端解锁受理时，本地会话**已认证**（WARMING/READY）→ 复用现有连接直接进门窗口
     * （不拆链、不重新握手；状态订阅已在跑，门位/电源立即可用）。
     */
    fun adoptCloudUnlock(now: Long, windowDeadline: Long): Boolean {
        if (link?.isReady != true || !authOk) return false
        val ph = phase
        if (ph != Phase.WARMING && ph != Phase.READY) return false
        if (windowDeadline > 0L) cloudWindowDeadlineOverride = windowDeadline
        intent = Intent.CLOUD
        warmDeadline = 0L
        linkOnlyDeadline = 0L
        unlockDispatched = true
        log("云端解锁已受理 → 复用已认证本地会话进入门窗口（不拆链）|phase=" + ph)
        enterUnlocked(now)
        return true
    }

    /** 6.3.7：预热握手失败 → 进入 LINK_ONLY（不重试/不断链/不冷却）。 */
    private fun enterLinkOnly(at: Long, why: String) {
        authOutcome = null
        retries = 0
        retryAt = 0
        linkOnlyDeadline = at + LINK_ONLY_MS
        setPhase(Phase.LINK_ONLY)
        log(
            why + " → 保持连接仅取 RSSI（LINK_ONLY " + (LINK_ONLY_MS / 1000) +
                "s；命中改走云端解锁）",
        )
    }

    /**
     * 解锁受理 / 云端兜底重连认证通过 → 进 UNLOCKED 并开窗口。
     * 门窗口/上电/复核逻辑 6.1.32 起在共享 [DoorPowerFlow]（legacy / DK 同一份）。
     */
    private fun enterUnlocked(at: Long) {
        if (phase == Phase.UNLOCKED) return
        val cloudM1 = intent == Intent.CLOUD && ConfigStore.bleAutoPower &&
            ConfigStore.blePowerMode.equals("M1", ignoreCase = true)
        // M2 云端兜底：上电指令由云端链路按解锁完成间隔发出，本地门开不重复发。
        val skipDoor = intent == Intent.CLOUD &&
            ConfigStore.blePowerMode.equals("M2", ignoreCase = true)
        // 6.1.25：云端兜底解锁后的重连会话 —— 云端已发解锁 ⇒ 离开检查/落锁会话按已解锁对待。
        if (intent == Intent.CLOUD) {
            unlockDispatched = true
        }
        setPhase(Phase.UNLOCKED)
        doorPower.start(at, cloudM1, cloudWindowDeadlineOverride, skipDoor)
    }

    /**
     * 把「离开确认期间本地落锁没发出去/中断链」显式交云端兜底；同一会话只通知一次。
     * 6.1.26：防 `confirmLeave` 里的显式交云端与 `onClosed` 的断链兜底重复通知。
     * 6.1.33：去重标记在共享 [LeaveCheckFlow]（claimCloudNotify），legacy / DK 同口径。
     */
    private fun notifyLeaveCloud(why: String) {
        if (!leaveCheck.claimCloudNotify()) return
        try {
            onLeaveLinkLost?.invoke(why)
        } catch (t: Throwable) {
            log("兜底通知异常：" + t.javaClass.simpleName)
        }
    }

    /**
     * 离开落锁入口（6.1.32 起逻辑在共享 [LeaveLockFlow]，这里只是探针对外薄封装）：
     * 下电 `0x08` → 等本地 `powerGear==1`（≤3s，超时兜底）→ 落锁 `0x07` →
     * `0x24` 回执/3s 超时定论 → 1s 后关窗 `0x0c`；岛/通知同口径。
     *
     * @return true = 已开始执行（帧已发出或已进入链）
     */
    fun startLeaveLock(now: Long, wantOff: Boolean): Boolean = leaveLock.start(now, wantOff)

    /** 主动断开：等 `onClosed` 走统一收尾（记 closedAt / 通知上层）。 */
    private fun closeNow(now: Long) {
        closeAt = 0
        val l = link ?: return
        try {
            l.close(now, BleLink.CloseReason.Normal)
        } catch (_: Throwable) {
        }
    }

    /**
     * 握手通过后下发控车帧。
     * @return false = 还没握手通过 / 链路不可用 / so 造不出帧。
     */
    fun sendCtrl(cmd: Int, now: Long): Boolean {
        if (!authOk || link?.isReady != true) {
            log("控车被拒：握手未通过或链路未就绪（authOk=$authOk ready=${link?.isReady}）")
            return false
        }
        // ★★ 2026-12-10（19:46 实车确诊）：**会话过期时控车帧会被车机"受理但不执行"**。
        //
        // 那轮时序（legacy.txt）：握手成功在 0.0s，第一次锁车在 2.1s（会话新鲜，
        // 但车本来就锁着、看不出效果），**唯一能看出效果的解锁发在 629.6s**
        // —— 10 分钟前认证的会话，车机照样回 `0x24 结果=1`，车一动不动。
        // qinl 的口径也是这个：0x24 只代表"受理"，会话作废后帧解不开正是
        // 「受理不执行」的来源（其 3.20.33 注释记的是同一种现场）。
        //
        // 所以控车前先看会话新鲜度：过期就**同连接重认证**，通过后自动补发。
        if (authOkAt > 0 && now - authOkAt > SESSION_MAX_MS) {
            log(
                "会话已 " + ((now - authOkAt) / 1000) + "s（上限 " + (SESSION_MAX_MS / 1000) +
                    "s）→ 先重认证再发 cmd=0x" + h2(cmd),
            )
            pendingCtrl = cmd
            pendingCtrlAt = now
            retries = 0
            authOutcome = null
            setPhase(Phase.AUTHING)
            startFsm(now)
            return true
        }
        // 用户点了控车：直接发。pwd 只有材料一把，没有"换候选再试"这回事了。
        return doSend(cmd, now)
    }

    // ───────────── 状态订阅（车机不主动推，必须订）─────────────

    /**
     * 认证通过后订阅状态帧（老钥匙族走 so 密封：`createAutoStateUploadFrame` 一族）。
     *
     * 订阅面取 qinl 的"老钥匙"口径：**0x23 + 0x28 + 0x32 + 0x36**。
     * - `0x23` 主状态：电源挡位 / 启动态 / 车门 / 刹车位；
     * - `0x28` TCP 状态：`mCarDoorState` 车门开合位图；
     * - `0x32` 车况帧B：锁态 / 车窗 / p[10] 档位态；
     * - `0x36` 车身 V3：p[1]&7 电源挡位、p[2]&0xF 档位态（P/R/N/D）。
     *
     * so 版本差异会让某条返回空 —— 与 qinl 同款处理：只跳过这一条，不重试、不影响其它。
     */
    /**
     * 认证通过 → 启动**续订排程**（6.1.14，对齐 qinl `STATE_SUB_AT`：0.8/12/45/150/300 s）。
     *
     * 10:36 实证：只发一轮订阅，车机只推 ~20 s 状态帧就停（0x23 10:36:00→10:36:20），
     * 60 s 门窗口的后 40 s 全是盲区 —— 用户拉门就在盲区里，门位判不出去 → 没上电。
     * qinl 的做法是五轮续订 + interval 4/5 交替，这里原样照搬（tick 驱动，见 [stepStateSub]）。
     */
    private fun startStateSub(at: Long) {
        subDone = 0
        subBaseAt = at
        subNextAt = at + STATE_SUB_AT[0]
        log(
            "状态订阅排程：节拍 " + STATE_SUB_AT.joinToString("/") + "ms（共 " +
                STATE_SUB_AT.size + " 轮，interval " + STATE_SUB_INTERVAL_LO + "/" +
                STATE_SUB_INTERVAL_HI + " 交替，覆盖整个门窗口）",
        )
    }

    /** tick 驱动：到点发一轮续订；链路暂时不在就绪态就顺延到下一 tick（不丢轮）。 */
    private fun stepStateSub(now: Long) {
        if (!authOk || subNextAt <= 0L || now < subNextAt) return
        if (link?.isReady != true) return
        // 重认证/重连途中不插订阅帧（避免干扰握手帧时序），下一 tick 再发
        if (phase == Phase.AUTHING || phase == Phase.LINKING) return
        if (subDone >= STATE_SUB_AT.size) {
            subNextAt = 0L
            return
        }
        val round = subDone + 1
        val interval = if (round % 2 == 1) STATE_SUB_INTERVAL_LO else STATE_SUB_INTERVAL_HI
        sendStateSubRound(now, round, interval)
        subDone = round
        subNextAt = if (subDone < STATE_SUB_AT.size) subBaseAt + STATE_SUB_AT[subDone] else 0L
        if (subNextAt == 0L) log("状态订阅续订完成（" + STATE_SUB_AT.size + " 轮发完）")
    }

    /** 下发一轮状态订阅（interval 由轮次决定：奇数轮 4s / 偶数轮 5s）。 */
    private fun sendStateSubRound(at: Long, round: Int, interval: Int) {
        val l = link ?: return
        val jobs: List<Pair<Int, () -> ByteArray?>> = listOf(
            0x23 to { BtJniUtils.createAutoStateUploadFrame(true, interval) },
            0x28 to { BtJniUtils.createAutoTCPStateUploadFrame(true, interval) },
            0x32 to { BtJniUtils.createNTAutoStateUploadFrame(true, interval) },
            0x36 to { BtJniUtils.createNTAutoTCPStateUploadFrameV3(true, interval) },
        )
        var sent = 0
        for ((type, build) in jobs) {
            try {
                val fr = build()
                if (fr == null || fr.isEmpty()) {
                    log("状态订阅第 $round 轮 0x" + h2(type) + " 跳过（so 造不出这条）")
                    continue
                }
                record(at, ">>", "sub(0x" + h2(type) + ")", fr)
                val r = l.send(fr, at)
                if (r == BleLink.SendResult.QUEUED) sent++
                log(
                    "状态订阅第 $round/" + STATE_SUB_AT.size + " 轮 0x" + h2(type) +
                        " interval=" + interval + "s len=" + fr.size + " → " + r,
                )
            } catch (t: Throwable) {
                log("状态订阅第 $round 轮 0x" + h2(type) + " 异常：" + t.javaClass.simpleName)
            }
        }
        log(
            "状态订阅第 $round/" + STATE_SUB_AT.size + " 轮完成：已发 " + sent + "/" +
                jobs.size + " 条（收到帧才算订成）",
        )
    }

    /**
     * 状态帧 → 档位 / 电源 / **门位**。字段口径来自 qinl 3.26.26 / 3.26.69 的逐位标定（实车吻合）：
     * - `0x36`：p[1]&7 = 电源挡位，p[2]&0xF = 档位态（1P 2R 3N 4D）
     * - `0x32`：p[4]&7 = 电源挡位，p[10]   = 档位态
     * - `0x23`：p[1]    = 电源挡位；p[4] = **车门位图**
     * - `0x28`：p[1]    = 电源挡位；p[4] = **车门位图**
     *
     * 【门开怎么判：直接看 qinl 源码】`BleDirectSession.onAutoStateFrame(0x23)` 把
     * `pl[4]`（i4）喂 `CarStateGate.recordCabin23` / `noteDoorsBle`：
     * `driverDoorOpen = (doorByte and 0x01) != 0`（bit0 = 主驾门，置位 = 开；
     * `_fz0047` 开门实证 `i4=0x01`），`0x3F/0x7F/0xFF` 是未就绪默认值不算开门。
     * 与我们的 `BleCalibration.doorOpenMask = 0x01`（置位=开）完全一致 ——
     * 10:36 不是门位口径错，是 10:36:20 后压根没收到状态帧（订阅只发了一轮）。
     *
     * 【门位为什么在这里解析，而不是喂给 `BleStatusStore`】**推荐 ①（docs/110 §15.4 P3）**：
     * 那份 store 是 DK 族的帧布局解析器，legacy 的帧类型/偏移与它并不是一套；
     * 两套解析同时吃同一批帧会打架。口径本身是共用的 —— `BleCalibration.doorOpenMask = 0x01`
     * （bit0 主驾门，置位=开，实车标定过），所以不重复定义语义，只重复取字节。
     */
    private fun onStateFrame(type: Int, pl: ByteArray, at: Long) {
        fun b(i: Int): Int = if (i >= 0 && i < pl.size) pl[i].toInt() and 0xFF else -1
        var power = -1
        var gear = -1
        var doors = -1
        when (type) {
            0x36 -> {
                power = b(1) and 0x07
                gear = b(2) and 0x0F
            }

            0x32 -> {
                power = b(4) and 0x07
                gear = b(10)
            }

            0x23 -> {
                power = b(1)
                doors = b(4)
            }

            0x28 -> {
                power = b(1)
                doors = b(4)
            }
        }
        if (power in 0..7) lastPowerGear = power
        if (gear in 0..15) lastGearState = gear
        val hex = LegacyFrames.hexOf(pl)
        // ★ 6.1.19（docs/111 §26）：**语义签名**去重，不再比整帧 hex。
        //   19:37 通勤实测：0x23 的 pl[8..15] 是每帧变化的滚动字段，整帧 hex 比较导致
        //   `changed` 恒真 → 每帧（~1Hz）打一行全字段+hex，9.5 分钟写 189KB；256KB 的
        //   events.log 13 分钟就被写满，通勤前半段被裁掉。
        //   0x23 只取 pl[1..7]（电源/启动/门位/i6 等状态位，滚动尾巴忽略）；
        //   0x28/0x32/0x36 取已解析语义字段；未知类型仍按整帧 hex 兜底。
        val sig = when (type) {
            0x23 -> (1..7).joinToString(":") { b(it).toString() }
            0x28 -> b(1).toString() + ":" + b(4).toString()
            0x32 -> b(4).toString() + ":" + b(10).toString()
            0x36 -> b(1).toString() + ":" + b(2).toString()
            else -> hex
        }
        val changed = lastStateSig.put(type, sig) != sig
        val openNow = if (doors >= 0) calib.driverDoorOpenOf(doors) else null
        if (doors >= 0) {
            doorRaw = doors
            val open = openNow
            if (open != null && open != doorOpenCache) {
                // 门位翻转：无条件下打（门窗口判据靠它；与 qinl recordCabin23 口径一致：
                // pl[4] and 0x01 != 0 = 主驾门开，0x3F/0x7F/0xFF 视为未就绪未知）
                // 6.1.15：首帧（此前未知）叫「初始门位」—— 本车常态是关门，第一帧
                // 永远打「门位变化|关」会让人找"什么时候变过"时白看一行。
                val tag = if (doorOpenCache == null) "初始门位" else "门位变化"
                log(tag + "|0x" + h2(type) + " 门位=0x" + h2(doors) +
                    " 主驾门=" + (if (open) "开" else "关") + " hex=" + hex)
            }
            doorOpenCache = open
        }
        stateFrameAt = at
        stateRx++
        val openTxt: String = if (doors < 0) "—" else
            (when (openNow) {
                true -> "开"
                false -> "关"
                null -> "未知"
            }) + "(0x" + h2(doors) + ")"
        // 语义变化 / 门窗口期内每帧 / 首帧 / 每 10 帧 留一行；其余只计数（由 10s「收帧统计」汇总）
        if (changed || phase == Phase.UNLOCKED || stateRx == 1 || stateRx % 10 == 0) {
            log(
                "状态帧 0x" + h2(type) + " 电源挡位=" + power + " 档位态=" + gearName(gear) +
                    " 门位=" + openTxt +
                    (if (type == 0x23) " i6=0x" + h2(b(6)) else "") +
                    " hex=" + hex +
                    "（累计 " + stateRx + " 帧" + (if (changed) "·语义变化" else "") + "）",
            )
        }
    }

    private fun gearName(g: Int): String = when (g) {
        1 -> "P"
        2 -> "R"
        3 -> "N"
        4 -> "D"
        else -> if (g < 0) "未知" else g.toString()
    }

    /**
     * **生产链入口**（BLE 靠近解锁 / 离车落锁）—— 与探针按钮共用同一条下发路径。
     *
     * 与 [sendCtrl] 只差"还没认证好"这一种情况：
     * - 已认证且链路就绪 → 直接发（会话过期时 [sendCtrl] 自己会先重认证、通过后补发）；
     * - 正在建链/握手 → 记成 [pendingCtrl] 排队，认证通过那一刻自动下发
     *   （见 onPayload 里 `o.ok` 分支），调用方不需要轮询等待。
     *
     * @return true = 已受理（已发出或已排队）；false = 会话处于无法执行的状态（需重建）
     */
    fun request(cmd: Int, now: Long): Boolean {
        if (authOk && link?.isReady == true) return sendCtrl(cmd, now)
        if (phase == Phase.LINKING || phase == Phase.AUTHING) {
            pendingCtrl = cmd
            pendingCtrlAt = now
            log("待发指令已排队 cmd=0x" + h2(cmd) + "（认证通过后自动下发）")
            // 排队也是"正在解锁"（18:51 那种认证途中排队的场景，岛要出声）
            if (cmd == BleFrameCodec.Cmd.UNLOCK) {
                unlockIsland(com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_SEND, now)
            }
            return true
        }
        return false
    }

    /** 会话是否还能直接下发（链路活 + 已认证 + 未超时效）。生产链复用判定。 */
    fun isUsable(now: Long): Boolean =
        authOk && link?.isReady == true && authOkAt > 0 && now - authOkAt <= SESSION_MAX_MS

    /**
     * 把**现有会话**切到 LEAVE_CHECK（`docs/110` §5.1）—— 省掉一次重新建连（≈1 s）。
     *
     * 只在"已认证且链路就绪"时成立。正在建链/握手时返回 false：那一刻连 RSSI 都读不到，
     * 让调用方等下一帧广播再来一次比在这里排队更干净。
     */
    fun beginLeaveCheck(now: Long): Boolean {
        // 6.4.9（docs/150）：离开确认只需要「链路就绪、能取连接态 RSSI」，**不再要求握手成功**。
        // 还在建链（LINKING）的 WARM/LEAVE 会话：只把 intent 改成 LEAVE，onReady 时直接进 LEAVE_CHECK。
        if (link?.isReady != true) {
            if (phase == Phase.LINKING && (intent == Intent.WARM || intent == Intent.LEAVE)) {
                intent = Intent.LEAVE
                log("离开确认待链路就绪（不要求握手）")
                return true
            }
            return false
        }
        return when (phase) {
            // ★ 6.1.11（用户口径）：UNLOCKED / ACTING 在**解锁指令真下发过**时也接
            //   （unlockDispatched）—— 人在门窗口/回执等待里走开，2 秒锁。
            //   误判由新判据兜（3 帧递减 + 跨度 ≥2s + 末帧 < B）：绕车尾的凹陷凑不出
            //   「末帧 < -90」，趋势一反弹即作废。纯预热（unlockDispatched=false）仍拒绝。
            Phase.UNLOCKED, Phase.ACTING -> if (unlockDispatched) {
                enterLeaveCheck(now)
                true
            } else {
                log("离开确认请求被忽略：解锁指令未下发（预热/闸门拦下），不自动落锁")
                false
            }

            // 6.4.9：WARMING/READY/正在握手/仅取 RSSI 的会话均可直接切 LEAVE_CHECK（连接态已有）
            Phase.WARMING, Phase.READY, Phase.AUTHING, Phase.LINK_ONLY -> {
                enterLeaveCheck(now)
                true
            }

            Phase.LINKING -> {
                intent = Intent.LEAVE
                log("离开确认待链路就绪（不要求握手）")
                true
            }

            Phase.LEAVE_CHECK -> true
            else -> false
        }
    }

    /** 切到 LEAVE_CHECK 并开 60s 确认窗（入口统一，便于幂等）。 */
    private fun enterLeaveCheck(now: Long) {
        intent = Intent.LEAVE
        warmDeadline = 0L
        doorPower.clearDeadline()
        leaveLock.cancelCloseWindow()
        // 6.1.33：离开确认状态/窗口/趋势在共享 LeaveCheckFlow（legacy/DK 同一份）；
        // ★ 不清趋势缓冲：缓冲常驻滚动（每帧都喂），跌破 B 之前的帧正是趋势证据
        //   （用户例子 `-85、-90、-91`：-85 在阈值之上，但必须算进递减序列）。
        leaveCheck.begin(now, clearTrendOnBegin = false)
        setPhase(Phase.LEAVE_CHECK)
        log(
            "进入 LEAVE_CHECK（末帧<B + 3 帧递减 + 跨度 ≥2s，窗口 " +
                (BridgeContract.BLE_WARM_WINDOW_MS / 1000) + "s）",
        )
    }

    /** 真正造帧 + 写出（时效判定在 [sendCtrl]）。 */
    private fun doSend(cmd: Int, now: Long): Boolean {
        val isUnlock = cmd == BleFrameCodec.Cmd.UNLOCK
        if (isUnlock) unlockIsland(com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_SEND, now)
        if (!writeCmd(cmd, now)) {
            if (isUnlock) {
                unlockIsland(com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_FAIL, now)
                abandonUnlock("解锁帧没进写队列")
            }
            return false
        }
        // 解锁帧真的进写队列了 —— 常驻离开检查从此刻起生效（6.1.11）
        if (isUnlock) unlockDispatched = true
        val c = cfg ?: return false
        val uid = c.ctrlUserId.ifEmpty { c.phone }
        acting = true
        ctrlCmd = cmd
        ctrlDeadline = now + c.ctrlObserveMs
        setPhase(Phase.ACTING)
        log(
            "控车帧已发 cmd=0x" + h2(cmd) + " userId=" + uid +
                "（观察 " + c.ctrlObserveMs + "ms，期间逐帧记录）",
        )
        return true
    }

    /**
     * 造帧 + 入队，**不改相位**。
     *
     * 【为什么单独抽出来】预热期解锁、窗口期上电、离开落锁这三个动作都发生在
     * WARMING / UNLOCKED / LEAVE_CHECK 相位上，而 `Phase.ACTING` 只有一个 ——
     * 用 [doSend] 会把"我正在等门开"打成"我正在等控车回执"，后面的判据就全乱了。
     *
     * @return 只代表"帧进了写队列"，**不代表车机执行**（0x24 回执也只代表受理）
     */
    private fun writeCmd(cmd: Int, now: Long): Boolean {
        if (link?.isReady != true) {
            log("下发被拒：链路未就绪 cmd=0x" + h2(cmd))
            return false
        }
        if (!authOk) {
            log("下发被拒：未认证 cmd=0x" + h2(cmd))
            return false
        }
        val c = cfg ?: return false
        val uid = c.ctrlUserId.ifEmpty { c.phone }
        // ★ 2026-12-11 复核定案：**就用 `createCtrlCmdFrameWithUserInfo(byte, String, String)`**。
        //
        // 这一天来回试过三条"更对的路"，全部被实测否掉：
        // - `createCtrlCmdFrameLocal(byte)`：qinl 源码注释说它是主路，但**so 里根本没有
        //   这个符号**（探针实测 UnsatisfiedLinkError；arm64 so 字符串池里
        //   createCtrlCmdFrame* 只有 WithUserInfo / WithDefaultUserInfo / Auth / App /
        //   ForCommon / ForNewTcp）。qinl 的 dex 也只是留了个字符串，没有 invoke。
        // - 反编译 qinl 3.21.26 找到**唯一**的控车调用点（dex 0d5b54）：
        //   `invoke-static {cmd, userId, kaKey}, BtJniUtils.createCtrlCmdFrameWithUserInfo:(BLjava/lang/String;Ljava/lang/String;)[B`
        //   取参：userId = resolveLoginCandidates().first.firstOrNull()（11 位手机号），
        //         kaKey  = hexOf(resolveLoginCandidates().second)（pwd14 → 28 位 hex）。
        //   与我们的实现**逐字节同构**。
        //
        // 结论：帧的构造方式、cmd 码、userId、kaKey 四项全部正确 ——
        // 「受理不执行」不在这条链上，别再改这里了。
        val frame: ByteArray? = try {
            BtJniUtils.createCtrlCmdFrameWithUserInfo(cmd.toByte(), uid, currentPwd)
        } catch (t: Throwable) {
            log("控车帧造不出来（so 异常：" + t.javaClass.simpleName + "）cmd=0x" + h2(cmd))
            null
        }
        if (frame == null) {
            log("控车帧造不出来（so 返回空）cmd=0x" + h2(cmd))
            return false
        }
        record(now, ">>", "ctrl(0x" + h2(cmd) + ")", frame)
        val r = link?.send(frame, now)
        if (r != BleLink.SendResult.QUEUED) {
            log("控车帧写不进去：$r")
            return false
        }
        // 6.1.30：关窗不再挂在写出口（下电后立刻关窗会打乱新顺序「下电→PG=1→落锁→关窗」），
        // 改由离开落锁链在落锁帧发出后显式排程（sendLeaveLock → closeWindowAt）。
        return true
    }

    private fun null_call(): Boolean = false

    fun unlock(now: Long): Boolean {
        val c = cfg ?: return false
        return sendCtrl(c.ctrlCmdUnlock, now)
    }

    fun lock(now: Long): Boolean {
        val c = cfg ?: return false
        return sendCtrl(c.ctrlCmdLock, now)
    }

    // ───────────── BleLink.Listener ─────────────

    override fun onReady(at: Long) {
        lastNow = at
        if (phase != Phase.LINKING) return
        val c = cfg ?: return
        setPhase(Phase.AUTHING)
        log("链路就绪 → legacy 握手开始（uid11=${mask(c.phone)} pwd=${currentPwd.length} 字符 来源=${currentPwdFrom}）")
        startFsm(at)
        // 6.4.9（docs/150）：离开确认不要求握手成功 —— 链路就绪即可取连接态 RSSI，立即进入 LEAVE_CHECK；
        // 握手在后台继续跑（成功则本地落锁帧可用，失败不影响 LEAVE_CHECK）。
        if (intent == Intent.LEAVE) {
            log("离开确认不需要握手成功：链路就绪即进入 LEAVE_CHECK 取连接态 RSSI")
            enterLeaveCheck(at)
        }
    }

    /** 起（或重起）一轮握手 FSM。重试在同一连接上进行 —— 17:15 实测车机 keep 链路 20s，
     *  版本应答可能迟到（FSM 3s 判死后车机才回），先重试而不是断链重来。 */
    private fun startFsm(at: Long) {
        val c = cfg ?: return
        fsm = LegacyAuthFsm(
            frames = frames,
            io = { frame ->
                record(at, ">>", "auth", frame)
                val r = link?.send(frame, at)
                r == BleLink.SendResult.QUEUED
            },
            log = { msg -> log("AUTH $msg") },
        )
        // 版本超时原为 6 s（17:15 实测车机应答在 3 s 之后才来）；
        // 6.2.6（用户拍板）：6 s → 9 s —— 12-19 19:48 深睡车机 3 次 6 s 全超时（共约 24 s）后才被
        //   云端唤醒；单次给到 9 s，3 次尝试 ≈ 30 s 窗口，与 DK 路径（AuthTuning）统一。
        val started = fsm!!.start(
            at,
            LegacyAuthFsm.Cfg(c.phone, currentPwd),
            LegacyAuthFsm.Tuning(versionTimeoutMs = 9_000L),
        )
        if (!started) {
            authOutcome = fsm!!.result()
            setPhase(Phase.FAIL)
            log("握手启动失败（材料不全）")
        }
    }

    /**
     * 握手结论的统一消费点（6.1.17）：onNotify（收到帧）与 tick（FSM 超时）两条路径共用。
     * 以前只有 onNotify 读 `fsm.result()`，版本/KA/口令应答超时在 tick 里失败却没人处理，
     * 既不重试也不尽快收尾（12-15 17:09 实证）。
     */
    private fun handleAuthOutcome(o: com.bydhooker.autostart.ble.legacy.LegacyAuthFsm.Outcome, at: Long) {
        if (authOutcome != null) return
        authOutcome = o
        authOk = o.ok
        if (o.ok) {
            authOkAt = at
            linkOnlyDeadline = 0L
            // 认证通过后按**本会话目的**落相位（`docs/110` §4.1 / §5.1）。
            // 预热与离开确认都**不发控车帧**，只是把会话摆到"随时可用"的位置。
            when (intent) {
                Intent.WARM -> {
                    warmDeadline = at + BridgeContract.BLE_WARM_WINDOW_MS
                    setPhase(Phase.WARMING)
                    log(
                        "预热就绪 → WARMING（连接窗口 " +
                            (BridgeContract.BLE_WARM_WINDOW_MS / 1000) + "s）",
                    )
                }

                Intent.LEAVE -> {
                    if (phase == Phase.LEAVE_CHECK) {
                        // 6.4.9（docs/150）：onReady 已直接进入 LEAVE_CHECK —— 后台握手通过，
                        // 不能 clearTrendOnBegin（会清掉已收集的连接态 RSSI 趋势证据）。
                        log("离开确认期间握手通过（后台，不影响 LEAVE_CHECK）")
                    } else {
                        // 6.1.33：新会话离开确认（清趋势缓冲，同旧探针 rssiRing.clear）；状态/窗口在共享控制器。
                        leaveCheck.begin(at, clearTrendOnBegin = true)
                        setPhase(Phase.LEAVE_CHECK)
                        log(
                            "离开确认就绪 → LEAVE_CHECK（3 帧递减 + 跨度 ≥2s，窗口 " +
                                (BridgeContract.BLE_WARM_WINDOW_MS / 1000) + "s）",
                        )
                    }
                }

                Intent.COMMAND -> setPhase(Phase.READY)

                // 6.1.25：云端兜底解锁后的本地重连 —— 认证通过直接进门窗口（不再发 0x05）。
                Intent.CLOUD -> {
                    log("云端兜底重连认证通过 → 进入门窗口（本地车况：门位/档位/电源）")
                    enterUnlocked(at)
                }
            }
            // 因会话过期挂起的控车：重认证一通过就补发，用户不用再点一次
            val pc = pendingCtrl
            if (pc != 0) {
                pendingCtrl = 0
                log("重认证通过 → 补发挂起的控车 cmd=0x" + h2(pc))
                doSend(pc, at)
            }
            // 6.1.18：认证完成 → 连接优先级降回 BALANCED（qinl 同款；保持 HIGH 会让 RSSI 轮询更易被拒）
            link?.relaxPriority()
            // 认证通过 → 启动状态订阅续订排程（6.1.14）。放在控车之后：
            // 控车要抢时间，订阅是给后续判据/落锁用的，晚 100ms 无影响。
            startStateSub(at)
        } else {
            // ★ 6.4.9（docs/150）：离开确认不以握手为前置 —— 握手失败只在后台重试，不拆链、不改相位。
            if (intent == Intent.LEAVE) {
                retries++
                if (retries <= 2 && link?.isReady == true) {
                    retryAt = at + 1_500L
                    log("离开确认握手失败（第 $retries 次）→ 1.5s 后同连接重试（不影响 LEAVE_CHECK）")
                } else {
                    fsm = null
                    retryAt = 0
                    log("离开确认握手重试用尽 → 保持连接仅取连接态 RSSI（不影响 LEAVE_CHECK）")
                }
                return
            }
            // ★ 6.3.7（用户拍板）：**预热握手失败** → 不重试、不断链、不进冷却，
            //   保持 GATT 仅取连接态 RSSI（LINK_ONLY 60 s）；命中改走云端解锁。
            //   仅纯预热（无挂起控车、未下发过解锁）才降级；会话过期重认证失败仍按失败收尾。
            if (intent == Intent.WARM && link?.isReady == true &&
                pendingCtrl == 0 && !unlockDispatched
            ) {
                enterLinkOnly(at, "预热握手失败（单次 9s 超时）")
                return
            }
            // ★ 失败不立刻判死：车机 17:15 keep 链路 20s、应答可能迟到，
            //   同连接重试（最多 2 次），重试期间继续收帧。
            retries++
            if (retries <= 2 && link?.isReady == true) {
                retryAt = at + 1_500L
                log("握手失败（第 $retries 次）→ 1.5s 后同连接重试")
                // 保持 AUTHING，等 tick 里重启 FSM
            } else {
                // ★ 6.1.13（12-15 早晨实证：命中置 TRIGGERED → 认证重试用尽 → 整段卡死）：
                //   重试用尽 = 本次解锁一定发不出去。挂起的解锁 / 命中驱动且尚未下发解锁的
                //   会话必须回滚 TRIGGERED，否则连接态信号只续命不判、状态机一直停在
                //   TRIGGERED（07:30~07:51 整段实证），直到离车落锁才复位。
                //   纯预热（intent=WARM）失败不回滚：闸门拦下留 TRIGGERED 是设计。
                val lostUnlock = pendingCtrl == BleFrameCodec.Cmd.UNLOCK
                if (lostUnlock) pendingCtrl = 0
                if (lostUnlock || (intent == Intent.COMMAND && !unlockDispatched)) {
                    if (lostUnlock) {
                        unlockIsland(com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_FAIL, at)
                    }
                    abandonUnlock(
                        if (lostUnlock) "认证失败（重试用尽），挂起的解锁作废"
                        else "认证失败（重试用尽），解锁未发出",
                    )
                }
                setPhase(Phase.FAIL)
                // ★ 6.1.10：认证彻底失败 ⇒ 立刻拆链。此前 FAIL 相位什么都不做，
                //   18:51 那条连接活了 39 分钟（RSSI 轮询把 GATT 一直喂活）。
                log("认证失败（重试用尽）→ 拆链进冷却，不留僵尸连接")
                closeNow(at)
            }
        }
    }

    override fun onNotify(data: ByteArray, at: Long) {
        lastNow = at
        val framesOut = assembler.feed(data)
        if (framesOut.isEmpty()) {
            // 组不出完整帧也要留痕（19B 以下前缀已保留在组装器里等续包）
            if (data.isNotEmpty()) log("（未组帧）原始通知 ${data.size}B " + LegacyFrames.hexOf(data))
            return
        }
        for (frame in framesOut) {
            record(at, "<<", "car", frame)
            val payload = ByteArray(16)
            System.arraycopy(frame, 2, payload, 0, 16)
            // 状态帧（订阅后车机连推）：先解析档位，再走原有分发。
            // 这几帧只在认证后出现，与 AUTHING 的 fsm 分发互不干扰。
            val pType = payload[0].toInt() and 0xFF
            if (pType == 0x23 || pType == 0x28 || pType == 0x32 || pType == 0x36) {
                onStateFrame(pType, payload, at)
            }
            val f = fsm
            // 6.4.9（docs/150）：LEAVE_CHECK 期间后台握手照常收帧（不要求成功，失败不拆链）
            if (f != null && !authOk && (phase == Phase.AUTHING || phase == Phase.LEAVE_CHECK)) {
                f.onPayload(payload, at)
                val o = f.result()
                if (o != null) handleAuthOutcome(o, at)
            // 6.1.30：本地落锁（writeCmd 发 LOCK，相位不是 ACTING）也要解析 0x24 回执 → 岛 LOCK_OK/FAIL
            } else if ((payload[0].toInt() and 0xFF) == 0x24 && (acting || leaveLock.lockAckPending)) {
                // ★ 2026-12-14：**只有 0x24 才是控车回执**。
                //   以前观察窗内所有帧都进这个分支，于是状态帧 0x23 也被解析成
                //   「回显=0x00 结果=255(1=受理成功)」—— 看着像车机拒绝，其实是解析错对象。
                //   0x23 等状态帧已在上面的 onStateFrame 处理过，这里不重复解析。
                // 控车回执：回显/结果用 so 的官方解析函数（qinl onCtrlReply 同款）——
                // 之前按字节位置猜，现在拿真值。门位不从回执取（见下）。
                val echo = runCatching {
                    BtJniUtils.parseCmdType(payload).toInt() and 0xFF
                }.getOrDefault(payload[2].toInt() and 0xFF)
                val result = runCatching {
                    BtJniUtils.parseCtrlCmdResult(payload).toInt() and 0xFF
                }.getOrDefault(payload[3].toInt() and 0xFF)
                // 6.1.15：0x24 回执不再解析门位 —— parseDoorStates 对回执帧不适用，
                // 之前恒打出 0x2E(位域) 这类噪声，容易让人误以为门位变了。
                // 门位只看状态帧 0x23 / 0x28 的 pl[4]。
                val line = "控车回执 " + LegacyFrames.hexOf(frame) +
                    " 应答码=0x" + h2(payload[0].toInt()) +
                    " 回显=0x" + h2(echo) +
                    " 结果=" + result + "（1=车机受理成功）"
                ctrlNote = (ctrlNote ?: "") + line + " · "
                log(line)
                // 解锁回执 result==1 ⇒ 开**开门检测窗口**（`docs/110` §4.1）。
                // 注意：0x24 只代表"车机受理"，不代表门真开了 —— 门位仍由状态帧判。
                if (acting && ctrlCmd == BleFrameCodec.Cmd.UNLOCK && result == 1) {
                    // 6.1.14：UNLOCK_OK 的 elapsed 传真实「命中→确认」耗时（云端同款）；自动上电时静默
                    unlockIsland(com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_OK, at)
                    // ★ 6.1.7（用户 2026-12-14）：自动上电没开 ⇒ 门窗口没有存在意义
                    //   （只为「门开→上电」「上电确认→断连」服务）⇒ 解锁确认后立即断连。
                    if (!ConfigStore.bleAutoPower) {
                        log("自动上电未开 → 解锁后立即断连（门窗口无意义）")
                        // 回执已到手，观察窗提前收摊 —— 别让 finishCtrl 在 onClosed 里
                        // 把已经成功的解锁误报成「解锁失败」
                        acting = false
                        ctrlDeadline = 0L
                        closeAt = at + 300L // 留 300ms 让写队列排空（与"上电确认后断连"同款）
                    } else {
                        enterUnlocked(at)
                        // M2（解锁上电）：等解锁确认（result==1）再投云端上电 ——
                        // 用户 2026-12-14 拍板：「等解锁确认再发」，不是帧出即发。
                        if (ConfigStore.bleAutoPower &&
                            ConfigStore.blePowerMode.equals("M2", ignoreCase = true) &&
                            !doorPower.powerSent
                        ) {
                            doorPower.requestPower("解锁上电", at)
                        }
                    }
                }
                // 6.1.30：本地落锁回执（回显=0x07）→ 交共享 LeaveLockFlow 落岛 LOCK_OK/FAIL + 留存通知
                if (leaveLock.lockAckPending && echo == BleFrameCodec.Cmd.LOCK) {
                    val cb = leaveLockAckSink
                    leaveLockAckSink = null
                    cb?.invoke(result == 1, result, "", at)
                }
            } else {
                // 逐帧 hex 已由 record()→noteRx() 负责（含限流 + 省略记账），**这里不再重复打一行**：
                // 从前这行与 record() 各打一遍完整 hex，占掉了 64.5% 的日志容量。
                // 只在该类型**本会话首次出现**时留一行摘要，用来确认"车机到底推了哪些类型"。
                val t = try {
                    frames.respType(payload)
                } catch (_: Throwable) {
                    -1
                }
                if (t >= 0 && typeSeen.add(t)) {
                    log("<< car 首次出现 type=0x" + h2(t) + "（后续同类型按限流记录）")
                }
            }
        }
    }

    override fun onClosed(reason: BleLink.CloseReason, at: Long) {
        lastNow = at
        val wasLinkOnly = phase == Phase.LINK_ONLY
        log("链路结束：${reason.text}")
        // 会话收尾时强制结账，避免最后 10 s 的收帧统计随会话一起丢
        flushRxStats(at, true)
        // ★ 2026-12-14：**断开是最后一个可靠时机**，再武装一次 20 s 无信号兜底。
        //   连接期间车机停播（0 条广播），`onFrameSeen()` 根本没机会被调；会话一断、
        //   人走远，就再没有任何东西能排上那个一次性任务 —— 当天两次实测都没落锁就是这个。
        try {
            com.bydhooker.autostart.hook.ble.BleAutoLock.rearm("会话断开：" + reason.text)
        } catch (_: Throwable) {
        }
        // 断开的时刻是"断连冷却"的起点（`docs/110` §10.1 的必要配套）
        closedAt = at
        // 会话结束 → 续订排程作废（下一会话 attach 会重新排程）
        subNextAt = 0L
        subDone = 0
        subBaseAt = 0L
        val f = fsm
        if (f != null && authOutcome == null) {
            f.onDisconnected(at, reason.text)
            authOutcome = f.result()
        }
        if (acting) finishCtrl("链路结束（${reason.text}）")
        // 133 自动重连：连接都没建成就判死太浪费（17:46 实测：133 后用户只能手动再来一轮）
        val st = (reason as? BleLink.CloseReason.Status)?.code
        // ★ 6.1.30：云端兜底解锁后的本地重连（Intent.CLOUD）在认证通过前被**非主动断开**
        //   （不只 133 —— 12-18 07:19 实证车机主动断 status=19）同样 2s 后自动重连（上限 3 次）：
        //   重连认证通过才能拿到门位 → 才能触发上电；此前只认 133，一次断链就整趟死掉。
        val cloudLinkLost = intent == Intent.CLOUD && !authOk &&
            reason !is BleLink.CloseReason.Normal
        if ((st == 133 || cloudLinkLost) && relinkAttempts < 3 && cfg != null && !acting && !wasLinkOnly) {
            relinkAttempts++
            relinkAt = at + 2_000L
            setPhase(Phase.LINKING)
            log(
                (if (st == 133) "连接 133" else "云端兜底本地链路中断（" + reason.text + "，未认证）") +
                    " → 2s 后自动重连（第 $relinkAttempts/3 次）",
            )
            link = null
            return
        }
        // 6.1.30：落锁链尚未发出落锁帧就断链 → 记下待补锁标记再清链状态（下面走云端兜底）
        val chainWaitingLock = leaveLock.onSessionClosed(at)
        leaveLockAckSink = null
        // 6.4.9（docs/150）：离开确认会话彻底关闭仍未拿到连接态 RSSI → 回退广播态判定（连续 2 帧 < exit）
        if (intent == Intent.LEAVE && lastLinkRssi == Int.MIN_VALUE) {
            try {
                LeaveExitFallback.onLeaveUnavailable("离开确认会话结束未取得连接态 RSSI（" + reason.text + "）")
            } catch (_: Throwable) {
            }
        }
        // `docs/110` §5.3：判 B 的过程中链路断开 ⇒ 视为已离开（但仍要过其他保护判据），
        // 由上层走**云端落锁 + 复核** —— 本地已经没有链路，发不出帧。
        //
        // ★ 6.1.22：**只认非主动断开**。窗口到期（"断开，不下发"）/ 本地落锁后的收尾
        //   / 兜底已显式触发后的收尾，都是 `CloseReason.Normal` —— 把 Normal 当"链路中断"
        //   会把"未确认离开"的收尾立刻送进云端 LOCKDOOR（12-16 07:48 第一次误锁就是它）。
        // ★ 6.1.26：**本地落锁已发出/已显式交过云端的不再兜底**。12-17 07:54 实证：
        //   本地 0x07 已发（并收到 0x24 结果=1），只因重复下发后拖到 GATT 超时（status=8）
        //   断开，这里又走一遍 onLeaveLinkLost → 云端补发 LOCKDOOR/CLOSEAIR/CLOSEWINDOW。
        // ★ 6.1.30：落锁链已开始但**落锁帧还没发出**（等 powerGear=1 途中/下电帧刚发）断链
        //   也要交云端补锁；已发出落锁帧（leaveLockSent）仍不再重复。
        val leaveUnfinished = leaveCheck.isUnfinished || chainWaitingLock
        if (leaveUnfinished && reason !is BleLink.CloseReason.Normal && !leaveCheck.cloudNotified) {
            log("离开确认中断链 → 交云端兜底（" + reason.text + "）")
            notifyLeaveCloud("离开确认中断链（" + reason.text + "）")
        }
        leaveCheck.onSessionClosed()
        // 上电本地复核没等到结果就断链：如实落「未确认」（岛终态），否则用户既看不到成功也看不到失败。
        doorPower.onSessionClosed(at, reason.text)
        setPhase(if (authOk && !acting) Phase.READY else Phase.FAIL)
        link = null
        if (wasLinkOnly) {
            endedFromLinkOnly = true
            // 6.3.7：LINK_ONLY 结束（超时 / 被车机踢断）且云端未受理 → 上层进入预热抑制
            //   （直到广播 rssi ≥ enter 或 20 s 无帧才恢复认车即预热）。
            if (intent != Intent.CLOUD) {
                try {
                    onLinkOnlyEnded?.invoke("LINK_ONLY 链路结束：" + reason.text)
                } catch (t: Throwable) {
                    log("LINK_ONLY 结束回调异常：" + t.javaClass.simpleName)
                }
            }
        }
    }

    override fun onWriteFailed(frame: ByteArray, why: String, at: Long) {
        lastNow = at
        log("写失败：$why")
        if (acting) finishCtrl("控车帧没写出去：$why")
        // 栈重试用尽 ⇒ 帧确实没出网卡，解锁要回滚（6.1.9）
        if (ctrlCmd == BleFrameCodec.Cmd.UNLOCK) {
            abandonUnlock("写队列重试用尽：" + why)
        }
    }

    /**
     * 连接态 RSSI（`docs/110` §6）。
     *
     * 两件事：
     * 1. **喂信号** —— 转给 [onLinkSignal]，由上层以"收到一帧信号"提交给 `BleHitDetector`。
     *    设备被连上后会停止广播（12-13 实测 0 条），不喂信号的话 20 s 后状态机会判"人走远"
     *    并触发落锁 —— 人在往车走，车却锁了；
     * 2. **留样本** —— LEAVE_CHECK 相位的三帧递减趋势就靠这份环形缓冲。
     */
    override fun onRssi(rssi: Int, ok: Boolean, at: Long) {
        lastNow = at
        if (!ok) return
        lastLinkRssi = rssi
        rssiRx++
        // ★ 6.1.11：环形缓冲**常驻滚动喂帧**（原先只在 LEAVE_CHECK 里喂）——
        //   用户口径「-85、-90、-91 三帧，末帧过阈值即锁」要求跌破瞬间就有完整趋势，
        //   趋势帧必须包含跌破之前的帧。
        leaveCheck.recordRssi(at, rssi)
        // ★ 6.1.11 常驻离开检查（用户 2026-12-14）：任何活着的连接上，链路 RSSI 跌破 B
        //   且**解锁指令真下发过** → 拉起 LEAVE_CHECK，兜住"刚好有连接时走开"。
        //   纯预热（没发过解锁）不接 —— 车还锁着，锁没有意义。
        if (prodAuto && unlockDispatched && ConfigStore.bleAutoLock) {
            val b = cfg?.leaveB
            if (b != null && rssi < b) {
                beginLeaveCheck(lastNow) // 幂等；趋势判定在 LEAVE_CHECK 内做（末帧<B+递减+跨度）
            }
        }
        // 500 ms 一帧会把日志刷爆：每 4 条打一行（≈2 s），格式照 §13 的判读口径
        if (rssiRx == 1 || rssiRx % 4 == 0) {
            log("连接态 RSSI|src=link rssi=" + rssi + "|间隔=" + (if (lastRssiAt == 0L) 0 else at - lastRssiAt) + "ms")
        }
        lastRssiAt = at
        try {
            onLinkSignal?.invoke(rssi)
        } catch (t: Throwable) {
            log("喂信号异常：" + t.javaClass.simpleName)
        }
    }

    /** 最近一条连接态 RSSI（`Int.MIN_VALUE` = 还没读到过）。排障用。 */
    @Volatile
    var lastLinkRssi: Int = Int.MIN_VALUE
        private set

    private var rssiRx = 0
    private var lastRssiAt = 0L

    // ───────────── 内部 ─────────────

    /**
     * 导出文本：legacy 会话的**全部收发帧**（`legacy.txt`）。
     *
     * 【为什么必须单独一份】`report.md` 是 DK 族的状态矩阵（0x23/0x28/0x32…），
     * 老钥匙一帧都不会命中，导出里看着就是"什么都没发生"——19:25 那轮明明握手通过、
     * 控车回执也回来了，报告却写"0 条帧"。这份才是 legacy 的现场记录。
     */
    fun dump(): String = buildString {
        append("# legacy 直连会话\n")
        append("阶段=").append(phase).append('\n')
        val o = authOutcome
        append("认证=").append(
            when {
                o == null -> "未完成"
                o.ok -> "通过|" + o.detail
                else -> "失败|" + o.detail
            },
        ).append('\n')
        append("帧来源=").append(framesReport()).append('\n')
        append("控车=").append(ctrlNote ?: "（没下发过控车帧）").append('\n')
        append("会话=认证成功时刻=").append(authOkAt)
            .append(" | 时效上限=").append(SESSION_MAX_MS).append("ms\n")
        append("重试=握手").append(retries).append("|重连").append(relinkAttempts).append('\n')
        append("\n# 逐帧（ts_ms,dir,tag,hex）  dir: >> 我方发出 / << 车机应答\n")
        for (r in records) {
            append(r.at).append(',').append(r.dir).append(',')
                .append(r.tag).append(',').append(r.hex).append('\n')
        }
    }

    private fun finishCtrl(why: String) {
        acting = false
        ctrlNote = (ctrlNote ?: "（无应答帧）") + " | $why"
        // ★ 只有"这一轮 ACTING 真的该结束"才回到 READY：
        //   UNLOCKED 是在 ACTING 之后才进入的（解锁回执 → 开窗口），不能被这里打回 READY；
        //   WARMING / LEAVE_CHECK 同理（它们的控车是 writeCmd 发的，不动相位）。
        if (phase == Phase.ACTING) setPhase(if (authOk) Phase.READY else Phase.FAIL)
        log("控车观察结束：$why")
        // 解锁帧没拿到 result==1 的回执（超时 / 被拒）⇒ 岛如实落「解锁失败」。
        // 成功时 enterUnlocked 已把相位推到 UNLOCKED，这里不会误伤。
        if (ctrlCmd == BleFrameCodec.Cmd.UNLOCK && phase != Phase.UNLOCKED) {
            unlockIsland(com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_FAIL, lastNow)
        }
    }

    private fun setPhase(p: Phase) {
        if (phase == p) return
        phase = p
        log("阶段 → $p")
    }

    private fun record(at: Long, dir: String, tag: String, frame: ByteArray) {
        val hex = LegacyFrames.hexOf(frame)
        // 导出文件（legacy.txt）**一律全量**，不受日志限流影响 —— 限流只作用在 events.log。
        records.add(Record(at, dir, tag, hex))
        if (dir == ">>") {
            // 我方发出：控车/订阅/握手帧本来就少，且是排查第一手证据，全留
            log("$dir $tag ${frame.size}B $hex")
            return
        }
        noteRx(frame)
    }

    /**
     * 车机上行帧的日志策略（限流 + 记账）。
     *
     * 省略掉的行**一定会被 [flushRxStats] 报出来**，所以读日志的人永远能分清
     * "没收到这帧" 与 "被限流了"。
     */
    private fun noteRx(frame: ByteArray) {
        val type = if (frame.size > 2) frame[2].toInt() and 0xFF else -1
        rxCount[type] = (rxCount[type] ?: 0) + 1
        val now = lastNow
        // 全留的两种：控车回执（车动没动的唯一证据）、握手阶段的每一帧（握手过没过靠它）
        val must = type == 0x24 || phase == Phase.AUTHING || phase == Phase.LINKING
        val due = now - lastRxLogAt >= RX_LOG_GAP_MS || rxLogged >= RX_LOG_MAX_FRAMES
        if (must || due) {
            log("<< car 0x" + h2(type) + " " + frame.size + "B " + LegacyFrames.hexOf(frame))
            lastRxLogAt = now
            rxLogged = 0
        } else {
            rxLogged++
            rxTrimmed++
        }
    }

    /**
     * 周期性汇总：各类型收了多少帧 + **本窗省略了多少行**。
     *
     * 这一行是"日志可信"的关键：没有它，限流就等于静默丢证据。
     */
    private fun flushRxStats(now: Long, force: Boolean) {
        if (rxCount.isEmpty()) return
        if (!force && now - lastRxFlushAt < RX_FLUSH_MS) return
        lastRxFlushAt = now
        val s = rxCount.entries.sortedBy { it.key }
            .joinToString(" ") { (t, n) -> (if (t < 0) "?" else "0x" + h2(t)) + "×" + n }
        log(
            "收帧统计|" + s + "|本窗省略 " + rxTrimmed + " 行（同类型每 " +
                (RX_LOG_GAP_MS / 1000) + "s 或 " + RX_LOG_MAX_FRAMES + " 帧留 1 行）",
        )
        rxCount.clear()
        rxTrimmed = 0
    }

    private fun h2(v: Int): String = String.format(java.util.Locale.US, "%02X", v and 0xFF)

    private fun mask(phone: String): String =
        if (phone.length <= 4) phone else phone.take(3) + "****" + phone.takeLast(2)

    /** legacy 帧 20B 组装器：**按尾部 F5 FA 找 20B 窗口**，不认头字节。 */
    class LegacyAssembler {
        private val buf = ArrayList<Byte>()

        fun feed(data: ByteArray): List<ByteArray> {
            for (b in data) buf.add(b)
            val out = ArrayList<ByteArray>()
            var guard = 0
            while (guard++ < 256) {
                if (buf.size < 20) break
                // ★ 2026-12-10 修复（17:15 实测：链路统计收到车机 1 帧/20B，但记录 0 条）：
                //   旧版只认 5A/5B 开头 —— 而**车机应答帧是 A5 5A 开头**（与下发帧字节反序，
                //   qinl DK 实证 `a55a2ad6…`），整帧被静默吞掉。改为按尾部窗口找：
                //   下行 5AA5/5BB5…F5FA、上行 A55A/AA55…F5FA 通吃。
                var w = -1
                val last = buf.size - 20
                for (i in 0..last) {
                    if (buf[i + 18] == 0xF5.toByte() && buf[i + 19] == 0xFA.toByte()) { w = i; break }
                }
                if (w < 0) {
                    // 没有完整窗口：保留末尾 19B（可能是跨包帧的前缀），其余丢弃
                    if (buf.size > 19) {
                        val drop = buf.size - 19
                        for (k in 0 until drop) buf.removeAt(0)
                    }
                    break
                }
                if (w > 0) {
                    for (k in 0 until w) buf.removeAt(0) // 窗口前的噪声
                }
                val f = ByteArray(20)
                for (i in 0 until 20) f[i] = buf[i]
                for (i in 0 until 20) buf.removeAt(0)
                out.add(f)
            }
            return out
        }
    }
}
