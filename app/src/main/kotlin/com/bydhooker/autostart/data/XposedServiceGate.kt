package com.bydhooker.autostart.data

import android.content.SharedPreferences
import com.bydhooker.autostart.ble.KeyMaterial
import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.core.EventLog
import com.bydhooker.autostart.ui.AuthUi
import com.bydhooker.autostart.ui.SettingsState
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper

/**
 * 设置页侧 Remote Preferences 访问（架构 A / 裁定 G：设置页**直接写**，
 * 宿主 Change Listener 实时收；P1-2 真机已验证全链路）。
 *
 * 通道：XposedServiceHelper（`06` §9.2 已 javap 确认签名）→
 * XposedService.getRemotePreferences(`BridgeContract.PREFS_GROUP`) →
 * RemotePreferences（框架 IPC 代理，Editor.commit() 走 Bundle diff 推送）。
 *
 * 102.0.0 上游缺陷（AAR 缺 AIDL 生成类）由 app 源码内
 * `io.github.libxposed.service.IXposedService` 精简 Stub 补齐（P1 实测版）。
 */
object XposedServiceGate {

    @Volatile private var registered = false

    /**
     * 绑定完成信号。
     *
     * 广播唤醒 / Provider 调用拉起的进程**没有 Activity**，`SettingsActivity.onCreate`
     * 里的 `register()` 不会执行 → `prefs` 恒为 null → 写配置静默失败。
     * 故 `register()` 移到 `BydApp.onCreate`，并在这里用 latch 让调用方可以等绑定完成。
     */
    private val bindLatch = java.util.concurrent.CountDownLatch(1)

    /** 桥 prefs（RemotePreferences；null = 服务未绑定）。 */
    @Volatile var prefs: SharedPreferences? = null
        private set

