package com.bydhooker.autostart.bridge

import android.content.SharedPreferences
import com.bydhooker.autostart.core.CredentialVault
import com.bydhooker.autostart.core.EventLog

/**
 * 宿主侧 Remote Preferences **只读**访问（裁定 G：被 Hook 侧只读为框架设计，
 * `06` §9.1；P1-2 真机已验证「设置页写 → 宿主收」全链路）。
 *
 * 职责：
 * - 持有宿主侧只读 SharedPreferences 引用（XposedInterface.getRemotePreferences）
 * - 注册 OnSharedPreferenceChangeListener（框架 Diff 推送，无需重启——P1-2 实测）
 * - 把变更分派给：ConfigStore（配置键）/ CredentialVault（凭据键）
 */
object RemotePrefs {

    @Volatile private var prefs: SharedPreferences? = null

    private val configListener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
        if (key == null || !BridgeContract.ALL_KEYS.contains(key)) return@OnSharedPreferenceChangeListener
        if (BridgeContract.CRED_KEYS.contains(key)) {
            // 凭据键：收集当前组内全部凭据键后交给 CredentialVault（保证原子性）
            val snapshot = HashMap<String, Any?>(BridgeContract.CRED_KEYS.size)
            for (k in BridgeContract.CRED_KEYS) {
                snapshot[k] = sp.all[k]
            }
            snapshot[BridgeContract.KEY_CRED_PRESENT] = sp.all[BridgeContract.KEY_CRED_PRESENT]
            com.bydhooker.autostart.core.ModuleBridgeHost.onCredKeyChanged(snapshot)
        } else {
            ConfigStore.onRemoteChanged(key)
        }
    }


    /** 宿主进程内初始化（onPackageLoaded 后；幂等）。 */
    fun init(prefs: SharedPreferences?) {
        if (prefs == null || this.prefs != null) return
        this.prefs = prefs
        try {
            prefs.registerOnSharedPreferenceChangeListener(configListener)
            EventLog.info("BRIDGE", "宿主侧只读桥已注册（Remote Preferences，框架推送）")
            // 快照自愈（2026-11-08 真机缺口）：Listener 只推**变更**不推初值——
            // 宿主重启后凭据/配置若错过实时推送将永久丢失（授权当日实测命中）。
            // 主动读全量快照补齐：凭据组喂 CredentialVault、配置键喂 ConfigStore。
            val all = try { prefs.all } catch (_: Throwable) { null } ?: return
            val present = all[BridgeContract.KEY_CRED_PRESENT]
            val hasCred = BridgeContract.CRED_KEYS.any { all.containsKey(it) }
            if (present == false) {
                // ★ 2026-11-09 修复：`cred.present=false` 是**持久化的清除意图**。
                // 原实现只看 hasCred → 设置页清除时宿主若离线，Listener 不触发，
                // 重启后这里 hasCred=false 又不清理，`CredentialVault.init` 已把
                // Keystore 里的凭据装回来 → 清除无效。
                EventLog.info("CRED", "启动快照：cred.present=false（清除请求）→ 清除本地凭据")
                com.bydhooker.autostart.core.ModuleBridgeHost.onCredKeyChanged(
                    mapOf(BridgeContract.KEY_CRED_PRESENT to false))
            } else if (hasCred) {
                val snapshot = HashMap<String, Any?>(BridgeContract.CRED_KEYS.size)
                for (k in BridgeContract.CRED_KEYS) snapshot[k] = all[k]
                com.bydhooker.autostart.core.ModuleBridgeHost.onCredKeyChanged(snapshot)
            }
            for (k in BridgeContract.ALL_KEYS) {
                if (all.containsKey(k) && !BridgeContract.CRED_KEYS.contains(k)) {
                    ConfigStore.onRemoteChanged(k)
                }
            }
        } catch (t: Throwable) {
            EventLog.warn("BRIDGE_UNAVAILABLE", "桥注册失败：${t.javaClass.simpleName}")
        }
    }

    /** 读配置（宿主侧只读；键不存在返回 null，由 ConfigStore 用默认值兜底）。 */
    fun getString(key: String): String? = try {
        prefs?.getString(key, null)
    } catch (_: Throwable) {
        null
    }

    fun getBoolean(key: String): Boolean? = try {
        prefs?.getBoolean(key, false)?.takeIf { prefs?.all?.containsKey(key) == true }
    } catch (_: Throwable) {
        null
    }

    fun getInt(key: String): Int? = try {
        val all = prefs?.all
        if (all?.containsKey(key) == true) (all[key] as? Number)?.toInt() else null
    } catch (_: Throwable) {
        null
    }

    /**
     * 读**原始值**（保持写入时的类型：`Boolean` / `Int` / `String`）；键不存在返回 null。
     *
     * T07 修复（2026-11-08 真机）：设置页用 `putBoolean/putInt` 写，宿主侧若统一用
     * [getString] 读会抛 `ClassCastException` 被吞成 null → 所有非字符串配置
     * 静默回落默认值（实测 `enabled=true` 被读成 false，M2 直接 GATE_SKIP 总开关关闭）。
     * 配置键一律走本方法，由 [ConfigStore] 按类型解释。
     */
    fun getAny(key: String): Any? = try {
        prefs?.all?.get(key)
    } catch (_: Throwable) {
        null
    }
}

