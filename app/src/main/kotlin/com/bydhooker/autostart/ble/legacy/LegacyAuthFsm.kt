package com.bydhooker.autostart.ble.legacy

import java.util.Locale

/**
 * 老钥匙（legacy）认证状态机 —— 纯逻辑、事件驱动、无 Android 依赖。
 *
 * 【序列】逐条对齐 qinl 的实车实现（`BleAuthSession.kt` 老钥匙分支 + 现场日志校准）：
 *
 * ```
 * 唤醒帧 → 200ms → 唤醒帧 → 200ms → 版本帧
 *   版本应答（type==版本码 且 parseVersion==1） → 立刻 KA 帧
 *   KA 应答（type==KA码 且 g2/verify 非 0）   → setSocG2 → 60ms → UserId 帧
 *   （UserId 后 60ms）→ Pwd 帧
 *   Pwd 应答（type==BtKeyUserInfo 且 ctrl==PwdCheck 且 isUserInfoAuthPass==1） → 通过
 * ```
 *
 * 【三条纪律】（每条都来自踩过的坑）
 * 1. **绝不重发同一帧**：车机会因重复帧错位，此后不回包 —— 超时就是失败，不重试同一帧。
 * 2. **应答码必须完全匹配**才继续：只看"收到包"会把别的广播/回执当成本步应答。
 * 3. **g2/verify 任一为 0 就判死**：g2 是 UserId/Pwd 帧密文的派生种子，
 *    没喂进去造出来的是废帧（车机静默丢弃，现象与"信号差"同形）。
 *
 * 【为什么它能在 JVM 里跑】所有 native 调用都藏在 [Frames] 接口后面；
 * 真实现是 `LegacyJni`，测试实现是假车（`tools/ble_verify/LegacyPump.kt`）。
 * 这样"序列/时序/判据"可以离线回归，只有"so 造出来的字节对不对"需要实车。
 */
