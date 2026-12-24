package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import java.util.Calendar

/**
 * BLE 判定用的配置口径（`docs/46` §6.2 / §6.3）—— 把「哪些键、怎么组合」集中在一处，
 * 让 BT 进程里的 hook 只关心"要不要判、阈值是多少"。
 *
 * 【为什么单独一个文件而不塞进 ConfigStore】
 * ConfigStore 只做「键 → 字段」的镜像，不含业务语义；这里的"息屏算不算口袋"、
 * "夜间要不要判"是业务规则，混进去会让宿主/NFC/三击的读者多背一层无关逻辑。
 */
object BleConfig {

    /** 是否具备判定的最低条件（开关 + 已绑定 MAC）。 */
    fun armed(): Boolean = ConfigStore.bleEnabled && ConfigStore.bleMac.isNotEmpty()

    /**
     * 解锁后**抑制"跌破 exit 就判离开"**的窗口长度（4.9.5，`docs/54`）。
     *
     * 取"开门上电的窗口期"（`ConfigStore.windowSeconds`，默认 60 s），与是否打开
     * 「BLE解锁自动上电」无关 —— 这是时间上的"人刚解锁、正在走过去"，不是上电功能的一部分。
     *
     * 【只抑制 exit，不抑制 gap（断帧 30 s）】两者性质不同：
     * · `exit` 是**噪声证据**：刚解锁时人在走动/掏兜/身体遮挡，本次实车 -74 → -91 → -81
     *   摆动 ±24 dB，单帧尖峰毫无意义；
     * · `gap` 是**物理证据**：车一直在播，30 s 一帧都收不到只可能是人走出链路预算（约 30 m 外）。
     *   这跟"刚解锁 3 秒"没有因果关系，不该被窗口期否定。
     *
     * 所以：窗口内 exit 不作数（状态保留 TRIGGERED），gap 照常复位。
     */
    fun lockQuietMs(): Long = BridgeContract.BLE_UNLOCK_QUIET_MS

    /**
     * 当前生效的进入阈值。
     *
     * 口袋 = 息屏（`D46-7`）：息屏时人体遮挡更严重，用更宽松的口袋阈值。
     * 口袋模式关掉时，息屏也用亮屏阈值。
     */
    fun enterFor(screenOn: Boolean): Int =
        if (!screenOn && ConfigStore.blePocket) ConfigStore.blePocketThreshold
        else ConfigStore.bleScreenThreshold

    /**
     * 退出（落锁）阈值。默认 `enter - 10`；用户可在「自定义落锁阈值」里改成绝对值。
     *
     * 【为什么要夹到 `enter - 1`】阈值都是负数，"不允许大于解锁阈值"翻译过来是
     * `exit <= enter`。但**相等时滞回带宽度为 0**：解完锁你绕到后备箱（RSSI 刚跌破 enter），
     * 连续两帧就满足"离开"条件 → 立刻落锁。所以下限取 `enter - 1`，保证至少有 1 dB 缓冲带。
     *
     * 自定义值还会与**当前生效**的 enter 夹一次：息屏用口袋阈值（更宽松）时，
     * 一个按亮屏阈值定的落锁值可能反而"高于"口袋 enter，这里兜住。
     */
    fun exitFor(enter: Int): Int {
        if (ConfigStore.bleLockCustom) {
            val v = ConfigStore.bleLockThreshold
            if (v < 0) return minOf(v, enter - 1)
        }
        return enter - BridgeContract.BLE_EXIT_DELTA_DB
    }

    /**
     * 建连确认离开的阈值 **A**（**广播口径**，`docs/110` §6.3）。
     *
     * 【与 [exitFor] 的区别】B（= exitFor）是**连接口径**的落锁判据，A 只是"值得建连去确认"
     * 的广播口径触发值。
     *
     * ★ 6.3.10（2026-12-23 用户拍板）：去掉设置页滑块，**固定 = 落锁阈值 + 10 dB**
     * （`exitFor(enter) + 10`；仍夹到 `enter - 1`，避免自定义落锁阈值贴近 enter 时 A ≥ enter
     * 导致站在车边就反复建连确认）。旧 `bleLeaveA` 配置键与 UI 一并删除；A 随解锁/落锁阈值
     * 联动（含自定义落锁阈值）自动推导，不再有独立配置。
     */
    fun leaveAFor(enter: Int): Int =
        minOf(exitFor(enter) + BridgeContract.BLE_LEAVE_A_OFFSET_DB, enter - 1)

    /**
     * 连接态判离开的阈值 **B**（连接口径）。直接复用现有「落锁阈值」滑块 ——
     * 它本来就是"信号跌破它即判人走了"，只是现在这个值由链路 RSSI 来比。
     */
    fun leaveBFor(enter: Int): Int = exitFor(enter)