/**
 * 配置内存镜像（宿主侧；来源 = remote prefs 推送，缺省用 `15` §6.2 默认值）。
 * 独立于 RemotePrefs 以便 Gate/StatusPoller 同步读（无锁开销）。
 */
object ConfigStore {
    @Volatile var enabled: Boolean = BridgeContract.DEF_WINDOW_SECONDS.let { true }
        private set
    @Volatile var mode: String = "M1"
        private set

    // ---- NFC 方案（`docs/30` §3.1；2026-11-11 22:5x）----
    /** NFC 方案总开关，默认关（新功能默认不改变既有行为）。 */
    @Volatile var nfcEnabled: Boolean = false
        private set

    /** NFC 方案模式："M1" / "M2"（与 APP 方案的 mode 独立）。 */
    @Volatile var nfcMode: String = "M1"
        private set

    /** 用户选中的触发卡 AID（hex 小写）；空 = 不触发（R-AID-7）。 */
    @Volatile var nfcSelectedAid: String = ""
        private set

    // ---- 三击电源键自动上电（`docs/125`；6.3.0）----
    // 三击解锁后是否继续上电 + M1/M2，**独立于 APP 方案的 [enabled] / [mode]**。
    // 默认 true / M1：与旧版（三击复用 APP 默认值）一致；存量迁移在
    // `XposedServiceGate.loadInto()` 里按 APP 当时的 enabled/mode 一次性写入。
    @Volatile var tripleAutoPower: Boolean = true
        private set
    @Volatile var triplePowerMode: String = "M1"
        private set

    // ---- BLE 接近解锁（`docs/46` §7；2026-11-25）----
    //
    // 与 NFC 同理：每个执行进程各读一份 remote prefs 快照。**默认值以"不改变既有行为"为准**：
    // 总开关关、自动上电关、夜间关、口袋关。
    // （4.5.0 起息屏恒判，原先的「息屏可用」开关已删除。）
    @Volatile var bleEnabled: Boolean = false
        private set
    @Volatile var bleAutoPower: Boolean = false
        private set
    @Volatile var blePowerMode: String = "M1"
        private set

    /** 优化解锁体验：锁定 66/660（10% 占空比）并被改写后重写。默认关。 */
    @Volatile var bleBoost: Boolean = false
        private set

    /** 解锁校验车况（2026-12-07）：打开后只有 `powerGear != 3`（下电）才解锁。默认关。 */
    @Volatile var bleUnlockPowerCheck: Boolean = BridgeContract.DEF_BLE_UNLOCK_POWER_CHECK
        private set