    /**
     * 等待绑定完成（最多 [timeoutMs]）。
     *
     * 已绑上立即返回；否则阻塞等待 `onServiceBind`。**调用方必须在后台线程**，
     * 不能放在 `BroadcastReceiver.onReceive` / `ContentProvider.call` 的主路径上直接阻塞太久。
     */
    fun awaitPrefs(timeoutMs: Long): SharedPreferences? {
        if (prefs != null) return prefs
        try {
            bindLatch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return prefs
    }

    /** 绑定回调线程写快照状态；UI 帧读取（Compose 快照跨线程安全）。 */
    fun register() {
        if (registered) return
        registered = true
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(service: XposedService) {
                val p = try {
                    service.getRemotePreferences(BridgeContract.PREFS_GROUP)
                } catch (_: Throwable) {
                    null
                }
                if (p == null) {
                    SettingsState.bridgeAvailable = false
                    return
                }
                prefs = p
                SettingsState.bridgeAvailable = true
                bindLatch.countDown()
                loadInto(p)
            }

            override fun onServiceDied(service: XposedService) {
                SettingsState.bridgeAvailable = false
            }
        })
    }

    /** 首次绑定：把 remote prefs 现值回填到 UI 状态（配置回显口径）。 */
    private fun loadInto(prefs: SharedPreferences) {
        val all = try {
            prefs.all
        } catch (_: Throwable) {
            emptyMap<String, Any?>()
        }
        SettingsState.enabled = (all[BridgeContract.KEY_ENABLED] as? Boolean) ?: true
        SettingsState.mode = (all[BridgeContract.KEY_MODE] as? String) ?: "M1"
        val win = (all[BridgeContract.KEY_WINDOW_SECONDS] as? Number)?.toInt()
        SettingsState.windowSeconds = win ?: BridgeContract.DEF_WINDOW_SECONDS
        val poll = (all[BridgeContract.KEY_POLL_INTERVAL_MS] as? Number)?.toInt()
            ?: BridgeContract.DEF_POLL_INTERVAL_MS
        // ★ 2026-12-09（5.1.12）：滑块档位 3/4/5 s → **2.5/3.5/4.5 s**（用户要求 A 案）。
        // 存量 prefs 里是旧档位，必须**落盘迁移**而不能只改显示 —— 四个注入进程读的是
        // remote prefs 原值，只改 UI 会出现「设置页显示 2.5 秒、执行层还按 3 秒跑」。
        // 旧档位 3000/4000/5000 在新档位里都不存在，所以映射无歧义（同档位下移 0.5 s）。
        val migrated = migratePollInterval(poll)
        SettingsState.pollIntervalMs = migrated
        if (migrated != poll) {
            EventLog.info(
                "CONFIG",
                "轮询间隔档位迁移：${poll}ms → ${migrated}ms（5.1.12 起 3/4/5 s → 2.5/3.5/4.5 s）",
            )
            writePollIntervalMs(migrated)
        }
        val present = all[BridgeContract.KEY_CRED_PRESENT] as? Boolean ?: false
        SettingsState.credPresent = present
        // 授权时间：**兼容 String**（remote prefs 里的值会被框架序列化成 String，
        // 只认 Number 会永远拿到 0 —— 这就是首页授权卡时间显示「—」的直接原因，
        // 与 2.0.50 `CredentialVault` 里修过的是同一个坑，UI 侧当时漏改）。
        // 都取不到时回落到 cred.bin 的 mtime（≈ 授权时刻），保证老凭据也能显示。
        SettingsState.credAcquireTs =
            parseTs(all[BridgeContract.KEY_CRED_ACQUIRE_TS]).takeIf { it > 0 }
                ?: fallbackAcquireTs()
        SettingsState.credAutoType = (all[BridgeContract.KEY_CRED_AUTO_TYPE] as? String) ?: ""
        SettingsState.credAutoPlate = (all[BridgeContract.KEY_CRED_AUTO_PLATE] as? String) ?: ""
        SettingsState.auth = if (present) AuthUi.AUTHORIZED else AuthUi.NONE
        // NFC 方案（`docs/30` §3.1）：默认关闭 / M1 / 未选卡（未选卡 ⇒ 刷卡不触发，R-AID-7）
        SettingsState.nfcEnabled = all[BridgeContract.KEY_NFC_ENABLED] as? Boolean ?: false
        SettingsState.nfcMode = (all[BridgeContract.KEY_NFC_MODE] as? String) ?: "M1"
        SettingsState.nfcSelectedAid = (all[BridgeContract.KEY_NFC_SELECTED_AID] as? String) ?: ""
        SettingsState.nfcSelectedCid = (all[BridgeContract.KEY_NFC_SELECTED_CID] as? String) ?: ""
        SettingsState.nfcSelectedName = (all[BridgeContract.KEY_NFC_SELECTED_NAME] as? String) ?: ""
        // 三击自动上电（`docs/125`，6.3.0）：与 APP 方案剥离。
        // 存量升级：两个键都不存在时，按「APP 当时的 enabled/mode」一次性继承并写回，
        // 让升级瞬间三击行为与旧版完全一致；之后 UI 改任一边互不影响。
        val hasTripleAutoPower = all.containsKey(BridgeContract.KEY_TRIPLE_AUTO_POWER)
        val hasTriplePowerMode = all.containsKey(BridgeContract.KEY_TRIPLE_POWER_MODE)
        var inheritedTriple: Pair<Boolean, String>? = null
        if (!hasTripleAutoPower && !hasTriplePowerMode) {
            val inheritedOn = (all[BridgeContract.KEY_ENABLED] as? Boolean) ?: true
            val inheritedMode =
                (all[BridgeContract.KEY_MODE] as? String)?.takeIf { it.isNotEmpty() } ?: "M1"
            SettingsState.tripleAutoPower = inheritedOn
            SettingsState.triplePowerMode = inheritedMode
            inheritedTriple = inheritedOn to inheritedMode
            try {
                prefs.edit()
                    .putBoolean(BridgeContract.KEY_TRIPLE_AUTO_POWER, inheritedOn)
                    .putString(BridgeContract.KEY_TRIPLE_POWER_MODE, inheritedMode)
                    .commit()
            } catch (_: Throwable) {
            }
            EventLog.info(
                "CONFIG",
                "三击上电配置迁移：继承 APP 配置 tripleAutoPower=$inheritedOn|triplePowerMode=$inheritedMode",
            )
        } else {
            SettingsState.tripleAutoPower =
                all[BridgeContract.KEY_TRIPLE_AUTO_POWER] as? Boolean ?: true
            SettingsState.triplePowerMode =
                (all[BridgeContract.KEY_TRIPLE_POWER_MODE] as? String)?.takeIf { it.isNotEmpty() } ?: "M1"
        }
        // BLE 方案（`docs/46` §7）：默认关 / 自动上电关 / M1 / 口袋与夜间关
        SettingsState.bleEnabled = all[BridgeContract.KEY_BLE_ENABLED] as? Boolean ?: false
        SettingsState.bleAutoPower = all[BridgeContract.KEY_BLE_AUTO_POWER] as? Boolean ?: false
        SettingsState.blePowerMode = (all[BridgeContract.KEY_BLE_POWER_MODE] as? String) ?: "M1"
        SettingsState.bleBoost = all[BridgeContract.KEY_BLE_BOOST] as? Boolean ?: false
        SettingsState.bleUnlockPowerCheck =
            all[BridgeContract.KEY_BLE_UNLOCK_POWER_CHECK] as? Boolean
                ?: BridgeContract.DEF_BLE_UNLOCK_POWER_CHECK
        SettingsState.bleAutoLock =
            all[BridgeContract.KEY_BLE_AUTO_LOCK] as? Boolean ?: BridgeContract.DEF_BLE_AUTO_LOCK
        SettingsState.bleAutoLockPowerOff =
            all[BridgeContract.KEY_BLE_AUTO_LOCK_POWER_OFF] as? Boolean
                ?: BridgeContract.DEF_BLE_AUTO_LOCK_POWER_OFF
        SettingsState.bleLockCustom =
            all[BridgeContract.KEY_BLE_LOCK_CUSTOM] as? Boolean ?: BridgeContract.DEF_BLE_LOCK_CUSTOM
        SettingsState.bleLockThreshold =
            (all[BridgeContract.KEY_BLE_LOCK_THRESHOLD] as? Number)?.toInt()
                ?: BridgeContract.DEF_BLE_LOCK_THRESHOLD
        SettingsState.blePocket = all[BridgeContract.KEY_BLE_POCKET] as? Boolean ?: false
        SettingsState.bleNight = all[BridgeContract.KEY_BLE_NIGHT] as? Boolean ?: false
        SettingsState.bleScreenThreshold = (all[BridgeContract.KEY_BLE_SCREEN_THRESHOLD] as? Number)?.toInt()
            ?: BridgeContract.DEF_BLE_SCREEN_THRESHOLD
        SettingsState.blePocketThreshold = (all[BridgeContract.KEY_BLE_POCKET_THRESHOLD] as? Number)?.toInt()
            ?: BridgeContract.DEF_BLE_POCKET_THRESHOLD
        SettingsState.bleMac = (all[BridgeContract.KEY_BLE_MAC] as? String) ?: ""
        SettingsState.bleName = (all[BridgeContract.KEY_BLE_NAME] as? String) ?: ""
        SettingsState.bleCarBtMac = (all[BridgeContract.KEY_BLE_CAR_BT_MAC] as? String) ?: ""
        // BLE 本地直连（`docs/109`）
        SettingsState.bleDirectDk = (all[BridgeContract.KEY_BLE_DIRECT_DK] as? String) ?: ""
        SettingsState.bleDirectKeyNo = (all[BridgeContract.KEY_BLE_DIRECT_KEYNO] as? Number)?.toInt() ?: 0
        SettingsState.bleDirectKeyNoAlt =
            (all[BridgeContract.KEY_BLE_DIRECT_KEYNO_ALT] as? Number)?.toInt() ?: -1
        SettingsState.bleDirectCalib = (all[BridgeContract.KEY_BLE_DIRECT_CALIB] as? String) ?: ""
        SettingsState.bleDirectMaterial = (all[BridgeContract.KEY_BLE_DIRECT_MATERIAL] as? String) ?: ""
        // 存量升级 / 授权材料先到：`bleMac` 为空时默认采用授权材料里的车机 MAC
        // （qinl 口径：bluetoothMacAddress 是协议权威值，未绑定时直接写 BLE_TARGET_MAC）。
        val adopted = adoptAuthorizedBleTarget()
        if (adopted != null) {
            try {
                prefs.edit()
                    .putString(BridgeContract.KEY_BLE_MAC, adopted.first)
                    .putString(BridgeContract.KEY_BLE_NAME, adopted.second)
                    .commit()
            } catch (_: Throwable) {
            }
            EventLog.info(
                "CONFIG",
                "授权材料含车机 MAC → 默认作为「选择车辆BLE」目标|mac=" + adopted.first +
                    "|name=" + adopted.second + "（bleMac 原为空，未覆盖用户手选）",
            )
        }
        // 靠近解锁：预热建连 + 连接态判据（`docs/110`）
        SettingsState.bleDoorWindowSec =
            (all[BridgeContract.KEY_BLE_DOOR_WINDOW] as? Number)?.toInt()
                ?: BridgeContract.DEF_BLE_DOOR_WINDOW_SEC
        // Hook 三层与卡列表存于本 App 私有 SP（NfcLocalState），不在 remote prefs 里
        SettingsState.reloadNfcLocal()
        // 配置也回填一份到 ConfigStore —— 模块进程若承担执行层，判据/窗口要读它
        // （宿主进程的 ConfigStore 由 RemotePrefs 监听器维护，两条路径互不干扰）
        com.bydhooker.autostart.bridge.ConfigStore.syncFromSnapshot(all)
        // 迁移写回的键不在旧 `all` 快照里：显式灌一次，保证首轮发布文本就带新值。
        inheritedTriple?.let { (on, m) ->
            com.bydhooker.autostart.bridge.ConfigStore.syncFromSnapshot(
                mapOf(
                    BridgeContract.KEY_TRIPLE_AUTO_POWER to on,
                    BridgeContract.KEY_TRIPLE_POWER_MODE to m,
                ),
            )
        }
        if (adopted != null) {
            com.bydhooker.autostart.bridge.ConfigStore.syncFromSnapshot(
                mapOf(
                    BridgeContract.KEY_BLE_MAC to adopted.first,
                    BridgeContract.KEY_BLE_NAME to adopted.second,
                ),
            )
        }
        // 3.4.12：进程启动/桥绑定后把 BLE 配置落到蓝牙侧文件（保证文件先存在，
        // 蓝牙进程此后不再依赖"能不能收到 remote prefs 推送"）
        republishBleConfig()
        // 6.3.0（docs/125）：桥绑定后立即把 exec 配置同步一次（含三击独立键 + 迁移值），
        // 避免启动期 BydApp 发布线程先于 loadInto 读到默认快照、system 侧短暂缺新键。
        republishConfig()
        // 6.2.4（方案 B）：探针卡已删，钥匙材料缺失时在 App 启动/桥绑定后后台自动补一次
        com.bydhooker.autostart.ble.direct.BleMaterialSync.ensureAsync("启动/桥绑定")
        // 3.5.1：模块 App **启动的瞬间**再写一次扫描参数（用户要求）。
        // 内部自带"每进程一次"幂等 + 只在「优化」开着时才动 root，关着直接跳过。
        com.bydhooker.autostart.core.BleScanTune.applyBoostOnLaunch(com.bydhooker.autostart.BydApp.appCtx)
    }

    /** 读桥键（诊断结果 / 日志快照回读）。 */
    fun getString(key: String): String? = try {
        prefs?.getString(key, null)
    } catch (_: Throwable) {
        null
    }

    /** 写桥键（诊断请求触发用）。 */
    fun putString(key: String, value: String) {
        editor()?.putString(key, value)?.commit()
    }

    /**
     * 从 remote prefs 收集凭据键 → Credential（设置页**直查**用：架构 A 下凭据
     * 本就以明文存于框架侧，设置页进程有 Whitebox，可直接发只读请求；
     * 宿主侧实时推送不可靠（2026-11-08 实测），直查是诊断唯一可靠路径）。
     */
    /**
     * 取一份可用的凭据（UI「获取车况」等只读功能用）。
     *
     * 【2026-11-12 23:0x 修：必须优先本进程 vault】
     * v2.0.29 第 3 步把**敏感凭据键（watchImei / signToken / encryToken / passWord）从
     * remote prefs 中删掉了**（执行层搬到模块后宿主不再需要 token）。而本方法原来只读
     * remote prefs ⇒ 那几个键取不到 ⇒ `?: return null` ⇒ 首页「获取车况」直接显示
     * 「凭据未就绪，请重新授权」，**其实模块自己的 cred.bin 里凭据完好**。
     *
     * 现在顺序：① 本进程 vault（模块侧 CBC 加密库，跨重启已验证可解密）
     *            ② remote prefs（兜底：host 模式 / 旧版本残留）
     */
    fun readCredential(): com.bydhooker.autostart.model.Credential? {
        // ① 本进程 vault 优先
        try {
            com.bydhooker.autostart.core.CredentialVault.current()?.let { return it }
        } catch (_: Throwable) {
            // vault 未就绪（未授权 / 解密失败）→ 继续兜底
        }
        // ② remote prefs 兜底
        val all = try {
            prefs?.all
        } catch (_: Throwable) {
            null
        } ?: return null
        if (all[BridgeContract.KEY_CRED_PRESENT] != true) return null
        fun s(k: String): String? = all[k] as? String
        return com.bydhooker.autostart.model.Credential(
            watchImei = s(BridgeContract.KEY_CRED_WATCH_IMEI) ?: return null,
            signToken = s(BridgeContract.KEY_CRED_SIGN_TOKEN) ?: return null,
            encryToken = s(BridgeContract.KEY_CRED_ENCRY_TOKEN) ?: return null,
            passWord = s(BridgeContract.KEY_CRED_PASSWORD) ?: return null,
            vin = all[BridgeContract.KEY_CRED_VIN] as? String ?: "",
            identifier = all[BridgeContract.KEY_CRED_IDENTIFIER] as? String ?: "",
            identifierType = all[BridgeContract.KEY_CRED_IDENTIFIER_TYPE] as? String ?: "",
            vehicleBrand = all[BridgeContract.KEY_CRED_VEHICLE_BRAND] as? String ?: "",
            appChannel = all[BridgeContract.KEY_CRED_APP_CHANNEL] as? String ?: "",
            autoType = all[BridgeContract.KEY_CRED_AUTO_TYPE] as? String,
            tboxVersion = all[BridgeContract.KEY_CRED_TBOX_VERSION] as? String,
            acquireTokenTimestamp =
                parseTs(all[BridgeContract.KEY_CRED_ACQUIRE_TS]),
        )
    }

    /**
     * 把 remote prefs 的**最新快照**灌进本进程的 `ConfigStore`。
     *
     * 【为什么需要】模块 App 进程里的 `ConfigStore` 只有 `loadInto`（绑定瞬间）与
     * `BydApp` 启动时各回填一次，**没有注册变更监听**（监听在注入进程侧：
     * `RemotePrefs.init`）。于是用户在设置页改完值，本进程的 `ConfigStore` 仍是旧值 ——
     * 典型受害者是 `WindowSim`（跑在模块进程里的只读模拟器），它会拿旧值模拟，
     * 让人误判"滑块没生效"。
     *
     * 注入进程（真正的执行层）不受影响：那边有监听，改完即生效
     * （2026-12-08 实测 tsmclient 日志 `配置更新：pollIntervalMs`）。
     */
    fun refreshConfigStore() {
        val p = prefs ?: return
        try {
            com.bydhooker.autostart.bridge.ConfigStore.syncFromSnapshot(p.all)
        } catch (_: Throwable) {
            // 刷新失败只是读到旧值，不影响功能
        }
    }

    private fun editor(): SharedPreferences.Editor? = try {
        prefs?.edit()
    } catch (_: Throwable) {
        null
    }

    fun writeEnabled(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_ENABLED, v)?.commit()
        SettingsState.enabled = v
        republishConfig()
    }

    fun writeMode(v: String) {
        editor()?.putString(BridgeContract.KEY_MODE, v)?.commit()
        SettingsState.mode = v
        republishConfig()
    }

    fun writeWindowSeconds(v: Int) {
        editor()?.putInt(BridgeContract.KEY_WINDOW_SECONDS, v)?.commit()
        SettingsState.windowSeconds = v
        republishConfig()
        // 6.1.16：「等待窗口」现在也是直连链路的门窗口，必须走蓝牙侧文件主通道
        // （只发 exec 文本的话 rev 不涨，蓝牙进程 refreshNow 仍选旧文件、windowSeconds 不变）
        republishBleConfig()
    }

    fun writePollIntervalMs(ms: Int) {
        editor()?.putInt(BridgeContract.KEY_POLL_INTERVAL_MS, ms)?.commit()
        SettingsState.pollIntervalMs = ms
        republishConfig()
    }

    /**
     * 旧档位 → 新档位（2026-12-09 5.1.12）。
     *
     * 滑块从「3 / 4 / 5 秒」改成「2.5 / 3.5 / 4.5 秒」：旧值 3000/4000/5000 在新档位里
     * 都不存在，所以按「同档位下移 0.5 s」映射即可，无歧义；其它值（含老版本的 1000）原样返回，
     * 由 `ConfigStore.pollCycleMinMs` 的 clamp 兜底。
     */
    private fun migratePollInterval(ms: Int): Int = when (ms) {
        3_000 -> 2_500
        4_000 -> 3_500
        5_000 -> 4_500
        else -> ms
    }

    /**
     * 把上面这四个键的新值同步到 `/data/system/bydhk/config.txt`（v3.3.2）。
     *
     * 【为什么】`system_server` / `tsmclient` 的执行层读的是这个文件，不是 remote prefs。
     * 不重发 ⇒ 三击/刷卡照旧配置跑（2026-11-25 两份日志实证）。
     *
     * 【文本必须在这里生成（v3.3.3 修正）】不能交给 `SystemAssetPublisher` 读 `ConfigStore`：
     * 那个单例在**模块 App 进程**里只是启动快照，UI 改值不会更新它
     * ⇒ 实测把 `mode=M1` 发布成了 `mode=M2`。这里直接用刚写完的 [SettingsState]。
     */
    private fun republishConfig() {
        try {
            com.bydhooker.autostart.core.SystemAssetPublisher
                .requestConfigPublish(
                    com.bydhooker.autostart.BydApp.appCtx,
                    buildExecConfigText()
                )
        } catch (_: Throwable) {
            // 发布失败不能影响设置写入本身
        }
    }

    /** 与 `SystemAssetPublisher.buildConfigText()` 同格式（键名以 `BridgeContract` 为准）。 */
    private fun buildExecConfigText(): String = buildString {
        append("enabled=").append(SettingsState.enabled).append("\n")
        append("mode=").append(SettingsState.mode).append("\n")
        append("windowSeconds=").append(SettingsState.windowSeconds).append("\n")
        append("pollIntervalMs=").append(SettingsState.pollIntervalMs).append("\n")
        // 6.3.0（docs/125）：三击上电独立配置（system_server 执行层读 config.txt）
        append("tripleAutoPower=").append(SettingsState.tripleAutoPower).append("\n")
        append("triplePowerMode=").append(SettingsState.triplePowerMode).append("\n")
    }

    /**
     * 把当前 BLE 配置落到蓝牙侧文件（3.4.12）。
     *
     * 【为什么不能只靠 remote prefs】BT 进程那份 prefs 是「只读镜像 + 增量 diff」，
     * 漏一次推送就永久落后（2026-11-27 实测僵死 15 小时）。文件通道每次全量、天然自愈。
     * 两侧都带 `rev`，BT 侧取 rev 大的那份 → 通道互不覆盖。
     *
     * 文本用 [SettingsState]（UI 真值）生成，不能用 `ConfigStore`（模块进程里只是启动快照）。
     */
    private fun republishBleConfig() {
        try {
            val rev = System.currentTimeMillis()
            // 先落文件再写 prefs：文件是主通道，prefs 只用来兜底比较 rev
            com.bydhooker.autostart.core.SystemAssetPublisher.requestBleConfigPublish(
                com.bydhooker.autostart.BydApp.appCtx,
                buildBleConfigText(rev)
            )
            editor()?.putLong(BridgeContract.KEY_BLE_CFG_REV, rev)?.commit()
        } catch (_: Throwable) {
            // 发布失败不能影响设置写入本身（蓝牙侧还有 prefs 通道兜底）
        }
    }

    /** 键名必须与 `BridgeContract` 一致：BT 侧 `ConfigStore.syncFromSnapshot` 才认。 */
    private fun buildBleConfigText(rev: Long): String = buildString {
        append("cfgRev=").append(rev).append('\n')
        // 6.1.16：等待窗口（秒）—— 直连解锁后的开门窗口、岛 S0 倒计时、离开抑制窗口共用。
        append("windowSeconds=").append(SettingsState.windowSeconds).append('\n')
        append("bleEnabled=").append(SettingsState.bleEnabled).append('\n')
        append("bleAutoPower=").append(SettingsState.bleAutoPower).append('\n')
        append("blePowerMode=").append(SettingsState.blePowerMode).append('\n')
        append("bleBoost=").append(SettingsState.bleBoost).append('\n')
        // 5.0.21：解锁校验车况 —— **新键必须同时出现在这里**，否则文件通道（主通道）
        // 里没有它，蓝牙进程冷启动后会一直用默认值（与 4.7.5 漏写落锁阈值同款问题）。
        append("bleUnlockPowerCheck=").append(SettingsState.bleUnlockPowerCheck).append('\n')
        append("bleAutoLock=").append(SettingsState.bleAutoLock).append('\n')
        append("bleAutoLockPowerOff=").append(SettingsState.bleAutoLockPowerOff).append('\n')
        append("blePocket=").append(SettingsState.blePocket).append('\n')
        append("bleNight=").append(SettingsState.bleNight).append('\n')
        append("bleScreenThreshold=").append(SettingsState.bleScreenThreshold).append('\n')
        append("blePocketThreshold=").append(SettingsState.blePocketThreshold).append('\n')
        // 4.7.5：这两个键此前漏写 —— 文件通道（主通道）里没有它们，BT 进程冷启动后
        // 在 prefs 到达之前会一直用默认值（lockCustom=false / threshold=0），
        // 表现为「自定义落锁阈值时灵时不灵」。新增 BLE 配置键时必须同时加到本函数。
        append("bleLockCustom=").append(SettingsState.bleLockCustom).append('\n')
        append("bleLockThreshold=").append(SettingsState.bleLockThreshold).append('\n')
        append("bleMac=").append(SettingsState.bleMac).append('\n')
        append("bleName=").append(SettingsState.bleName).append('\n')
        // 5.0.23（docs/79）：车机蓝牙 MAC —— 同上，新键必须同时出现在这里，
        // 否则文件通道（主通道）缺它 ⇒ 蓝牙进程冷启动后车机 BT 判据恒为"未配置"。
        append("bleCarBtMac=").append(SettingsState.bleCarBtMac).append('\n')
        // 6.0.0（docs/109）：本地直连的材料与标定。**必须在文件通道里** ——
        // 蓝牙进程的 prefs 镜像会僵死十几小时，而标定恰恰是"设置页写、蓝牙进程读"。
        // 标定是多行文本，压成单行（`|` 分隔）再落文件，读侧按行解析不受影响。
        append("bleDirectDk=").append(SettingsState.bleDirectDk).append('\n')
        append("bleDirectKeyNo=").append(SettingsState.bleDirectKeyNo).append('\n')
        append("bleDirectKeyNoAlt=").append(SettingsState.bleDirectKeyNoAlt).append('\n')
        append("bleDirectCalib=").append(SettingsState.bleDirectCalib.replace('\n', '|')).append('\n')
        append("bleDirectMaterial=").append(SettingsState.bleDirectMaterial.replace('\n', '|')).append('\n')
        // 靠近解锁：预热建连 + 连接态判据（`docs/110`）—— 同上，新键必须同时出现在文件通道，
        // 否则蓝牙进程冷启动后会一直用默认值（A=未设置 / 冷却=60 / 门窗口=60）。
        // 6.3.1（docs/126）：断连冷却改为固定 60 s（去滑块），`bleWarmCooldown` 不再下发；
        // 执行层 `LegacyNear.cooldownMs()` 直接读常量，旧配置里的该键被忽略。
        // 6.3.10（docs/135）：离开触发阈值 A 去滑块，固定 = 落锁阈值 + 10 dB（BleConfig 推导），
        // `bleLeaveA` 不再下发；旧配置里的该键被忽略。
        append("bleDoorWindow=").append(SettingsState.bleDoorWindowSec).append('\n')
    }

    // ---- BLE 接近解锁（`docs/46` §7）----
    //
    // 全部走 remote prefs（**不写 Settings.Global**）：BT 进程用
    // `getRemotePreferences("bydhooker_main")` 读，与 NFC/三击的配置通道一致。
    // 每个 writer 都"先提交再回填 UI"，与既有 writer 同款（乐观更新靠回填纠正）。

    fun writeBleEnabled(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_BLE_ENABLED, v)?.commit()
        SettingsState.bleEnabled = v
        // 关掉时立刻触发一次状态复位，避免"关了还按旧窗口继续判"（注入侧 listener 也会收到）
        if (!v) com.bydhooker.autostart.core.BleHitDetector.reset()
        republishBleConfig()
        // 6.2.4（方案 B）：打开开关时若缺钥匙材料，后台自动补（显式操作，跳过冷却）
        if (v) com.bydhooker.autostart.ble.direct.BleMaterialSync.ensureAsync("开启BLE总开关", force = true)
    }

    // ---- BLE 本地直连（6.0.0，`docs/109`）----
    //
    // 这些 writer 与既有 BLE writer 同款：先提交再回填 SettingsState，
    // **最后必须 republishBleConfig()** —— 蓝牙进程真正读的是文件主通道。
    //
    // ⚠ 6.1.2（用户口径）：`writeBleDirect` 已删除。本地直连不再有独立开关 ——
    // 它就是 BLE 方案的实现，随「BLE解锁」总开关生效，探针卡片不得影响基础功能。

    /**
     * 写入钥匙材料（6.2.4 起由 [com.bydhooker.autostart.ble.direct.BleMaterialSync] 后台自动调用；
     * 原调用点探针卡「取钥匙材料」已删除）。
     *
     * 6.0.0 起写的是**整份材料**（族别/dk/pwd/proto/state/mac/keyNo）：
     * 实车证明这个端点常常不给 dk，legacy 族只有 pwd —— 只存 dk 会丢掉唯一能用的凭据。
     * dk / keyNo 仍照旧写一份，供老路径与日志沿用。
     *
     * @param keyNoAlt < 0 表示未设置（只用材料里的 keyNo）
     */
    fun writeBleDirectMaterial(
        m: com.bydhooker.autostart.ble.KeyMaterial,
        keyNoAlt: Int = -1,
    ) {
        // ★ 2026-12-24（修 A）：清除凭据后，若仍有清除前发起的「自动取材料」在途，
        //   回来时不得再把钥匙材料回灌进 remote prefs / SettingsState。集中在本入口挡。
        if (!SettingsState.credPresent) {
            EventLog.warn("BLE_DIRECT", "未授权状态（凭据已清除）→ 拒写 BLE 钥匙材料")
            return
        }
        val e = editor() ?: return
        val text = m.toText()
        val dk = m.dkHex ?: ""
        e.putString(BridgeContract.KEY_BLE_DIRECT_MATERIAL, text)
        e.putString(BridgeContract.KEY_BLE_DIRECT_DK, dk)
        e.putInt(BridgeContract.KEY_BLE_DIRECT_KEYNO, m.keyNo)
        e.putInt(BridgeContract.KEY_BLE_DIRECT_KEYNO_ALT, priorityAlt(keyNoAlt))
        // 授权得到车机 MAC（`bluetoothMacAddress`）：若用户还没手选过 BLE 目标，直接默认绑定它。
        // 只在 bleMac 为空时采纳 —— 不覆盖用户已手选 / 已核验过的绑定（qinl 同口径）。
        val adopted = adoptAuthorizedBleTarget(m)
        if (adopted != null) {
            e.putString(BridgeContract.KEY_BLE_MAC, adopted.first)
            e.putString(BridgeContract.KEY_BLE_NAME, adopted.second)
        }
        e.commit()
        SettingsState.bleDirectMaterial = text
        SettingsState.bleDirectDk = dk
        SettingsState.bleDirectKeyNo = m.keyNo
        SettingsState.bleDirectKeyNoAlt = priorityAlt(keyNoAlt)
        if (adopted != null) {
            EventLog.info(
                "CONFIG",
                "授权材料含车机 MAC → 默认作为「选择车辆BLE」目标|mac=" + adopted.first +
                    "|name=" + adopted.second + "（bleMac 原为空，未覆盖用户手选）",
            )
        }
        val snap = HashMap<String, Any>()
        snap[BridgeContract.KEY_BLE_DIRECT_MATERIAL] = text
        snap[BridgeContract.KEY_BLE_DIRECT_DK] = dk
        snap[BridgeContract.KEY_BLE_DIRECT_KEYNO] = m.keyNo
        snap[BridgeContract.KEY_BLE_DIRECT_KEYNO_ALT] = priorityAlt(keyNoAlt)
        if (adopted != null) {
            snap[BridgeContract.KEY_BLE_MAC] = adopted.first
            snap[BridgeContract.KEY_BLE_NAME] = adopted.second
        }
        com.bydhooker.autostart.bridge.ConfigStore.syncFromSnapshot(snap)
        republishBleConfig()
    }

    /**
     * 把授权材料里的 `bluetoothMacAddress` 采纳为默认 BLE 目标（`bleMac`）。
     *
     * 【口径（与 qinl `BydLoginKeyFetch` ④ 一致）】
     * 云端 `bluetoothMacAddress` 是车机真身 MAC（广播 manufacturer data 里回嵌的那一个），
     * 也就是 `bleMac` 匹配用的值；授权后应默认用它，而不是要求用户再去「选择车辆BLE」手选。
     *
     * 【边界】只在 `bleMac` 为空时采纳；用户手选过就一律不动（qinl 的「不覆盖既有绑定」）。
     * 只更新 `SettingsState`，返回 (mac, name) 由调用方负责写 prefs 并发布配置。
     */
    private fun adoptAuthorizedBleTarget(
        m: com.bydhooker.autostart.ble.KeyMaterial? = null,
    ): Pair<String, String>? {
        if (SettingsState.bleMac.isNotEmpty()) return null
        val mat = m ?: KeyMaterial.parse(SettingsState.bleDirectMaterial) ?: return null
        val mac = KeyMaterial.formatMac(mat.btMac) ?: return null
        SettingsState.bleMac = mac
        SettingsState.bleName = AUTHORIZED_BLE_NAME
        return mac to AUTHORIZED_BLE_NAME
    }

    /** 授权自动绑定的显示名（UI 副标题「授权车辆 · MAC」）。 */
    private const val AUTHORIZED_BLE_NAME = "授权车辆"

    private fun priorityAlt(alt: Int): Int = if (alt < 0) -1 else alt

    fun writeBleAutoPower(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_BLE_AUTO_POWER, v)?.commit()
        SettingsState.bleAutoPower = v
        republishBleConfig()
    }

    fun writeBlePowerMode(v: String) {
        editor()?.putString(BridgeContract.KEY_BLE_POWER_MODE, v)?.commit()
        SettingsState.blePowerMode = v
        republishBleConfig()
    }

    // 4.8.0：删除 `writeBleFrameMode()` —— 判定恒为单帧，UI 上的单帧/双帧选项已去掉。

    /**
     * 「优化解锁体验」= 让扫描参数锁定 66/660（10% 占空比）。
     *
     * 3.5.1：**本进程立刻用 root 直写**（`BleScanTune`），不再依赖蓝牙进程订阅 prefs
     * ——那条通道在本机实测从不回调（docs/47 §4.8），"打开的瞬间"根本做不到。
     * 写入放后台线程（`su` 有 100~300 ms 开销，不能压在主线程上）。
     * prefs 与配置文件照旧提交：蓝牙侧判定口径（`BleConfig.wantBoost`）仍要读它。
     */
    fun writeBleBoost(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_BLE_BOOST, v)?.commit()
        SettingsState.bleBoost = v
        republishBleConfig()
        val ctx = com.bydhooker.autostart.BydApp.appCtx
        // 本地镜像：启动 App 时用它判断"要不要写"，不依赖可能僵死的 remote prefs
        com.bydhooker.autostart.core.BleScanTune.rememberBoostOn(ctx, v)
        Thread({
            try {
                com.bydhooker.autostart.core.BleScanTune.applyBoost(ctx, v)
            } catch (_: Throwable) {
            }
        }, "bydhooker-ble-boost").apply { isDaemon = true }.start()
    }

    /**
     * 「解锁校验车况」（2026-12-07）：只写配置，判定全在蓝牙进程（`BleLocalExec.runFlow`）。
     *
     * 打开 ⇒ 解锁前在车速校验之外再看 `powerGear`，== 3（已上电）就放弃本次解锁。
     */
    fun writeBleUnlockPowerCheck(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_BLE_UNLOCK_POWER_CHECK, v)?.commit()
        SettingsState.bleUnlockPowerCheck = v
        republishBleConfig()
    }

    fun writeBlePocket(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_BLE_POCKET, v)?.commit()
        SettingsState.blePocket = v
        republishBleConfig()
    }

    /** 「离车落锁」（4.3.0，docs/50）。只写配置，触发判定全在蓝牙进程里。 */
    fun writeBleAutoLock(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_BLE_AUTO_LOCK, v)?.commit()
        SettingsState.bleAutoLock = v
        // 关掉落锁时，"落锁时下电"失去主语，UI 置灰但值保留 —— 下次打开落锁即恢复
        republishBleConfig()
    }

    /** 「落锁下电」（4.3.0；实际下发 CLOSEAIR，实车确认会下电）。依赖落锁开关，UI 上由落锁状态置灰。 */
    fun writeBleLockCustom(v: Boolean) {
        // 首次打开：把当前"解锁阈值 - 10"落成绝对值，滑块不会从一个莫名其妙的位置开始
        if (v && SettingsState.bleLockThreshold >= 0) {
            SettingsState.bleLockThreshold = SettingsState.bleScreenThreshold - 10
            editor()?.putInt(BridgeContract.KEY_BLE_LOCK_THRESHOLD,
                SettingsState.bleLockThreshold)?.commit()
        }
        editor()?.putBoolean(BridgeContract.KEY_BLE_LOCK_CUSTOM, v)?.commit()
        SettingsState.bleLockCustom = v
        republishBleConfig()
    }

    /**
     * 落锁阈值（dBm，负数）。**不得大于解锁阈值**，这里夹到 `解锁阈值 - 1`：
     * 相等时滞回带宽度为 0，解完锁绕到后备箱（RSSI 刚跌破 enter）就会被判成"离开"。
     */
    fun writeBleLockThreshold(v: Int) {
        val clamped = v.coerceIn(-100, SettingsState.bleScreenThreshold - 1)
        editor()?.putInt(BridgeContract.KEY_BLE_LOCK_THRESHOLD, clamped)?.commit()
        SettingsState.bleLockThreshold = clamped
        republishBleConfig()
    }

    fun writeBleAutoLockPowerOff(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_BLE_AUTO_LOCK_POWER_OFF, v)?.commit()
        SettingsState.bleAutoLockPowerOff = v
        republishBleConfig()
    }

    // 6.3.10（docs/135）：删除 `writeBleLeaveA()` —— 离开触发阈值 A 去滑块，
    // 固定 = 落锁阈值 + 10 dB，由 `BleConfig.leaveAFor` 从 `exitFor` 推导。

    // 6.3.1（docs/126）：删除 `writeBleWarmCooldown()` —— 断连冷却去滑块、固定 60 s。

    /** 开门检测窗口（秒，10~300）。 */
    fun writeBleDoorWindow(sec: Int) {
        val clamped = sec.coerceIn(10, 300)
        editor()?.putInt(BridgeContract.KEY_BLE_DOOR_WINDOW, clamped)?.commit()
        SettingsState.bleDoorWindowSec = clamped
        republishBleConfig()
    }

    fun writeBleNight(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_BLE_NIGHT, v)?.commit()
        SettingsState.bleNight = v
        republishBleConfig()
    }

    fun writeBleScreenThreshold(v: Int) {
        val clamped = v.coerceIn(-90, -50)
        editor()?.putInt(BridgeContract.KEY_BLE_SCREEN_THRESHOLD, clamped)?.commit()
        SettingsState.bleScreenThreshold = clamped
        // 解锁阈值被调高（变严格）时，落锁阈值可能"大于解锁阈值"了 —— 一起夹住并落盘，
        // 否则滑块显示与实际生效值会分叉（蓝牙侧还有一层 min(enter-1) 兜底）
        if (SettingsState.bleLockThreshold > clamped - 1) {
            SettingsState.bleLockThreshold = clamped - 1
            editor()?.putInt(BridgeContract.KEY_BLE_LOCK_THRESHOLD,
                SettingsState.bleLockThreshold)?.commit()
        }
        republishBleConfig()
    }

    fun writeBlePocketThreshold(v: Int) {
        val clamped = v.coerceIn(-90, -50)
        editor()?.putInt(BridgeContract.KEY_BLE_POCKET_THRESHOLD, clamped)?.commit()
        SettingsState.blePocketThreshold = clamped
        republishBleConfig()
    }

    /**
     * 绑定目标车 —— **两键原子提交**（MAC 是判据，name 只用于显示）。
     *
     * 与 NFC 的三键提交同理：不允许只改其中一个。MAC 统一转大写冒号格式，
     * 避免"写进去小写、注入侧按大写比"的低级不一致。
     */
    fun writeBleTarget(mac: String, name: String) {
        val normalized = mac.trim().replace('-', ':').uppercase()
        editor()
            ?.putString(BridgeContract.KEY_BLE_MAC, normalized)
            ?.putString(BridgeContract.KEY_BLE_NAME, name)
            ?.commit()
        SettingsState.bleMac = normalized
        SettingsState.bleName = name
        com.bydhooker.autostart.core.BleHitDetector.reset()
        republishBleConfig()
    }

    /**
     * 「选择车机蓝牙」：存车机 **BR/EDR** MAC（`docs/79`）。
     *
     * 【为什么不复用 [writeBleTarget]】那是车旁 BLE 广播目标（`BYD BLE3`，LE 地址）；
     * 车机 BR/EDR 是另一个地址（`docs/74 §4` 实测 …1A:9A vs …EC:A3）。两者**互不替代**。
     *
     * 【空串 = 取消选择】车机 BT 判据随即全部失效，回到既有行为（新功能默认不改老行为）。
     */
    fun writeBleCarBtTarget(mac: String) {
        val normalized = mac.trim().replace('-', ':').uppercase()
        editor()?.putString(BridgeContract.KEY_BLE_CAR_BT_MAC, normalized)?.commit()
        SettingsState.bleCarBtMac = normalized
        republishBleConfig()
    }

    /**
     * NFC 方案开关（`docs/30` §3.1）。**独立于 [writeEnabled]** ——
     * 14:2x 拍板后 `enabled` 只代表 APP 方案，不再兼任总开关。
     */
    fun writeNfcEnabled(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_NFC_ENABLED, v)?.commit()
        SettingsState.nfcEnabled = v
    }

    /** NFC 方案模式（M1/M2）。 */
    fun writeNfcMode(v: String) {
        editor()?.putString(BridgeContract.KEY_NFC_MODE, v)?.commit()
        SettingsState.nfcMode = v
    }

    /**
     * 选择触发卡 —— **三键原子提交**（一次 commit）。
     *
     * 三个键缺一不可：`aid` 是唯一判据；`cid` 供 UI 回显选中态（事件层拿不到 cid，
     * 只能靠 aid 匹配；cid 存下来是为了同产品多卡时能区分是哪一张，见 `docs/29` §2.3）；
     * `name` 是显示文案。**改卡时三个一起换，不允许只改其中两个。**
     */
    fun writeNfcCard(aid: String, cid: String, name: String) {
        editor()
            ?.putString(BridgeContract.KEY_NFC_SELECTED_AID, aid)
            ?.putString(BridgeContract.KEY_NFC_SELECTED_CID, cid)
            ?.putString(BridgeContract.KEY_NFC_SELECTED_NAME, name)
            ?.commit()
        SettingsState.nfcSelectedAid = aid
        SettingsState.nfcSelectedCid = cid
        SettingsState.nfcSelectedName = name
    }

    /**
     * 授权成功（T05 网络流）：凭据写入**两处**。
     *
     * ① **模块侧自存**（`docs/31` 第 1 步，2026-11-12）：加密落模块自己的
     *    `files/bydhooker/cred.bin`（Keystore 归模块 UID）。执行层迁移后模块要能
     *    在自己进程里发 watch 请求，凭据必须先在本进程拿得到。
     * ② **写 remote prefs**（原路径，保留）：宿主收到后加密落宿主那份，维持现状不变。
     *
     * 双写是迁移期的刻意选择：任一侧失效都能退回另一侧，不需要回滚 APK。
     * 稳定后（第 3 步）会清除宿主那份，届时只剩模块。
     */
    fun persistCredentials(cred: Map<String, String>) {
        // v3.1.1：授权时间戳**兜底补齐**。
        // 授权流程（`WatchQrAuth`）构造的 Credential 里 `acquireTokenTimestamp = 0L`，
        // 于是这个键从未被写过；随后 `republishFromVault` 又把 vault 里的 0
        // 以字符串形式写回 remote prefs，把 `AuthController` 刚写的正确值覆盖掉
        // ⇒ 首页授权卡永远显示「—」。这里统一补：没有或 <=0 就取当前时间。
        val full: Map<String, String> =
            if (parseTs(cred[BridgeContract.KEY_CRED_ACQUIRE_TS]) > 0L) {
                cred
            } else {
                HashMap(cred).apply {
                    put(
                        BridgeContract.KEY_CRED_ACQUIRE_TS,
                        System.currentTimeMillis().toString(),
                    )
                }
            }

        // ① 先自存模块侧——**放在 editor() 之前**：桥不可用时也要能落模块（否则白授权一次）
        saveToModuleVault(full)

        // ② remote prefs：**15 个 CRED_KEYS 全部明码常驻**（架构 C · D-34-2 用户拍板）
        //
        // 【为什么恢复明码】架构 C 之前，执行层在模块、宿主不需要 token，
        // 所以敏感键（watchImei / signToken / encryToken / passWord / identifier）
        // 一律不进 remote prefs，宿主那份 cred.bin 还会被主动删掉（旧 B 架构做法，已废）。
        // 现在 **APP 链也改为就地执行**（官方 App 进程自己发 HTTPS），
        // 宿主必须能拿到完整凭据 —— 而它唯一的入口就是 remote prefs
        // （`RemotePrefs.init` 的启动快照会把 CRED_KEYS 喂给宿主自己的 vault）。
        //
        // 【风险，明说】token 明码躺在 LSPosed 的 remote prefs 里（模块 APK 的私有目录）：
        // · root 可读；LSPosed 管理器可见；模块 APK 本身用户也能取
        // · 换来的是「三个进程各持一份凭据、互不依赖、宿主不必被唤醒」（D-34-2）
        // 这是用户 2026-11-13 10:5x 明确拍板的取舍，不是实现偷懒。
        val ed = editor() ?: return
        for (k in BridgeContract.CRED_KEYS) {
            full[k]?.let { ed.putString(k, it) }
        }
        ed.putBoolean(BridgeContract.KEY_CRED_PRESENT, true)
        // 架构 C 第三期：`cred.hostRevoked` 键与宿主的清除指令处理已整条删除。
        // 遗留的旧值会被 ALL_KEYS 过滤掉，不再有任何读取方，无需再显式置 false。
        ed.commit()

        // v3.0.4：授权后**立即**把凭据同步到 system 侧。
        // 原行为只在模块 App 启动时发布（SystemAssetPublisher.publish），且
        // system_server 的凭据只在开机 EXEC_INIT 载入一次 ⇒ 重新授权后到重启
        // 手机前，三击一直用旧 token（没暴露只是因为 token 有效期长）。
        Thread({
            try {
                com.bydhooker.autostart.BydApp.appCtx?.let {
                    com.bydhooker.autostart.core.SystemAssetPublisher.publishCredentialsOnly(it)
                }
            } catch (_: Throwable) {
            }
        }, "bydhooker-sys-cred").apply { isDaemon = true }.start()
    }

    /**
     * 用模块侧 vault 里的凭据**重新发布**一份完整明文到 remote prefs（架构 C · D-34-2）。
     *
     * 【什么时候需要】旧版本授权时只有非敏感键进了 remote prefs，敏感键被主动删掉
     * （`docs/31` 第 3 步）。架构 C 下**宿主进程也要就地执行**（APP 链），
     * ⇒ 它必须有完整凭据，而唯一的入口就是 remote prefs。
     * 重新授权一次当然也行，但用户未必想再扫一次码，所以这里做一次自动补齐。
     *
     * 【幂等】没有变化就什么都不写（避免每次开 App 都推一遍 token）。
     */
    fun republishFromVault(): Boolean {
        return try {
            val cred = com.bydhooker.autostart.core.CredentialVault.current() ?: return false
            val m = HashMap<String, String>()
            m[BridgeContract.KEY_CRED_WATCH_IMEI] = cred.watchImei
            m[BridgeContract.KEY_CRED_SIGN_TOKEN] = cred.signToken
            m[BridgeContract.KEY_CRED_ENCRY_TOKEN] = cred.encryToken
            m[BridgeContract.KEY_CRED_PASSWORD] = cred.passWord
            m[BridgeContract.KEY_CRED_VIN] = cred.vin
            m[BridgeContract.KEY_CRED_IDENTIFIER] = cred.identifier
            m[BridgeContract.KEY_CRED_IDENTIFIER_TYPE] = cred.identifierType
            m[BridgeContract.KEY_CRED_VEHICLE_BRAND] = cred.vehicleBrand
            m[BridgeContract.KEY_CRED_APP_CHANNEL] = cred.appChannel
            m[BridgeContract.KEY_CRED_AUTO_TYPE] = cred.autoType ?: ""
            m[BridgeContract.KEY_CRED_TBOX_VERSION] = cred.tboxVersion ?: ""
            // v3.1.1：**只在 vault 里有正值时才写**。
            // 授权流程存进来的 acquireTokenTimestamp 可能是 0，写 0 会把
            // remote prefs 里已有的正确授权时间覆盖掉（首页显示「—」的根因之一）。
            if (cred.acquireTokenTimestamp > 0L) {
                m[BridgeContract.KEY_CRED_ACQUIRE_TS] = cred.acquireTokenTimestamp.toString()
            }

            // v3.0.4：**差异检测** —— remote prefs 与模块 vault 一致就跳过写。
            // 原行为每次打开模块都无条件重发 15 键，宿主/tsmclient 的 Listener
            // 各做一次无谓的 PBKDF2 加密落盘（日志里每次都有 CRED_PERSIST_OK 就是它）。
            // remote prefs 本身持久，宿主/tsmclient 的启动快照自会读取；
            // 只有「真的缺了 / 变了」才需要发。
            val all = try {
                prefs?.all
            } catch (_: Throwable) {
                null
            }
            if (all != null) {
                val same = all[BridgeContract.KEY_CRED_PRESENT] == true &&
                        m.all { (k, v) -> all[k] == v }
                if (same) {
                    EventLog.info("CRED", "remote prefs 凭据与模块 vault 一致，跳过重发")
                    return true
                }
            }

            persistCredentials(m)
            EventLog.info("CRED", "已把完整凭据重新发布到 remote prefs（宿主就地执行需要）")
            true
        } catch (t: Throwable) {
            EventLog.warn("CRED_ERR", "重新发布凭据失败：" + t.javaClass.simpleName)
            false
        }
    }

    /** 把凭据写进模块自己的 Keystore 加密库（失败只记日志，不影响宿主那条路）。 */
    private fun saveToModuleVault(cred: Map<String, String>) {
        val dir = com.bydhooker.autostart.BydApp.moduleFilesDir
        if (dir == null) {
            com.bydhooker.autostart.core.EventLog.warn(
                "CRED_MODULE_ERR", "模块侧 filesDir 不可用，跳过自存")
            return
        }
        try {
            val m = HashMap<String, Any?>(cred.size + 1)
            m.putAll(cred)
            m[BridgeContract.KEY_CRED_PRESENT] = true
            // bringToFront=false：模块自己就是设置页，不需要再拉一次
            com.bydhooker.autostart.core.CredentialVault.onCredChanged(dir, m, false)
        } catch (t: Throwable) {
            com.bydhooker.autostart.core.EventLog.warn(
                "CRED_MODULE_ERR", "模块侧自存失败：" + t.javaClass.simpleName)
        }
    }

    /**
     * 写「三击电源键解锁」开关（`docs/32` §4.5）。
     *
     * 【为什么不在 remote prefs 里】三击的判断发生在 **system_server**，它读不到模块的
     * remote prefs（那是宿主 App 的 SharedPreferences）。所以开关必须落到 system_server
     * 能读的两处：`Settings.Global` 与 `/data/system/bydhk_triple_on`。
     *
     * 乐观更新 + 写完回读：`su` 可能失败（root 被撤、KernelSU 未授权），
     * 失败时把 UI 改回去，不能让开关显示"开着"而实际没写。
     */
    fun setTripleEnabled(on: Boolean) {
        val ctx = com.bydhooker.autostart.BydApp.appCtx
        com.bydhooker.autostart.ui.SettingsState.tripleEnabled = on
        Thread({
            val ok = com.bydhooker.autostart.core.TripleSwitch.setEnabled(on)
            val actual = com.bydhooker.autostart.core.TripleSwitch.isEnabled(ctx)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                com.bydhooker.autostart.ui.SettingsState.tripleEnabled = actual
                if (!ok) {
                    com.bydhooker.autostart.core.EventLog.warn(
                        "TRIPLE_SWITCH_ERR",
                        "写入失败（root 不可用？），开关已回滚为实际值 $actual",
                    )
                }
            }
        }, "bydhooker-triple-switch").apply { isDaemon = true }.start()
    }

    /**
     * 写「三击电源键解锁自动上电」开关（`docs/125`，6.3.0）。
     *
     * 与 APP 方案的 [writeEnabled] 完全独立；落 remote prefs 并立即重发 `config.txt`
     * （system_server 的三击执行层每次都 `reloadIfChanged()` 重读，无需重启）。
     */
    fun writeTripleAutoPower(v: Boolean) {
        editor()?.putBoolean(BridgeContract.KEY_TRIPLE_AUTO_POWER, v)?.commit()
        SettingsState.tripleAutoPower = v
        republishConfig()
    }

    /** 写「三击电源键解锁自动上电」模式（M1/M2，`docs/125`）。 */
    fun writeTriplePowerMode(v: String) {
        editor()?.putString(BridgeContract.KEY_TRIPLE_POWER_MODE, v)?.commit()
        SettingsState.triplePowerMode = v
        republishConfig()
    }

    fun writeAcquireTs(ts: Long) {
        // 写 String 与其余 cred.* 键保持一致：
        // ① remote prefs 的 `all` 快照里类型统一，`republishFromVault` 的差异检测
        //    （`all[k] == v`，v 恒为 String）才不会因 Long/String 不等而每次都重发；
        // ② `parseTs` 两种类型都认，向后兼容历史写入的 Long 值。
        editor()?.putString(BridgeContract.KEY_CRED_ACQUIRE_TS, ts.toString())?.commit()
        SettingsState.credAcquireTs = ts
    }

    /** 把 remote prefs 里的值解析成时间戳（框架可能给 String，也可能给 Number）。 */
    private fun parseTs(v: Any?): Long = when (v) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: 0L
        else -> 0L
    }

    /**
     * 授权时间的最终兜底：`cred.bin` 的最后修改时间（≈ 授权时刻）。
     *
     * 【为什么需要】老版本授权时 `cred.acquireTokenTimestamp` 恒为 0，
     * remote prefs 里存的也是 "0"。用户不希望为了「显示一个时间」重新扫一次码，
     * 所以用凭据文件的 mtime 顶上 —— 语义正确（这份凭据是什么时候拿到的），
     * 且只用于展示，不参与任何业务判断。
     */
    private fun fallbackAcquireTs(): Long {
        val dir = try {
            com.bydhooker.autostart.BydApp.appCtx?.filesDir
        } catch (_: Throwable) {
            null
        } ?: return 0L
        val f = java.io.File(dir, "cred.bin")
        return if (f.exists()) f.lastModified() else 0L
    }

    fun writeAutoType(v: String) {
        editor()?.putString(BridgeContract.KEY_CRED_AUTO_TYPE, v)?.commit()
        SettingsState.credAutoType = v
    }

    /**
     * 清除凭据（`18` §5.5）：写 `cred.present=false` → 宿主 ModuleBridgeHost 检测后
     * CredentialVault.clear（Keystore + 私有文件）；本页移除其余 cred.* 明文键
     * （裁定 E 允许明码 + 仅本地，但不留无用明文）。
     *
     * ★ 2026-12-24（修 A）：BLE 钥匙材料（`bleDirectMaterial` / `bleDirectDk` / keyNo /
     * keyNoAlt + 蓝牙侧 `ble_cfg.txt`）不在 `CRED_KEYS` 里，也必须随清除一并清掉；
     * 否则「清除凭据」后 dk/pwd/手机号仍留在 remote prefs 与文件主通道里。
     */
    fun clearCredentials() {
        val ed = editor() ?: return
        // ★ 2026-11-09 修复：CRED_KEYS **包含** KEY_CRED_PRESENT，原实现先写
        // `present=false` 再遍历 remove 全部 CRED_KEYS，把刚写的 false 一并删掉 →
        // 结果是「present 键不存在」而非「false」。宿主离线时该清除意图无法持久化，
        // 重启后 `CredentialVault.init` 又从 Keystore 文件把凭据装回来，
        // 现象 = 清除后仍能解锁上电 / 车况查询正常。
        // 现在：先删其余凭据键，最后写 present=false（保留键，宿主重启仍可读到）。
        for (k in BridgeContract.CRED_KEYS) {
            if (k != BridgeContract.KEY_CRED_PRESENT) ed.remove(k)
        }
        // ★ 2026-12-24（修 A）：BLE 钥匙材料（dk / pwd / 手机号 / keyNo）**不在** CRED_KEYS 里，
        // 必须随「清除凭据」一并清掉 —— 否则凭据删了，remote prefs（明文）与蓝牙侧
        // `ble_cfg.txt` 里还留着整份材料，用户以为已清除、实际仍可被读/被用。
        ed.remove(BridgeContract.KEY_BLE_DIRECT_MATERIAL)
        ed.remove(BridgeContract.KEY_BLE_DIRECT_DK)
        ed.remove(BridgeContract.KEY_BLE_DIRECT_KEYNO)
        ed.remove(BridgeContract.KEY_BLE_DIRECT_KEYNO_ALT)
        ed.putBoolean(BridgeContract.KEY_CRED_PRESENT, false)
        val ok = ed.commit()
        // 内存镜像同步清空（否则后续任何 republish 会把旧材料又写进 prefs / ble_cfg.txt）
        SettingsState.bleDirectMaterial = ""
        SettingsState.bleDirectDk = ""
        SettingsState.bleDirectKeyNo = 0
        SettingsState.bleDirectKeyNoAlt = -1
        // 同步清模块侧那份（`docs/31` 双写后必须两边一起清，否则「清除」只清了一半）
        com.bydhooker.autostart.BydApp.moduleFilesDir?.let { dir ->
            try {
                com.bydhooker.autostart.core.CredentialVault.clear(dir)
            } catch (t: Throwable) {
                com.bydhooker.autostart.core.EventLog.warn(
                    "CRED_MODULE_ERR", "模块侧清除失败：" + t.javaClass.simpleName)
            }
        }
        com.bydhooker.autostart.core.EventLog.info("CRED", "用户请求清除凭据：present=false 已写入（commit=$ok）")
        SettingsState.credPresent = false
        SettingsState.credAcquireTs = 0L
        SettingsState.credAutoType = ""

        // v3.0.4：**同时清 system 侧残留**。旧行为只清模块 + 宿主，
        // /data/system/bydhk/cred.bin 残留 + system_server 内存 cached 未刷新 ⇒
        // 清除后 NFC/三击仍能用旧凭据上电（2026-11-13 21:1x 核查发现）。
        // publishCredentialsOnly 无条件 rm system 侧两份文件；
        // system_server 内存里的 cached 由 `InjectableExec` 每次执行前
        // `reloadIfFileChanged` 跟进（文件没了 → 重载 → current()=null → 拒发）。
        Thread({
            try {
                com.bydhooker.autostart.BydApp.appCtx?.let {
                    com.bydhooker.autostart.core.SystemAssetPublisher.publishCredentialsOnly(it)
                }
            } catch (_: Throwable) {
            }
        }, "bydhooker-sys-clear").apply { isDaemon = true }.start()

        // ★ 2026-12-24（修 A）：蓝牙侧 `ble_cfg.txt` 是 BLE 执行层的主通道
        // （`BleLocalExec.refreshNow`：文件 cfgRev ≥ prefs 时整份采用文件）。
        // 只删 remote prefs 不重写文件 ⇒ BT 侧下次刷新/冷启动仍从旧文件读回整份材料。
        // 用**清空后的镜像**在主线程先生成文本（cfgRev=当下时间戳，大于旧文件），再后台立即落盘
        // （不走 `requestBleConfigPublish` 的 600 ms 去抖，避免 clear 后短时间内仍读到旧文件）。
        // 不更新 prefs 的 `bleCfgRev`：文件 rev 更大，BT 侧自然改选新文件，也避免覆盖并发的发布。
        val bleText = buildBleConfigText(System.currentTimeMillis())
        Thread({
            try {
                com.bydhooker.autostart.BydApp.appCtx?.let {
                    com.bydhooker.autostart.core.SystemAssetPublisher.publishBleConfigOnly(it, bleText)
                }
            } catch (t: Throwable) {
                com.bydhooker.autostart.core.EventLog.error(
                    "BLE_CFG_PUBLISH_ERR",
                    "清除凭据时重写 ble_cfg.txt 失败：" + t.javaClass.simpleName,
                )
            }
        }, "bydhooker-ble-clear").apply { isDaemon = true }.start()
        SettingsState.credAutoPlate = ""   // 修复：此前漏清，导致车牌掩码仍残留（清除不工作现象）
        SettingsState.auth = AuthUi.NONE
        SettingsState.authFailReason = ""
        // 清除即作废任何进行中的扫码会话，回到授权初始态
        SettingsState.qrPayload = ""
        SettingsState.qrRemainingSec = 0L
    }
}