    /**
     * 这一帧要不要参与**进入判定**（解锁）。
     *
     * 顺序：总开关/未绑定 → 夜间开关 → 亮屏/息屏（两者同权）。
     *
     * 【5.0.9 修：夜间开关必须挡在亮屏之前】此前第二行是 `if (screenOn) return true`，
     * 于是「夜间可用」在亮屏时**完全失效** —— 夜里手机在手上亮一下、走到车边就解锁。
     * 用户 2026-12-05 要求：没开夜间可用时，夜间**即使亮屏也不下发指令**。
     *
     * 注意「不判进入」≠「以为车走了」：[BleHitDetector.onFrame] 的 `judge=false`
     * 仍照常记账存活性并做离开判定，所以状态机会正常复位、不会挂住。
     *
     * 【4.5.0 起息屏恒判】原先还有一个「息屏BLE解锁」开关（`bleScreenOff`），关着时息屏
     * 一律不判。用户 2026-12-01 拍板去掉它、默认开——理由：这个开关只影响"要不要判"，
     * 不影响扫描频率（系统本来就在扫），关掉并不省电，却让"息屏走到车边不解锁"变成一个
     * 很难自诊断的故障。现在息屏侧唯一的开关是「夜间可用」。
     *
     * 夜间判定用「22:00–06:00」，与系统 `isAllowScan` 的口径一致（`docs/43` §3）。
     *
     * 【★ 2026-12-14 会话内夜豁免（用户口径）】
     * **一次会话开启后刚好跨过 22:00，会话持续期间夜间闸门不生效**，等锁车/下电
     * （会话结束）后才复位 —— 与 4.4.0 在 `isAllowScan` 里对 `TRIGGERED` 续扫的做法同源，
     * 现在把"会话"扩到预热/门窗口/离开确认，并且**判定侧也认同一件事**
     * （此前只续扫、判定侧照样停，会出现"还在扫、但永不解锁"的半截状态）。
     * 判据只有一处：[BleHitDetector.inSession]。
     *
     * @param screenOn 只为对称保留（将来若再按屏态细分）；当前不影响返回值。
     */
    @Suppress("UNUSED_PARAMETER")
    fun shouldJudge(screenOn: Boolean): Boolean {
        if (!armed()) return false
        // 会话内的夜豁免：先看有没有会话，再问夜间 —— 顺序反过来就永远豁免不到。
        if (nightBlocked() && !BleHitDetector.inSession()) return false
        return true
    }

    /**
     * 夜间且用户没开「夜间可用」⇒ **一切耗电的 BLE 动作都停**。
     *
     * `docs/67` D9：预热与唤醒都要发云端请求（都要花钱/花电），夜间关闭时不许绕过
     * 夜间开关去做。判定口径与 [shouldJudge] 完全一致（22:00–05:59）。
     */
    fun nightBlocked(): Boolean = isNight() && !ConfigStore.bleNight

    // 4.8.0：删除 `frameMode()` / `singleFrame()` —— 判定恒为单帧，不再有粒度这一维。

    /**
     * 「优化解锁体验」是否生效：把扫描参数锁在 66/660（10% 占空比）。
     *
     * 【与旧版「息屏提档」的区别】旧版靠 hook `isMiCarScan()` 让系统走数字车钥匙的
     * 100/1000/2 分支、且只在息屏那一刻生效；新版是直接写 66/660 并**反复重写**，
     * 亮屏息屏一致（用户 2026-11-27 拍板）。理由：本机实测息屏/亮屏会成对切换参数，
     * 只在息屏写会被下一次切换抹掉，表现为"开了优化但一帧都没变快"。
     */
    fun wantBoost(): Boolean =
        ConfigStore.bleEnabled && ConfigStore.bleBoost && ConfigStore.bleMac.isNotEmpty()

    /** 夜间续扫是否应当生效（`isAllowScan` 恒 true）。 */
    fun wantNightScan(): Boolean =
        ConfigStore.bleEnabled && ConfigStore.bleNight && ConfigStore.bleMac.isNotEmpty()

    // ---- 小时缓存：避免每帧 new Calendar（每秒最多几十帧）----
    private val cal = Calendar.getInstance()
    private var cachedHour = -1
    private var cachedAtMs = 0L

    /** 22:00–05:59 视为夜间。缓存 60 s，切小时也能在一个周期内纠正。 */
    @Synchronized
    fun isNight(): Boolean {
        val now = System.currentTimeMillis()
        if (now - cachedAtMs > 60_000L) {
            cal.timeInMillis = now
            cachedHour = cal.get(Calendar.HOUR_OF_DAY)
            cachedAtMs = now
        }
        return cachedHour >= 22 || cachedHour < 6
    }
}