    /** 离车落锁（4.3.0）：人离开后自动 LOCKDOOR。默认关。 */
    @Volatile var bleAutoLock: Boolean = BridgeContract.DEF_BLE_AUTO_LOCK
        private set

    /** 落锁下电（4.3.0；下发 CLOSEAIR，实车确认会下电，见 `BridgeContract.CMD_CLOSE_AIR`）。默认关，依赖 [bleAutoLock]。 */
    @Volatile var bleAutoLockPowerOff: Boolean = BridgeContract.DEF_BLE_AUTO_LOCK_POWER_OFF
        private set

    /** 自定义落锁阈值（4.7.0）：关 = 用 `解锁阈值 - 10 dB`。 */
    @Volatile var bleLockCustom: Boolean = BridgeContract.DEF_BLE_LOCK_CUSTOM
        private set

    /** 落锁阈值绝对值（dBm，负数）。0 = 未设置。不得大于解锁阈值。 */
    @Volatile var bleLockThreshold: Int = BridgeContract.DEF_BLE_LOCK_THRESHOLD
        private set
    @Volatile var blePocket: Boolean = false
        private set
    @Volatile var bleNight: Boolean = false
        private set
    @Volatile var bleScreenThreshold: Int = BridgeContract.DEF_BLE_SCREEN_THRESHOLD
        private set
    @Volatile var blePocketThreshold: Int = BridgeContract.DEF_BLE_POCKET_THRESHOLD
        private set
    @Volatile var bleMac: String = ""
        private set
    @Volatile var bleName: String = ""
        private set

    /**
     * 车机蓝牙（BR/EDR）MAC（`docs/79`）。空 = 用户没选 ⇒ 车机 BT 判据全部不生效。
     *
     * 【与 [bleMac] 的区别】**必须分开存**：`bleMac` 是车旁 BLE 广播目标（`BYD BLE3`），
     * 车机 BR/EDR 是另一个地址（`docs/74 §4` 实测 …1A:9A vs …EC:A3）。
     */
    @Volatile var bleCarBtMac: String = ""
        private set

    // ---- BLE 本地直连（6.0.0，`docs/109`）----
    //
    // 默认值一律“不改变既有行为”：开关关、材料空、标定空（= 保守模式）。
    // 注意这几个键**必须**同时出现在 `XposedServiceGate.buildBleConfigText` 里，
    // 否则文件主通道（蓝牙进程冷启动真正读的那份）里没有它们。
    @Volatile var bleDirectDk: String = ""
        private set
    @Volatile var bleDirectKeyNo: Int = 0
        private set

    /** 备选 keyNo；-1 = 未设置（用 [bleDirectKeyNo]）。 */
    @Volatile var bleDirectKeyNoAlt: Int = -1
        private set
    @Volatile var bleDirectCalib: String = ""
        private set

    /** 完整钥匙材料文本（[com.bydhooker.autostart.ble.KeyMaterial.toText]）。空 = 无材料。 */
    @Volatile var bleDirectMaterial: String = ""
        private set

    // ---- 靠近解锁：预热建连 + 连接态判据（`docs/110`，2026-12-13）----

    // 6.3.1（`docs/126`）：断连冷却去滑块、固定 60 s —— 删除 `bleWarmCooldownSec` 镜像字段。

    /** 开门检测窗口（秒）：解锁后到下发上电的最长等待。默认 60。 */
    @Volatile var bleDoorWindowSec: Int = BridgeContract.DEF_BLE_DOOR_WINDOW_SEC
        private set

    @Volatile var windowSeconds: Int = BridgeContract.DEF_WINDOW_SECONDS
        private set

    /**
     * 原「轮询间隔」滑块（ms）。**2026-12-08（5.1.10）起语义 = 两轮之间的最小间隔**，
     * 不再是 tick 间隔（tick 固定 [BridgeContract.RT_POLL_GAP_MS]）。
     *
     * 消费一律走 [pollCycleMinMs]（带 clamp），不要直接读它 ——
     * 存量 prefs 里可能还是旧语义的 `1000`。
     */
    @Volatile var pollIntervalMs: Int = BridgeContract.DEF_POLL_INTERVAL_MS
        private set

