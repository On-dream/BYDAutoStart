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
     * 当前生效的进入阈值。
     *
     * 口袋 = 息屏（`D46-7`）：息屏时人体遮挡更严重，用更宽松的口袋阈值。
     * 口袋模式关掉时，息屏也用亮屏阈值。
     */
    fun enterFor(screenOn: Boolean): Int =
        if (!screenOn && ConfigStore.blePocket) ConfigStore.blePocketThreshold
        else ConfigStore.bleScreenThreshold

    /** 退出阈值（不上屏，防用户配成"退出比进入还严"）。 */
    fun exitFor(enter: Int): Int = enter - BridgeContract.BLE_EXIT_DELTA_DB

    /**
     * 这一帧要不要参与判定。
     *
     * 顺序：总开关/未绑定 → 亮屏（恒判）→ 息屏开关 → 夜间开关。
     * 夜间判定用「22:00–06:00」，与系统 `isAllowScan` 的口径一致（`docs/43` §3）。
     */
    fun shouldJudge(screenOn: Boolean): Boolean {
        if (!armed()) return false
        if (screenOn) return true
        if (!ConfigStore.bleScreenOff) return false
        if (isNight() && !ConfigStore.bleNight) return false
        return true
    }

    /**
     * 解锁判定粒度：1 = 单帧，2 = 双帧。**与屏幕状态无关**（3.5.0 起）。
     *
     * 【为什么不再按屏幕切换】此前是"息屏单帧 / 亮屏双帧"的隐式规则（3.4.8 拆分出来的），
     * 但它本质上是「快 vs 稳」的取舍，跟屏幕亮不亮没有因果关系 —— 用户 2026-11-27
     * 要求把它提成一个独立选项，自己在设置页选。
     */
    fun frameMode(): Int {
        if (!armed()) return BridgeContract.DEF_BLE_FRAME_MODE
        return if (ConfigStore.bleFrameMode == 2) 2 else 1
    }

    /** 单帧即命中（= 帧粒度为 1）。 */
    fun singleFrame(): Boolean = frameMode() == 1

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
