package com.bydhooker.autostart.ble

/**
 * 认证时序自学习（纯逻辑，无 Android / 无 JSON 依赖）。
 *
 * 为什么不能写死：同一套协议，不同车机回包速度差一个量级。qinl 的实测结论是
 * 「按车自学习、下限对齐原厂」，并且明确指出写死超时踩过两次坑：
 *
 * 1. 固定延时比原厂慢 ~760 ms（3.26.26 测量），认证整体变慢；
 * 2. **看门狗写死 2.5 s，比协议自己的 3 s 还短** ⇒ 慢车在 2.1~3.0 s 回帧时
 *    被自己判成失败（3.26.100）。
 *
 * 本类的口径（照抄 qinl `AuthTuning`，但去掉了 HashMap/JSON 依赖便于离线测试）：
 *
 * - 每一步有**下限**（原厂协议值，不可低于）与**上限**（9000 ms，6.2.6 起）；
 * - 某一步吃掉当前上限的 70%，或真的超时一次 ⇒ 该步 +1 s（封顶）；
 * - 连续 5 次成功 ⇒ 逐档回落（每次 −1 s，不低于下限）；
 * - 整轮看门狗 = 各步之和 + 余量，**永远跟着这些值一起变**，不另设常数。
 *
 * ★ 6.2.6（用户拍板）：单次应答等待上限 6 s → **9 s**，与 legacy 版本帧单次等待（9 s）统一；
 *   生产初始值直接用 [productionDefaults]（AppRnd/认证两步都从 9 s 起步），车机深睡时
 *   不再 2 s / 3 s 就判超时。等待是上界，正常车回包即推进、不受影响。
 *
 * ⚠ 学习的是"超时值"，**不是重发**：超时只抬档，绝不把同一帧再发一遍
 * （两帧会让车机错位、此后不再回包，`BleAuthSession.kt:140` 记过这个坑）。
 */