    /**
     * 周期制「两轮最小间隔」的**运行时值**（ms），已 clamp 到滑块支持的 2.5~4.5 s。
     *
     * 消费点：`StatusPoller.tick()` 与 `CommandSender.verifyInternal()` 的
     * `sinceLastStart >= …` 门槛。
     *
     * 【2026-12-09 5.1.12：3 000 → 2 500】地板改从真实触发起算（F3）后，MIN 多出约 0.35 s
     * 的唤醒偏移，落到 1 s tick 网格上会整整多等一格（实测 4 s 一轮，`docs/94` §4）。
     * 取 2.5 s 后 tick 3 即可开门（`3.0−0.35 ≥ 2.5`），回到 3 s 一格。
     */
    val pollCycleMinMs: Long
        get() = pollIntervalMs
            .coerceIn(
                BridgeContract.POLL_CYCLE_MIN_MS.toInt(),
                BridgeContract.POLL_CYCLE_MIN_MAX_MS.toInt(),
            )
            .toLong()
    @Volatile var doorOpenValue: Int = BridgeContract.DEF_DOOR_OPEN_VALUE
        private set
    @Volatile var connectTimeoutMs: Int = BridgeContract.DEF_CONNECT_TIMEOUT_MS
        private set
    @Volatile var readTimeoutMs: Int = BridgeContract.DEF_READ_TIMEOUT_MS
        private set
    @Volatile var verifyDelayMs: Int = BridgeContract.DEF_VERIFY_DELAY_MS
        private set
    @Volatile var verifyRetry: Int = BridgeContract.DEF_VERIFY_RETRY
        private set

