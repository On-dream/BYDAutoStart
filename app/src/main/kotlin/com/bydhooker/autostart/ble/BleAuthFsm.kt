package com.bydhooker.autostart.ble

import java.util.Locale

/**
 * BLE 认证状态机（DK 新钥匙族）。**纯逻辑，无 Android 依赖、无 Handler、无线程**。
 *
 * 由调用方驱动：`start(now)` 起跑，之后每个事件（收到帧 / 定时 tick）都带上 `now`。
 * 这样做的目的不是"解耦好看"，而是**可测**：所有时序都能在 JVM 里用假时钟精确复现，
 * 包括那些只有实车才偶尔出现的坑。
 *
 * 握手序列（`docs/84` §6.1 / `WatchBleCrypto` 头注释）：
 *
 * ```
 * 唤醒(7B) ──wakeMs──► AppRnd(keyNo) ──等 2A D6──► 取 carRnd8 + keyState
 *    │ keyState≠1 ⇒ 换下一个 keyNo，同连接重发 AppRnd（间隔 keyNoGapMs）
 *    ▼
 * 认证帧 = seal(D8 ‖ FF×11) ──等 2B D8──► body[0]==1 ⇒ 成功
 * ```
 *
 * 从 qinl 的踩坑记录里固化成规则的六条（每一条都有对应测试）：
 *
 * 1. **绝不重发同一帧**。超时只抬档、只上报失败，由上层决定是否重连重来。
 *    两帧会让车机错位、此后不再回包（`BleAuthSession.kt:140`）。
 * 2. **换 keyNo 必须换新的 appRnd8**。会话密钥由 `dk‖carRnd‖appRnd` 派生，
 *    用旧 appRnd 配新应答会让认证帧必然解不开。
 * 3. **收到可接受的随机数应答后立刻离开等待态**。否则同一帧的第二份拷贝
 *    （重复上报）会再发一条认证帧 —— 这正是 3.20.71 那次"每步发两份"的根因。
 * 4. **看门狗跟着时序一起长**，不能写死（写死 2.5 s 会把慢车判死）。
 * 5. **`2B D8 60` 不重发同一帧，但必须换 keyNo 重来**（2026-12-13 修正）。
 *    原注释是"明确拒绝不重试"，被 qinl 的实测推翻：`keyState=1` 只说明槽位有钥匙，
 *    不代表槽位密钥就是我们的 dk —— 验签不过时要换槽问（C346BEEA7FE2：
 *    keyNo=3 死循环、keyNo=2 一次过）。重发同一帧才会把会话踢掉，换槽不会。
 * 6. **成功后才学时序**；失败不学，否则链路差的时候把超时越推越大。
 * 7. **AppRnd 与认证结果优先交给 so**（`createAppRndFrame` / `parseAuthResultFrame`）。
 *    自造帧会引入未定案的 CRC 口径（16/17），自算偏移会引入字段位置风险 ——
 *    两者出错的表现都和"keyNo 不对"一样，混在一起就无法排查。
 *
 * ⚠ 本类只负责"握手谈成"。订阅状态帧、写控车、断链重连都在上层
 * （[BleSessionManager] 与 [BleLink]），因为它们决定的是"会话生命周期"，不是"这一步回没回"。
 */