class LegacyAuthFsm(
    private val frames: Frames,
    private val io: Io,
    private val log: (String) -> Unit,
) {

    /** 造帧与解析（真实现 = 原厂 so；测试实现 = 假车）。 */
    interface Frames {
        /**
         * 握手前置：`setBluetoothVersion(getBleProtocol()) + clearVerifyCode()`。
         * qinl 源码 3.14.79 实证这是老钥匙握手链路的**第一步**；缺了它 so 会话状态
         * 是上一轮的残留。返回 false 只记录不拦截（软兜底链路本来就没有这步）。
         */
        fun prepare(): Boolean = true

        fun wake(): ByteArray?
        fun version(): ByteArray?
        fun ka(): ByteArray?
        fun uid(phone: String): ByteArray?
        fun pwd(pwd: String): ByteArray?

        fun respType(payload: ByteArray): Int
        fun parseVersion(payload: ByteArray): Int
        fun parseG2(payload: ByteArray): Int
        fun parseVerifyCode(payload: ByteArray): Int
        fun setSocG2(g2: Int)
        fun respCtrlType(payload: ByteArray): Int
        fun authPass(payload: ByteArray): Int
        fun checkIkey(phone: String, pwd: String, verify: Int): Int

        fun expectVersionCode(): Int
        fun expectKaCode(): Int
        fun expectUserInfoCode(): Int
        fun expectPwdCheckCode(): Int
    }

    /** 写通道。用 `fun interface` 是为了测试侧能直接传 lambda。 */
    fun interface Io {
        /** 原样写一帧。false = 通道忙（由调用方重试，不算本状态机的失败）。 */
        fun write(frame: ByteArray): Boolean
    }

    /** 时序全部可调：不同车回包快慢不同，写死紧值会把"慢半拍"判死。 */
    class Tuning(
        val wakeGapMs: Long = 200L,
        val wakeToVersionMs: Long = 200L,
        val gapMs: Long = 60L,
        val versionTimeoutMs: Long = 3_000L,
        val kaTimeoutMs: Long = 3_000L,
        val authTimeoutMs: Long = 3_000L,
    )

    enum class State { IDLE, WAKING, WAIT_VERSION, WAIT_KA, SENDING_UID, WAIT_AUTH, DONE, FAIL }

    class Outcome(
        val ok: Boolean,
        val detail: String,
        val elapsedMs: Long,
        /** 每步实际耗时（版本/KA/认证），供自学习用。 */
        val stepMs: Map<String, Long>,
    )

    var state: State = State.IDLE
        private set

    private var cfg: Cfg? = null
    private var startedAt = 0L
    private var stepAt = 0L
    private var deadline = 0L
    private var pending: ((Long) -> Unit)? = null
    private var pendingAt = 0L
    private val stepMs = LinkedHashMap<String, Long>()

    /** 发出的帧计数（回归用：证明"绝不重发"）。 */
    var sentCount = 0
        private set

    private var outcome: Outcome? = null

    class Cfg(val phone: String, val pwd: String)

    fun start(now: Long, c: Cfg, tuning: Tuning = Tuning()): Boolean {
        if (state != State.IDLE) return false
        if (c.phone.isEmpty() || c.pwd.isEmpty()) {
            fail("缺 phone/pwd（老钥匙必须两者；扫码授权下发的才是车机认的那份）", now)
            return false
        }
        cfg = c
        t = tuning
        startedAt = now
        stepAt = now
        stepMs.clear()
        val okPre = try {
            frames.prepare()
        } catch (e: Throwable) {
            log("prepare 异常：" + e.javaClass.simpleName)
            false
        }
        if (!okPre) {
            // ★ 6.1.13：软件兜底已删除 —— so 前置都没走通，发任何替代帧车机也不认（版本 ver=-1），
            //   直接判握手失败更干净（省一次必然失败的等待，日志也不再伪装成"继续握手"）。
            fail("prepare 失败（so 不可用/前置调用异常）", now)
            return false
        }
        state = State.WAKING
        val w = frames.wake()
        if (w == null || w.isEmpty()) {
            fail("唤醒帧造不出来", now)
            return false
        }
        send(w, "唤醒①", now)
        schedule(now + tuning.wakeGapMs) { t2 -> sendWake2(t2) }
        return true
    }

    private var t: Tuning = Tuning()

    /** 车端整帧到了（payload = frame[2..18)，16B）。 */
    fun onPayload(p: ByteArray, now: Long) {
        if (state == State.IDLE || state == State.DONE || state == State.FAIL) return
        if (p.size < 2) return
        when (state) {
            State.WAIT_VERSION -> {
                val type = frames.respType(p)
                if (type != frames.expectVersionCode()) {
                    log("非版本应答 type=" + h2(type) + "，忽略")
                    return
                }
                stepMs["ver"] = now - stepAt
                val ver = frames.parseVersion(p)
                if (ver != 1) {
                    fail("版本号 ver=$ver（应为 1）", now)
                    return
                }
                log("版本应答 ver=1（${now - stepAt}ms）→ 立刻发 KA")
                pending = null
                sendKa(now)
            }
            State.WAIT_KA -> {
                val type = frames.respType(p)
                if (type != frames.expectKaCode()) {
                    log("非 KA 应答 type=" + h2(type) + "，忽略")
                    return
                }
                stepMs["ka"] = now - stepAt
                val g2 = frames.parseG2(p)
                val verify = frames.parseVerifyCode(p)
                log("KA 应答 g2=$g2 verify=$verify len=${p.size}")
                // g2 是 UserId/Pwd 密文的派生种子；verify 是 crc32 带符号值（可为大负数）。
                // ★ 2026-12-10 修正：原来 "g2<=0 || verify<=0" 过严 —— 17:48 实车 KA 应答
                //   g2=626 verify=-1347918217 被误杀。qinl 口径：只拒 -1 和 0（解析失败的哨兵值）。
                if (g2 == -1 || g2 == 0 || verify == -1 || verify == 0) {
                    fail("KA 应答解析失败 g2=$g2 verify=$verify", now)
                    return
                }
                // payload[9] 是状态位（0/0xFF 都算合格）
                if (p.size > 9) {
                    val st = p[9].toInt() and 0xFF
                    if (st != 0 && st != 0xFF) {
                        fail("KA 应答状态位 p9=0x" + h2(st), now)
                        return
                    }
                }
                try {
                    frames.setSocG2(g2)
                } catch (e: Throwable) {
                    fail("setSocG2 异常：" + e.javaClass.simpleName, now)
                    return
                }
                // checkIkeyValid 只记录不拦截：真实扫码钥匙恒返回 0，拦了整条链就断了
                val ck = try {
                    frames.checkIkey(framesPhone(), framesPwd(), verify)
                } catch (_: Throwable) {
                    -1000
                }
                log("checkIkeyValid=$ck（仅记录，不拦截）")
                state = State.SENDING_UID
                stepAt = now
                val f = frames.uid(framesPhone())
                if (f == null || f.isEmpty()) {
                    fail("UserId 帧造不出来（g2 是否已 setSocG2？）", now)
                    return
                }
                send(f, "UserId", now)
                schedule(now + t.gapMs) { t2 -> sendPwd(t2) }
            }
            State.WAIT_AUTH -> {
                val type = frames.respType(p)
                if (type != frames.expectUserInfoCode()) {
                    log("非认证应答 type=" + h2(type) + "，忽略")
                    return
                }
                val ctrl = frames.respCtrlType(p)
                if (ctrl != frames.expectPwdCheckCode()) {
                    log("认证应答 ctrl=" + h2(ctrl) + " 不是口令校验码，忽略")
                    return
                }
                val pass = frames.authPass(p)
                if (pass != 1) {
                    // 车机回了包但明确说"没通过"：继续等没有意义，但要与"超时"区分
                    fail("车机拒绝凭据（isUserInfoAuthPass=$pass）：授权账号常见，需车主扫码授权", now)
                    return
                }
                stepMs["auth"] = now - stepAt
                finish(true, "老钥匙握手通过", now)
            }
            else -> Unit
        }
    }

    fun tick(now: Long) {
        val p = pending
        if (p != null && now >= pendingAt) {
            pending = null
            p(now)
            return
        }
        if (state == State.WAIT_VERSION || state == State.WAIT_KA || state == State.WAIT_AUTH) {
            if (now >= deadline) {
                val what = when (state) {
                    State.WAIT_VERSION -> "版本帧"
                    State.WAIT_KA -> "KA 帧"
                    else -> "口令帧认证"
                }
                fail(what + "应答超时（" + (now - stepAt) + "ms）", now)
            }
        }
    }

    /** 链路断了：直接失败，且**不复用**（老钥匙会话不具备跨连接续作能力）。 */
    fun onDisconnected(now: Long, why: String) {
        if (state == State.IDLE || state == State.DONE || state == State.FAIL) return
        fail("断链：$why", now)
    }

    fun result(): Outcome? = outcome

    // ───────────── 内部 ─────────────

    private fun framesPhone(): String = cfg?.phone.orEmpty()
    private fun framesPwd(): String = cfg?.pwd.orEmpty()

    private fun sendWake2(now: Long) {
        val w = frames.wake()
        if (w == null || w.isEmpty()) {
            fail("唤醒帧②造不出来", now)
            return
        }
        send(w, "唤醒②", now)
        schedule(now + t.wakeToVersionMs) { t2 -> sendVersion(t2) }
    }

    private fun sendVersion(now: Long) {
        val f = frames.version()
        if (f == null || f.isEmpty()) {
            fail("版本帧造不出来", now)
            return
        }
        send(f, "版本帧", now)
        state = State.WAIT_VERSION
        stepAt = now
        deadline = now + t.versionTimeoutMs
    }

    private fun sendKa(now: Long) {
        val f = frames.ka()
        if (f == null || f.isEmpty()) {
            fail("KA 帧造不出来", now)
            return
        }
        send(f, "KA", now)
        state = State.WAIT_KA
        stepAt = now
        deadline = now + t.kaTimeoutMs
    }

    private fun sendPwd(now: Long) {
        val f = frames.pwd(framesPwd())
        if (f == null || f.isEmpty()) {
            fail("Pwd 帧造不出来", now)
            return
        }
        send(f, "Pwd", now)
        state = State.WAIT_AUTH
        stepAt = now
        deadline = now + t.authTimeoutMs
        log("口令帧已发，等认证应答")
    }

    /**
     * 写一帧。
     *
     * ⚠ `write` 返回 false 表示**通道忙**（Android 栈的 mDeviceBusy），不是"车机拒收"：
     * 统计上不加"已发出"，但仍计入 [frameCount]，由调用方退避后原帧重写 ——
     * 这不算"重发"（那一帧车机根本没收到）。
     */
    private fun send(f: ByteArray, tag: String, now: Long) {
        val ok = try {
            io.write(f)
        } catch (e: Throwable) {
            log("$tag 写异常：" + e.javaClass.simpleName)
            false
        }
        frameCount++
        if (ok) sentCount++
        log(">> $tag len=${f.size} ${hexHead(f)}" + if (!ok) " ⚠通道忙" else "")
    }

    /** 发出的帧总数（含通道忙的那些；回归里用它证明"没有重复发同一语义的帧"）。 */
    var frameCount = 0
        private set

    private fun schedule(dueAt: Long, action: (Long) -> Unit) {
        pending = action
        pendingAt = dueAt
    }

    private fun finish(ok: Boolean, why: String, now: Long) {
        if (state == State.DONE || state == State.FAIL) return
        state = if (ok) State.DONE else State.FAIL
        outcome = Outcome(ok, why, now - startedAt, LinkedHashMap(stepMs))
        log((if (ok) "✓ " else "✗ ") + why + "（" + (now - startedAt) + "ms）")
    }

    private fun fail(why: String, now: Long) = finish(false, why, now)

    private fun h2(v: Int): String = String.format(Locale.US, "%02X", v and 0xFF)

    private fun hexHead(b: ByteArray): String {
        val n = minOf(4, b.size)
        val sb = StringBuilder()
        for (i in 0 until n) sb.append(h2(b[i].toInt()))
        return sb.toString() + "…"
    }
}