    /**
     * remote prefs 变更（配置键）→ 更新内存镜像；未知键忽略。
     *
     * T07 修复：**按写入类型解释**（设置页 `putBoolean`/`putInt`/`putString`），
     * 不再统一 `getString` —— 后者对非字符串值抛 CCE 被吞成 null，导致
     * `enabled` 恒为 false（真机 23:48:33 `GATE_SKIP 总开关关闭` 的根因）。
     */
    /**
     * 从**一份 prefs 全量快照**回填（2026-11-12 执行层迁移新增）。
     *
     * 【为什么不复用 onRemoteChanged】那条路走 `RemotePrefs.getAny(key)`，
     * 依赖宿主进程里的 `RemotePrefs.prefs`。而模块 App 进程**没有**这个句柄
     * （它只能通过 `XposedServiceGate` 拿 `XposedService.getRemotePreferences`），
     * 所以模块侧要执行判断时必须直接吃一份 `getAll()` 的结果。
     *
     * 调用点：`XposedServiceGate.loadInto`（首次绑定）与 `NfcWakeProvider`（每次刷卡前，
     * 保证配置是最新的——用户可能刚切了执行位置/模式）。
     */
    fun syncFromSnapshot(all: Map<String, *>) {
        (all[BridgeContract.KEY_ENABLED] as? Boolean)?.let { enabled = it }
        (all[BridgeContract.KEY_MODE] as? String)?.let { if (it.isNotEmpty()) mode = it }
        (all[BridgeContract.KEY_WINDOW_SECONDS] as? Number)?.let { windowSeconds = it.toInt() }
        (all[BridgeContract.KEY_POLL_INTERVAL_MS] as? Number)?.let { pollIntervalMs = it.toInt() }
        (all[BridgeContract.KEY_DOOR_OPEN_VALUE] as? Number)?.let { doorOpenValue = it.toInt() }
        (all[BridgeContract.KEY_CONNECT_TIMEOUT_MS] as? Number)?.let { connectTimeoutMs = it.toInt() }
        (all[BridgeContract.KEY_READ_TIMEOUT_MS] as? Number)?.let { readTimeoutMs = it.toInt() }
        (all[BridgeContract.KEY_VERIFY_DELAY_MS] as? Number)?.let { verifyDelayMs = it.toInt() }
        (all[BridgeContract.KEY_VERIFY_RETRY] as? Number)?.let { verifyRetry = it.toInt() }
        // NFC（`docs/30`）
        (all[BridgeContract.KEY_NFC_ENABLED] as? Boolean)?.let { nfcEnabled = it }
        (all[BridgeContract.KEY_NFC_MODE] as? String)?.let { if (it.isNotEmpty()) nfcMode = it }
        (all[BridgeContract.KEY_NFC_SELECTED_AID] as? String)?.let { nfcSelectedAid = it }
        // 三击自动上电（`docs/125`）
        (all[BridgeContract.KEY_TRIPLE_AUTO_POWER] as? Boolean)?.let { tripleAutoPower = it }
        (all[BridgeContract.KEY_TRIPLE_POWER_MODE] as? String)?.let {
            if (it.isNotEmpty()) triplePowerMode = it
        }
        // BLE（`docs/46`）
        (all[BridgeContract.KEY_BLE_ENABLED] as? Boolean)?.let { bleEnabled = it }
        (all[BridgeContract.KEY_BLE_AUTO_POWER] as? Boolean)?.let { bleAutoPower = it }
        (all[BridgeContract.KEY_BLE_POWER_MODE] as? String)?.let { if (it.isNotEmpty()) blePowerMode = it }
        (all[BridgeContract.KEY_BLE_BOOST] as? Boolean)?.let { bleBoost = it }
        (all[BridgeContract.KEY_BLE_UNLOCK_POWER_CHECK] as? Boolean)?.let { bleUnlockPowerCheck = it }
        (all[BridgeContract.KEY_BLE_AUTO_LOCK] as? Boolean)?.let { bleAutoLock = it }
        (all[BridgeContract.KEY_BLE_AUTO_LOCK_POWER_OFF] as? Boolean)?.let { bleAutoLockPowerOff = it }
        (all[BridgeContract.KEY_BLE_LOCK_CUSTOM] as? Boolean)?.let { bleLockCustom = it }
        (all[BridgeContract.KEY_BLE_LOCK_THRESHOLD] as? Number)?.let { bleLockThreshold = it.toInt() }
        (all[BridgeContract.KEY_BLE_POCKET] as? Boolean)?.let { blePocket = it }
        (all[BridgeContract.KEY_BLE_NIGHT] as? Boolean)?.let { bleNight = it }
        (all[BridgeContract.KEY_BLE_SCREEN_THRESHOLD] as? Number)?.let { bleScreenThreshold = it.toInt() }
        (all[BridgeContract.KEY_BLE_POCKET_THRESHOLD] as? Number)?.let { blePocketThreshold = it.toInt() }
        (all[BridgeContract.KEY_BLE_MAC] as? String)?.let { bleMac = it }
        (all[BridgeContract.KEY_BLE_NAME] as? String)?.let { bleName = it }
        (all[BridgeContract.KEY_BLE_CAR_BT_MAC] as? String)?.let { bleCarBtMac = it }
        // BLE 本地直连（`docs/109`）
        (all[BridgeContract.KEY_BLE_DIRECT_DK] as? String)?.let { bleDirectDk = it }
        (all[BridgeContract.KEY_BLE_DIRECT_KEYNO] as? Number)?.let { bleDirectKeyNo = it.toInt() }
        (all[BridgeContract.KEY_BLE_DIRECT_KEYNO_ALT] as? Number)?.let { bleDirectKeyNoAlt = it.toInt() }
        (all[BridgeContract.KEY_BLE_DIRECT_CALIB] as? String)?.let { bleDirectCalib = it }
        (all[BridgeContract.KEY_BLE_DIRECT_MATERIAL] as? String)?.let { bleDirectMaterial = it }
        // 靠近解锁：预热建连 + 连接态判据（`docs/110`）
        (all[BridgeContract.KEY_BLE_DOOR_WINDOW] as? Number)?.let { bleDoorWindowSec = it.toInt() }
    }