class BleAuthFsm(
    private val dkHex: String,
    private val cfg: AuthConfig = AuthConfig(),
    private val tuning: AuthTuning = AuthTuning(),
    /** 随机数源（测试注入固定值；生产用 SecureRandom）。仅软件造帧时用。 */
    private val random8: () -> ByteArray = {
        ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
    },
    /**
     * AppRnd 帧构造 —— **优先走 so**（`BtJniUtils.createAppRndFrame(keyNo)`）。
     *
     * ★ 2026-12-13（按 qinl 对齐）：qinl 全程用库造 AppRnd，因此它的 CRC 覆盖口径
     * 从来不需要我们猜；而我们自己造帧时 `APP_RND_CRC_LEN`（16 还是 17）至今未定案 ——
     * 口径错了车机会回 keyState=0 或干脆不回，与"keyNo 不对"完全同形，极难区分。
     *
     * 返回 null / 抛异常 ⇒ 回落 [BleFrameCodec.appRndFrame] 软件造帧。
     * 入参是 keyNo（0..255），返回整帧；**随机数要从帧的 [3..11) 取回**（so 内部生成的）。
     */
    private val appRndFrameOf: ((Int) -> ByteArray?)? = null,
    /**
     * 认证结果解析 —— **优先走 so**（`BtJniUtils.parseAuthResultFrame(payload16)`）。
     *
     * 我们手算的是 `body[0]`；qinl 走 so 解析，偏移风险为零。两条路同时留着：
     * so 返回 null / 抛异常才回落手算，日志里标出走的哪条。
     */
    private val authCodeOf: ((ByteArray) -> Int?)? = null,
    /** 写一帧；返回 false 表示栈拒收（不是车机拒绝，语义不同）。 */
    private val io: (ByteArray) -> Boolean,
    private val log: (tag: String, msg: String) -> Unit = { _, _ -> },
    private val onFinished: (AuthOutcome) -> Unit,
) {

    enum class State { IDLE, SCHEDULED, WAIT_RND, WAIT_AUTH, FINISHED }

    enum class Fail {
        /** 某一步等不到应答（真超时，非栈拒收）。 */
        TIMEOUT,
        /** 车机明确拒绝（`2B D8` 结果码 ≠ 1，常见 0x60）。 */
        REJECTED,
        /** keyNo 候选表试完仍不被认。 */
        KEY_EXHAUSTED,
        /** 链路断开（可能是官方 App 抢连，也可能是车机掐链）。 */
        DISCONNECTED,
        /** 整轮看门狗到期。 */
        WATCHDOG,
        /** 材料/编码不合法（dk 不是 hex、随机数长度不对等）。 */
        BAD_MATERIAL,
        /** 写特征值失败（栈拒收）。 */
        IO_ERROR,
        /** 调用方主动取消。 */
        CANCELLED,
    }

    class AuthConfig(
        /**
         * keyNo 候选（按顺序试）。
         *
         * ★ 2026-12-13：**必须够宽**。qinl `keyNoCandidates(stored)` 是
         * `[存值, 0, 1, 2, 3]` 去重取 5。理由见 [retryNextKeyNo]：
         * keyState=1 只说明"槽位有钥匙"，不代表"槽位密钥就是我们的 dk"，
         * 验签不过时要靠换槽找到正确那把 —— 只试一个号等于第一次试错就放弃整轮。
         */
        val keyNoCandidates: IntArray = intArrayOf(0, 1, 2, 3),
        /** 换号后重发 AppRnd 的间隔。 */
        val keyNoGapMs: Long = AuthTuning.KEY_NO_GAP_MS,
        /**
         * 随机数应答的主类型（上层用 so 的 `getBtResponseCodeExchangeRandom()` 填）。
         * 硬编码 0x2A 只在换版本/换车型时才可能失配，所以做成可注入。
         */
        val rndRespType: Int = 0x2A,
        /** 认证结果的主类型（上层用 so 的 `getBtResponseCodeNewBtKeyAuth()` 填）。 */
        val authRespType: Int = 0x2B,
    )

    class AuthOutcome(
        val ok: Boolean,
        val reason: Fail?,
        val detail: String,
        val carRnd8: ByteArray?,
        val appRnd8: ByteArray?,
        val keyNo: Int,
        val elapsedMs: Long,
        /** 本次实际发出的帧数（含每次 AppRnd 重试），探针用。 */
        val framesOut: Int,
        /** 试过的 keyNo 个数。 */
        val keyNoTries: Int,
        val tuning: String,
    )

    var state: State = State.IDLE
        private set

    private var roundStart = 0L
    private var roundDeadline = 0L
    private var stepDeadline = Long.MAX_VALUE

    /** 待执行动作（入参为触发时刻），null = 无。 */
    private var pendingAction: ((Long) -> Unit)? = null
    private var pendingDueAt = 0L

    private var keyNoIdx = 0
    private var keyNo = cfg.keyNoCandidates.firstOrNull() ?: 0
    private var appRnd8: ByteArray? = null
    private var carRnd8: ByteArray? = null

    private var appRndSentAt = 0L
    private var authSentAt = 0L
    private var framesOut = 0
    private var authFramesSent = 0
    private var keyNoTries = 0

    // ───────────────────────── 外部驱动 ─────────────────────────

    /** 起跑：发唤醒帧，并排下"到点发 AppRnd"。 */
    fun start(now: Long) {
        if (state != State.IDLE) return
        reset(now)
        if (BleCrypto.hexToBytes(dkHex) == null) {
            fail(Fail.BAD_MATERIAL, "dk 不是合法 hex（${BleCrypto.fingerprint(dkHex)}）", now)
            return
        }
        if (!write(BleFrameCodec.wakeFrame(), now)) {
            fail(Fail.IO_ERROR, "唤醒帧写失败（栈拒收）", now)
            return
        }
        log("AUTH_START", "唤醒已发出，候选 keyNo=${cfg.keyNoCandidates.joinToString(",")}" +
            "，看门狗=${roundDeadline - now}ms")
        // ⚠ 必须切到 SCHEDULED：否则 tick/onFrame 会因 IDLE 直接返回，整轮永远推不动
        state = State.SCHEDULED
        schedule(now + tuning.wakeGapMs()) { t -> sendAppRnd(t) }
    }

    /** 喂一帧车机上行。 */
    fun onFrame(f: BleFrameCodec.Frame, now: Long) {
        if (state == State.FINISHED || state == State.IDLE) return
        if (checkWatchdog(now)) return
        when (state) {
            State.WAIT_RND -> onFrameWaitRandom(f, now)
            State.WAIT_AUTH -> onFrameWaitAuth(f, now)
            // 两次发送之间的空档：收到的迟到帧一律丢弃 —— 多为上一步的重复上报，
            // 照收会把状态机推快一步（qinl 3.20.71 踩的就是这个）
            State.SCHEDULED -> log("AUTH_IGNORE", "空档期收到 type=${h2(f.type)}，忽略")
            else -> Unit
        }
    }

    /** 定时推进（调用方以 50 ms 左右节拍调用）。 */
    fun tick(now: Long) {
        if (state == State.FINISHED || state == State.IDLE) return
        if (checkWatchdog(now)) return

        val action = pendingAction
        if (action != null && now >= pendingDueAt) {
            pendingAction = null
            action(now)
            return
        }

        if (now < stepDeadline) return
        when (state) {
            State.WAIT_RND -> {
                tuning.onStepTimeout("appRnd")
                fail(Fail.TIMEOUT,
                    "AppRnd 应答超时 ${tuning.appRndMs()}ms（已抬档，不重发同一帧）", now)
            }
            State.WAIT_AUTH -> {
                tuning.onStepTimeout("auth")
                fail(Fail.TIMEOUT,
                    "认证结果超时 ${tuning.authMs()}ms（已抬档，不重发同一帧）", now)
            }
            else -> Unit
        }
    }

    /** 链路断开。 */
    fun onDisconnected(reason: String, now: Long) {
        if (state == State.FINISHED || state == State.IDLE) return
        fail(Fail.DISCONNECTED, "认证中被断开：$reason", now)
    }

    /** 调用方取消（例如上层要重连）。 */
    fun cancel(now: Long) {
        if (state == State.FINISHED || state == State.IDLE) return
        fail(Fail.CANCELLED, "调用方取消", now)
    }

    // ───────────────────────── 状态机内部 ─────────────────────────

    private fun onFrameWaitRandom(f: BleFrameCodec.Frame, now: Long) {
        // 主类型以 so 的 getBtResponseCodeExchangeRandom() 为准（cfg.rndRespType），
        // 子类型仍是 D6 —— 两者都命中才认，避免同类型的其它帧被当随机数应答。
        if (f.type == cfg.rndRespType) {
            if (f.sub != SUB_RANDOM) {
                log("AUTH_ODD", "随机数应答子类型异常 sub=${h2(f.sub)}（期望 ${h2(SUB_RANDOM)}）")
                return
            }
            handleRandom(f, now)
            return
        }
        when (f.type) {
            // 认证结果主类型（默认 2B）：在随机数阶段冒出来 ⇒ 车机直接拒了这一轮
            cfg.authRespType -> {
                val code = if (f.body.isNotEmpty()) f.body[0].toInt() and 0xFF else -1
                fail(Fail.REJECTED, "随机数阶段即被拒（2B D8 码=0x${h2(code)}）", now)
            }
            else -> log("AUTH_IGNORE",
                "等待随机数时收到 type=${h2(f.type)} sub=${h2(f.sub)}，忽略")
        }
    }

    private fun handleRandom(f: BleFrameCodec.Frame, now: Long) {
        val body = f.body
        if (body.size < 10) {
            fail(Fail.BAD_MATERIAL, "随机数应答长度异常 body=${body.size}", now)
            return
        }
        val keyState = body[0].toInt() and 0xFF
        val crcOk = body[9].toInt() and 0xFF
        if (keyState != 1) {
            // 车机不认这个 keyNo：换下一个号，同连接重发（间隔 keyNoGap）
            if (!retryNextKeyNo("keyState=$keyState", now)) {
                fail(Fail.KEY_EXHAUSTED,
                    "候选 keyNo 试完仍不认（试过 $keyNoTries 个，末次 keyState=$keyState）", now)
            }
            return
        }
        if (crcOk != 1) {
            fail(Fail.REJECTED, "随机数应答 CRC 校验位=0（carRnd 不可信）", now)
            return
        }
        val car = body.copyOfRange(1, 9)
        carRnd8 = car
        tuning.noteLatency("appRnd", now - appRndSentAt)
        log("AUTH_RND_OK", "keyNo=$keyNo carRnd=${BleCrypto.bytesToHex(car)}" +
            " 耗时=${now - appRndSentAt}ms")
        // ⚠ 必须先切状态再发下一帧（坑 3）
        state = State.SCHEDULED
        schedule(now + tuning.authGapMs()) { t -> sendAuth(t) }
    }

    /**
     * 换下一个 keyNo、同连接重发 AppRnd。
     *
     * ★ 2026-12-13（按 qinl 3.16.31 对齐）：**keyState≠1 与 认证结果≠1 共用这一条路**。
     *
     * qinl 的原话：`keyState=1` 只说明"这个槽位有钥匙"，**不代表这个槽位的密钥
     * 就是我们的 dk** —— 验签不过时必须换槽再问一次。它记录的实车证据是
     * 「C346BEEA7FE2：keyNo=3 死循环、keyNo=2 一次过」，即"=96 死循环"的根因
     * 不是密钥错，而是**候选没覆盖到对的槽位**。
     *
     * 我们原来在认证结果≠1 时直接判死（"明确拒绝不重试"），等于第一次试错就放弃整轮。
     *
     * @return false = 候选已耗尽，调用方判死
     */
    private fun retryNextKeyNo(reason: String, now: Long): Boolean {
        keyNoIdx++
        val next = cfg.keyNoCandidates.getOrNull(keyNoIdx)
        if (next == null) return false
        log("AUTH_KEY_NO",
            "$reason ⇒ 换 keyNo=$next 重发 AppRnd（同连接，第 ${keyNoIdx + 1}/${cfg.keyNoCandidates.size} 个）")
        keyNo = next
        // 先离开等待态，避免同一帧的重复拷贝再触发一次
        state = State.SCHEDULED
        schedule(now + cfg.keyNoGapMs) { t -> sendAppRnd(t) }
        return true
    }

    private fun onFrameWaitAuth(f: BleFrameCodec.Frame, now: Long) {
        if (f.type != cfg.authRespType || f.sub != SUB_AUTH) {
            log("AUTH_IGNORE",
                "等待认证结果时收到 type=${h2(f.type)} sub=${h2(f.sub)}，忽略")
            return
        }
        val (code, via) = parseAuthCode(f)
        if (code == 1) {
            tuning.noteLatency("auth", now - authSentAt)
            tuning.onRoundSuccess()
            finish(true, null, "认证通过（keyNo=$keyNo，keyNo 尝试 $keyNoTries 次，解析=$via）", now)
            return
        }
        // ★ 2026-12-13：**不再直接判死**。验签不过说明"这个槽位的密钥不是我们的 dk"，
        // 正确反应是换槽重问（见 retryNextKeyNo）。候选耗尽才判死。
        if (!retryNextKeyNo("认证结果=$code", now)) {
            fail(Fail.REJECTED,
                "车机拒绝认证（type=2B sub=D8 码=0x${h2(code)}，解析=$via）" +
                    " —— keyNo 候选 ${cfg.keyNoCandidates.joinToString("/")} 已试完", now)
        }
    }

    /**
     * 取认证结果码。
     *
     * @return (码, 来源) —— 来源用于日志：`so` = `parseAuthResultFrame`，`手算` = body[0]。
     */
    private fun parseAuthCode(f: BleFrameCodec.Frame): Pair<Int, String> {
        val viaSo = try {
            authCodeOf?.invoke(f.payload16)
        } catch (t: Throwable) {
            log("AUTH_IO", "so 解析认证结果异常：${t.javaClass.simpleName}，回落手算")
            null
        }
        if (viaSo != null) return (viaSo and 0xFF) to "so"
        return (if (f.body.isNotEmpty()) f.body[0].toInt() and 0xFF else -1) to "手算"
    }

    private fun sendAppRnd(now: Long) {
        if (state == State.FINISHED) return
        keyNoTries++
        var frame: ByteArray? = null
        var rnd: ByteArray? = null
        var via = "软件"
        // ① 优先 so：随机数由库生成、帧也从库里出 —— 与 qinl 完全同口径。
        //    这样 `APP_RND_CRC_LEN`（16/17 未定案）这个变量根本不存在。
        try {
            val f = appRndFrameOf?.invoke(keyNo)
            if (f != null && f.size >= 11) {
                frame = f
                // qinl：app8 = appRndFrame[3..11) —— 随机数要从库造的帧里取回
                rnd = f.copyOfRange(3, 11)
                via = "so"
            }
        } catch (t: Throwable) {
            log("AUTH_IO", "so 造 AppRnd 异常：${t.javaClass.simpleName}，回落软件造帧")
        }
        // ② 兜底：软件造帧（random8 可注入，JVM 单测仍能跑）
        if (frame == null || rnd == null) {
            // 坑 2：每次尝试都换新的 appRnd8
            val r = random8()
            if (r.size != 8) {
                fail(Fail.BAD_MATERIAL, "随机数长度=${r.size}", now)
                return
            }
            rnd = r
            frame = BleFrameCodec.appRndFrame(r, keyNo, BleFrameCodec.APP_RND_CRC_LEN)
            via = "软件"
            if (frame == null) {
                fail(Fail.BAD_MATERIAL, "AppRnd 造帧失败", now)
                return
            }
        }
        appRnd8 = rnd
        if (!write(frame, now)) {
            fail(Fail.IO_ERROR, "AppRnd 写失败（栈拒收）", now)
            return
        }
        state = State.WAIT_RND
        appRndSentAt = now
        stepDeadline = now + tuning.appRndMs()
        log("AUTH_APPRND", "keyNo=$keyNo via=$via appRnd=${BleCrypto.bytesToHex(rnd)}" +
            " 第 ${keyNoIdx + 1}/${cfg.keyNoCandidates.size} 个候选")
    }

    private fun sendAuth(now: Long) {
        if (state == State.FINISHED) return
        val car = carRnd8
        val app = appRnd8
        if (car == null || app == null) {
            fail(Fail.BAD_MATERIAL, "认证帧缺随机数（car/app）", now)
            return
        }
        val frame = BleFrameCodec.authFrame(dkHex, car, app)
        if (frame == null) {
            fail(Fail.BAD_MATERIAL, "认证帧造帧失败（dk 形态或随机数异常）", now)
            return
        }
        if (!write(frame, now)) {
            fail(Fail.IO_ERROR, "认证帧写失败（栈拒收）", now)
            return
        }
        authFramesSent++
        state = State.WAIT_AUTH
        authSentAt = now
        stepDeadline = now + tuning.authMs()
    }

    // ───────────────────────── 公共小件 ─────────────────────────

    private fun reset(now: Long) {
        roundStart = now
        roundDeadline = now + tuning.roundBudgetMs(cfg.keyNoCandidates.size)
        stepDeadline = Long.MAX_VALUE
        pendingAction = null
        pendingDueAt = 0L
        keyNoIdx = 0
        keyNo = cfg.keyNoCandidates.firstOrNull() ?: 0
        keyNoTries = 0
        appRnd8 = null
        carRnd8 = null
        framesOut = 0
        authFramesSent = 0
    }

    private fun write(frame: ByteArray, now: Long): Boolean {
        val ok = try {
            io(frame)
        } catch (t: Throwable) {
            log("AUTH_IO", "写帧异常：${t.javaClass.simpleName}")
            false
        }
        if (ok) framesOut++
        return ok
    }

    /** 排一个绝对时刻的延时动作。 */
    private fun schedule(dueAt: Long, action: (Long) -> Unit) {
        pendingAction = action
        pendingDueAt = if (dueAt < 0) 0 else dueAt
    }

    private fun h2(v: Int): String = String.format(Locale.US, "%02X", v and 0xFF)

    /** @return true = 已判失败（调用方应停止后续处理） */
    private fun checkWatchdog(now: Long): Boolean {
        if (now <= roundDeadline) return false
        fail(Fail.WATCHDOG,
            "整轮看门狗到期（预算 ${roundDeadline - roundStart}ms，各步=$tuning）", now)
        return true
    }

    private fun fail(reason: Fail, detail: String, now: Long) {
        finish(false, reason, detail, now)
    }

    private fun finish(ok: Boolean, reason: Fail?, detail: String, now: Long) {
        if (state == State.FINISHED) return
        state = State.FINISHED
        pendingAction = null
        val outcome = AuthOutcome(
            ok = ok,
            reason = reason,
            detail = detail,
            carRnd8 = carRnd8?.copyOf(),
            appRnd8 = appRnd8?.copyOf(),
            keyNo = keyNo,
            elapsedMs = now - roundStart,
            framesOut = framesOut,
            keyNoTries = keyNoTries,
            tuning = tuning.toString(),
        )
        log(if (ok) "AUTH_OK" else "AUTH_FAIL",
            "$detail ｜耗时=${outcome.elapsedMs}ms 帧数=$framesOut 认证帧=$authFramesSent")
        onFinished(outcome)
    }

    private companion object {
        /** 随机数应答子类型（`2A D6`）。 */
        const val SUB_RANDOM = 0xD6

        /** 认证结果子类型（`2B D8`）。 */
        const val SUB_AUTH = 0xD8
    }
}