class AuthTuning(
    /** 唤醒 → AppRnd 的间隔（原厂 200 ms 级）。 */
    var wakeMs: Long = FLOOR_WAKE_MS,
    /** AppRnd 应答等待。 */
    var appRndMs: Long = FLOOR_APPRND_MS,
    /** 随机数应答 → 认证帧的间隔。 */
    var authGapMs: Long = FLOOR_GAP_MS,
    /** 认证结果等待。 */
    var authMs: Long = FLOOR_AUTH_MS,
) {

    private var successStreak = 0

    fun appRndMs(): Long = appRndMs

    fun authMs(): Long = authMs

    fun wakeGapMs(): Long = wakeMs

    fun authGapMs(): Long = authGapMs

    /**
     * 记一次实际耗时。只在**成功收到应答**时调用。
     *
     * 判据「吃掉当前上限的 70%」而不是「超过 70%」：吃满七成才说明这一档对这台车
     * 偏紧，留三成抖动余量。低于这个量级不加档，否则慢车快车一起被推高，认证越跑越慢。
     */
    fun noteLatency(step: String, ms: Long) {
        when (step) {
            "appRnd" -> appRndMs = bumpIfTight(appRndMs, ms)
            "auth" -> authMs = bumpIfTight(authMs, ms)
            "wake" -> wakeMs = bumpIfTight(wakeMs, ms)
        }
    }

    /** 真超时：直接 +1 档（只抬超时，不重发帧）。 */
    fun onStepTimeout(step: String) {
        when (step) {
            "appRnd" -> appRndMs = raised(appRndMs)
            "auth" -> authMs = raised(authMs)
            "wake" -> wakeMs = raised(wakeMs)
        }
    }

    /** 一次认证成功：记连击，够 5 次就整体回落一档。 */
    fun onRoundSuccess() {
        if (successStreak < 5) successStreak++
        if (successStreak >= 5) {
            successStreak = 0
            appRndMs = lowered(appRndMs, FLOOR_APPRND_MS)
            authMs = lowered(authMs, FLOOR_AUTH_MS)
            wakeMs = lowered(wakeMs, FLOOR_WAKE_MS)
            authGapMs = lowered(authGapMs, FLOOR_GAP_MS)
        }
    }

    /**
     * 整轮看门狗（ms）。
     *
     * **必须**由这里算，不在调用方写常数 —— qinl 的 2.5 s 常数就是这么把慢车判死的。
     *
     * ★ 2026-12-13：**每一轮都按满编预算**。原来第 2 个及以后的候选只加
     * `appRndMs + KEY_NO_GAP_MS`，隐含假设"失败只发生在随机数阶段"。但现在
     * 认证结果≠1 也会换 keyNo 重来（`BleAuthFsm.retryNextKeyNo`，qinl 3.16.31 口径），
     * 那一轮还要等 `authMs`（默认 3 s）。按旧公式，5 个候选会在第 3~4 个中途被
     * 看门狗判死，日志会写"整轮看门狗到期"——把策略问题伪装成链路问题。
     *
     * @param attempts keyNo 候选个数（每个候选都可能走满"AppRnd → 认证结果"一整圈）
     */
    fun roundBudgetMs(attempts: Int): Long {
        val n = attempts.coerceAtLeast(1)
        val perTry = appRndMs + KEY_NO_GAP_MS + authGapMs + authMs
        return wakeMs + n.toLong() * perTry + WATCHDOG_MARGIN_MS
    }

    private fun bumpIfTight(cur: Long, actual: Long): Long =
        if (actual * 10 >= cur * 7) raised(cur) else cur

    private fun raised(cur: Long): Long = (cur + STEP_MS).coerceAtMost(CAP_MS)

    private fun lowered(cur: Long, floor: Long): Long = (cur - STEP_MS).coerceAtLeast(floor)

    // ───────────── 落盘（无 JSON 依赖，行式 k=v） ─────────────

    fun toWire(): String = "v1;wake=$wakeMs;app=$appRndMs;gap=$authGapMs;auth=$authMs;ok=$successStreak"

    override fun toString(): String =
        "唤醒间隔=${wakeMs}ms 随机数=${appRndMs}ms 认证间隔=${authGapMs}ms 认证=${authMs}ms 连击=$successStreak"

    companion object {
        const val FLOOR_WAKE_MS = 200L
        const val FLOOR_GAP_MS = 60L
        const val FLOOR_APPRND_MS = 2000L
        const val FLOOR_AUTH_MS = 3000L
        /** 单次应答等待上限（6.2.6：6 s → 9 s，与 legacy 版本帧单次等待统一）。 */
        const val CAP_MS = 9000L
        const val STEP_MS = 1000L
        const val KEY_NO_GAP_MS = 200L
        const val WATCHDOG_MARGIN_MS = 800L

        /** 从未学过 / 解析失败时的默认值（= 原厂下限）。 */
        fun defaults(): AuthTuning = AuthTuning()

        /**
         * 生产用的初始时序（6.2.6）：「等车机应答」的 AppRnd / 认证结果两步都从**上限 9 s**
         * 起步，与 legacy 版本帧单次等待统一。之后仍按同一套规则学习：连续 5 次成功逐档
         * 回落（不低于 [FLOOR_APPRND_MS] / [FLOOR_AUTH_MS]），真超时再抬档（封顶 9 s）。
         */
        fun productionDefaults(): AuthTuning = AuthTuning(appRndMs = CAP_MS, authMs = CAP_MS)

        /**
         * 解析 [toWire] 的输出。任何字段缺失/非法都回落到默认值 ——
         * 时序文件坏掉不该让功能变砖，最多回到"慢一点"。
         */
        fun fromWire(s: String?): AuthTuning {
            val t = AuthTuning()
            if (s.isNullOrBlank()) return t
            for (part in s.split(';')) {
                val kv = part.split('=', limit = 2)
                if (kv.size != 2) continue
                val v = kv[1].toLongOrNull() ?: continue
                when (kv[0].trim()) {
                    "wake" -> t.wakeMs = v.coerceIn(FLOOR_WAKE_MS, CAP_MS)
                    "app" -> t.appRndMs = v.coerceIn(FLOOR_APPRND_MS, CAP_MS)
                    "gap" -> t.authGapMs = v.coerceIn(FLOOR_GAP_MS, CAP_MS)
                    "auth" -> t.authMs = v.coerceIn(FLOOR_AUTH_MS, CAP_MS)
                    "ok" -> t.successStreak = v.coerceIn(0, 5).toInt()
                }
            }
            return t
        }
    }
}