    fun onRemoteChanged(key: String) {
        val raw = RemotePrefs.getAny(key)
        when (key) {
            BridgeContract.KEY_ENABLED -> enabled = asBool(raw) ?: enabled
            BridgeContract.KEY_MODE -> mode = asString(raw) ?: "M1"
            BridgeContract.KEY_WINDOW_SECONDS -> windowSeconds =
                asInt(raw) ?: BridgeContract.DEF_WINDOW_SECONDS
            BridgeContract.KEY_POLL_INTERVAL_MS -> pollIntervalMs =
                asInt(raw) ?: BridgeContract.DEF_POLL_INTERVAL_MS
            BridgeContract.KEY_DOOR_OPEN_VALUE -> doorOpenValue =
                asInt(raw) ?: BridgeContract.DEF_DOOR_OPEN_VALUE
            BridgeContract.KEY_CONNECT_TIMEOUT_MS -> connectTimeoutMs =
                asInt(raw) ?: BridgeContract.DEF_CONNECT_TIMEOUT_MS
            BridgeContract.KEY_READ_TIMEOUT_MS -> readTimeoutMs =
                asInt(raw) ?: BridgeContract.DEF_READ_TIMEOUT_MS
            BridgeContract.KEY_VERIFY_DELAY_MS -> verifyDelayMs =
                asInt(raw) ?: BridgeContract.DEF_VERIFY_DELAY_MS
            BridgeContract.KEY_VERIFY_RETRY -> verifyRetry =
                asInt(raw) ?: BridgeContract.DEF_VERIFY_RETRY
            // NFC（`docs/30` §3.1）
            BridgeContract.KEY_NFC_ENABLED -> nfcEnabled = asBool(raw) ?: nfcEnabled
            BridgeContract.KEY_NFC_MODE -> nfcMode = asString(raw) ?: "M1"
            BridgeContract.KEY_NFC_SELECTED_AID -> nfcSelectedAid = asString(raw) ?: ""
            // 三击自动上电（`docs/125`）
            BridgeContract.KEY_TRIPLE_AUTO_POWER ->
                tripleAutoPower = asBool(raw) ?: tripleAutoPower
            BridgeContract.KEY_TRIPLE_POWER_MODE -> triplePowerMode = asString(raw) ?: "M1"
            // BLE（`docs/46` §7）
            BridgeContract.KEY_BLE_ENABLED -> bleEnabled = asBool(raw) ?: bleEnabled
            BridgeContract.KEY_BLE_AUTO_POWER -> bleAutoPower = asBool(raw) ?: bleAutoPower
            BridgeContract.KEY_BLE_POWER_MODE -> blePowerMode = asString(raw) ?: "M1"
            BridgeContract.KEY_BLE_BOOST -> bleBoost = asBool(raw) ?: bleBoost
            BridgeContract.KEY_BLE_UNLOCK_POWER_CHECK ->
                bleUnlockPowerCheck = asBool(raw) ?: bleUnlockPowerCheck
            BridgeContract.KEY_BLE_AUTO_LOCK -> bleAutoLock = asBool(raw) ?: bleAutoLock
            BridgeContract.KEY_BLE_AUTO_LOCK_POWER_OFF ->
                bleAutoLockPowerOff = asBool(raw) ?: bleAutoLockPowerOff
            BridgeContract.KEY_BLE_LOCK_CUSTOM -> bleLockCustom = asBool(raw) ?: bleLockCustom
            BridgeContract.KEY_BLE_LOCK_THRESHOLD ->
                bleLockThreshold = asInt(raw) ?: BridgeContract.DEF_BLE_LOCK_THRESHOLD
            BridgeContract.KEY_BLE_POCKET -> blePocket = asBool(raw) ?: blePocket
            BridgeContract.KEY_BLE_NIGHT -> bleNight = asBool(raw) ?: bleNight
            BridgeContract.KEY_BLE_SCREEN_THRESHOLD -> bleScreenThreshold =
                asInt(raw) ?: BridgeContract.DEF_BLE_SCREEN_THRESHOLD
            BridgeContract.KEY_BLE_POCKET_THRESHOLD -> blePocketThreshold =
                asInt(raw) ?: BridgeContract.DEF_BLE_POCKET_THRESHOLD
            BridgeContract.KEY_BLE_MAC -> bleMac = asString(raw) ?: ""
            BridgeContract.KEY_BLE_NAME -> bleName = asString(raw) ?: ""
            BridgeContract.KEY_BLE_CAR_BT_MAC -> bleCarBtMac = asString(raw) ?: ""
            // BLE 本地直连（`docs/109`）
            BridgeContract.KEY_BLE_DIRECT_DK -> bleDirectDk = asString(raw) ?: ""
            BridgeContract.KEY_BLE_DIRECT_KEYNO -> bleDirectKeyNo = asInt(raw) ?: 0
            BridgeContract.KEY_BLE_DIRECT_KEYNO_ALT -> bleDirectKeyNoAlt = asInt(raw) ?: -1
            BridgeContract.KEY_BLE_DIRECT_CALIB -> bleDirectCalib = asString(raw) ?: ""
            BridgeContract.KEY_BLE_DIRECT_MATERIAL -> bleDirectMaterial = asString(raw) ?: ""
            // 靠近解锁：预热建连 + 连接态判据（`docs/110`）
            BridgeContract.KEY_BLE_DOOR_WINDOW ->
                bleDoorWindowSec = asInt(raw) ?: BridgeContract.DEF_BLE_DOOR_WINDOW_SEC
            else -> return
        }
        // 配置键（非凭据）无敏感值，落值便于真机核对类型/取值
        logConfig(key, raw)
    }

    // ---- 配置回显日志：窗口合并（2026-12-03）----

    /**
     * 待合并的配置项（`key=值(类型)`）。
     *
     * 【为什么合并】框架在冷启动时会一次性推送全部配置键，原实现每键写一行 —— 实测
     * 每次冷启动固定 20 行、一天 25 次 ≈ 500 行，而信息量与"当前生效的配置快照"
     * 完全等价，合一行即可。合并窗口 800 ms（推送集中在启动瞬间，远小于该窗口）。
     */
    private val pendingCfg = ArrayList<String>()
    private val cfgLock = Any()

    @Volatile private var cfgFlushScheduled = false

    private fun logConfig(key: String, raw: Any?) {
        val type = raw?.javaClass?.simpleName ?: "缺失"
        synchronized(cfgLock) { pendingCfg.add("$key=$raw($type)") }
        if (cfgFlushScheduled) return
        cfgFlushScheduled = true
        // 短命 daemon 线程：不占常驻资源，也不需要 IO 线程那套队列（一天仅 25 次）。
        Thread({
            try {
                Thread.sleep(800L)
            } catch (_: InterruptedException) {
            }
            val items: String
            synchronized(cfgLock) {
                cfgFlushScheduled = false
                items = pendingCfg.joinToString(", ")
                pendingCfg.clear()
            }
            if (items.isNotEmpty()) {
                EventLog.debug("CONFIG", "配置已加载：" + items)
            }
        }, "bydhooker-cfg-log").apply { isDaemon = true }.start()
    }

    /** 类型容错：Boolean / "true" / 1 都认；其余 null。 */
    private fun asBool(v: Any?): Boolean? = when (v) {
        is Boolean -> v
        is String -> v.equals("true", ignoreCase = true)
        is Number -> v.toInt() != 0
        else -> null
    }

    /** 类型容错：Number / 数字字符串；其余 null。 */
    private fun asInt(v: Any?): Int? = when (v) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull()
        else -> null
    }

    private fun asString(v: Any?): String? = when (v) {
        null -> null
        is String -> v
        else -> v.toString()
    }
}
