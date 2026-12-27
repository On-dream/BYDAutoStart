package com.bydhooker.autostart.bridge

/**
 * 跨进程契约常量（单一事实来源）。
 *
 * 数据流（裁定 G，架构 A，`research/P1前置验证/06` §9.1 / `07`）：
 * - **配置 / 授权 / 凭据**：设置页（模块 App，XposedServiceHelper）**写入** →
 *   宿主（本进程，XposedInterface.getRemotePreferences **只读**）经
 *   OnSharedPreferenceChangeListener 实时收取（框架原生 Diff 推送）。
 * - **宿主私有数据**（凭据密文 / 事件日志 / 状态）一律落宿主私有目录，
 *   **不经桥**（被 Hook 侧桥只读，宿主→设置页无通道）。
 *
 * 键名逐字取自 `15-程序设计.md` §6.2（`18` §1.4 裁定统一 `enabled`，
 * 不建 namespaced key）。字段子集见 06 §9.1：凭据由设置页经桥传入。
 */
object BridgeContract {

    /** Remote Preferences 组名（宿主与设置页共用同一组）。 */
    const val PREFS_GROUP = "bydhooker_main"

    /** Java 侧访问（XposedModuleEntry）。 */
    @JvmStatic
    fun getPrefsGroup(): String = PREFS_GROUP

    // ---- 配置键（`15` §6.2；P1-2 探针已真机验证同组读写）----
    const val KEY_ENABLED = "enabled"
    const val KEY_MODE = "mode"
    const val KEY_WINDOW_SECONDS = "windowSeconds"
    const val KEY_POLL_INTERVAL_MS = "pollIntervalMs"

    /**
     * @deprecated 「数据龄上限」滑块 2026-12-08（5.1.10）已删除，键不再被读取，
     *   门值帧龄改用固定常量 [FRAME_DOOR_MAX_AGE_SEC]。常量保留只为注明"这个键退役了"，
     *   存量 prefs 里残留该键不会报错（`ALL_KEYS` 已不再包含它，listener 直接忽略）。
     */
    @Deprecated("数据龄上限已改为固定常量 FRAME_DOOR_MAX_AGE_SEC")
    const val KEY_DATA_AGE_LIMIT_SEC = "dataAgeLimitSec"
    const val KEY_DOOR_OPEN_VALUE = "doorOpenValue"
    const val KEY_CONNECT_TIMEOUT_MS = "connectTimeoutMs"
    const val KEY_READ_TIMEOUT_MS = "readTimeoutMs"
    const val KEY_VERIFY_DELAY_MS = "verifyDelayMs"
    const val KEY_VERIFY_RETRY = "verifyRetry"

    // ---- NFC 方案键（`docs/30` §3.1；2026-11-11 22:5x 新增）----
    //
    // 注意方向：`nfc.event.*` 是**模块 App 写、宿主读**（与配置键同向，都是模块写）。
    // tsmclient 侧绝不碰这些键（P0-NFC-7 已证被 Hook 侧写不了）。

    /** NFC 方案总开关（与 APP 方案的 `enabled` 独立）。默认 false。 */
    const val KEY_NFC_ENABLED = "nfcEnabled"

    /** NFC 方案模式："M1" / "M2"，默认 "M1"。 */
    const val KEY_NFC_MODE = "nfcMode"

    /** 用户选中的触发卡 AID（hex 小写）——**唯一事件判据**；空 = 不触发（R-AID-7）。 */
    const val KEY_NFC_SELECTED_AID = "nfc.selectedAid"

    /** 选中卡的 cid（仅用于 UI 区分同 AID 的同名卡，**不参与判定**）。 */
    const val KEY_NFC_SELECTED_CID = "nfc.selectedCid"

    /** 选中卡的显示名（仅 UI）。 */
    const val KEY_NFC_SELECTED_NAME = "nfc.selectedName"

    // ---- 电源键三击自动上电（`docs/125`；6.3.0 新增）----
    //
    // 三击本身的「是否解锁」仍走 Settings.Global / 文件（`bydhk_triple_on`），不进 remote prefs；
    // 这里只放「解锁后是否继续上电 + 上电模式」，与 APP 方案的 `enabled` / `mode`
    // **完全独立**（旧版三击直接复用 APP 配置，6.3.0 起剥离）。

    /** 三击解锁后是否自动上电。默认 true（与旧版继承 APP 默认值等价）。 */
    const val KEY_TRIPLE_AUTO_POWER = "tripleAutoPower"

    /** 三击自动上电模式："M1"（开门上电）/ "M2"（解锁上电）。默认 "M1"。 */
    const val KEY_TRIPLE_POWER_MODE = "triplePowerMode"

    // ---- BLE 接近解锁（docs/46；2026-11-25 新增）----
    //
    // 方向与 NFC 一致：**模块 App 写、被注入进程（com.xiaomi.bluetooth）读**。
    // 键名不加命名空间前缀（沿用 `enabled` 的裁定），但一律带 `ble` 前缀以示归属。
    // 目标 MAC 是判据（软件层比对），`bleName` 只用于显示，**不得作判据**。

    /** BLE 方案总开关。**独立于 APP 方案的 [KEY_ENABLED]**。默认 false。 */
    const val KEY_BLE_ENABLED = "bleEnabled"

    /** BLE 解锁后是否继续走上电链（M1/M2）。默认 false。 */
    const val KEY_BLE_AUTO_POWER = "bleAutoPower"

    /** BLE 自动上电的模式："M1"（开门上电）/ "M2"（解锁上电）。独立于 APP 的 [KEY_MODE]。 */
    const val KEY_BLE_POWER_MODE = "blePowerMode"

    // 4.5.0 起删除 `bleScreenOff`（息屏BLE解锁）：息屏恒判，息屏侧只剩「夜间可用」。
    // 老配置里残留的该键不会再被读取 —— `ConfigStore.syncFromSnapshot`/`onRemoteChanged`
    // 对未知键直接忽略，不会崩；`buildBleConfigText` 也不再输出这一行。

    // 4.8.0 起删除 `bleFrameMode`（单帧 / 双帧二选一）：判定恒为单帧（用户 2026-12-01 拍板）。
    // 删除理由：双帧要"连续两帧都达标"，而实测帧间隔中位 6 s、最长 16 s，
    // 等第二帧常常多花 5~10 s，换来的抗抖动收益远不抵延迟。
    // 老配置里残留的该键不会再被读取 —— `ConfigStore.syncFromSnapshot`/`onRemoteChanged`
    // 对未知键直接忽略，不会崩；`buildBleConfigText` 也不再输出这一行。

    /**
     * 优化解锁体验：把扫描参数固定为 66/660（= 10% 占空比），并被改写后反复重写。
     * 与屏幕状态无关（亮屏息屏都一样）。默认 false（沿用系统自己那组值）。
     */
    const val KEY_BLE_BOOST = "bleBoost"

    // 4.6.0 起 `blePowerCheck`（解锁前校验车况）开关删除：车速校验**默认常开**，
    // 判据也从"是否上电"改成"车速 ≤ BLE_SPEED_LIMIT_KMH"（用户 2026-12-01 拍板）。

    /**
     * 解锁校验车况（2026-12-07）：解锁前在车速校验之外再看一眼 `powerGear`。
     *
     * 【为什么加】车速校验拦的是"车在动"，拦不住"车已上电但静止"（人坐在车里、
     * 或车在原地通电怠速）。那种状态下靠近车边再发一次解锁，既多余又可能与
     * 官方 App/钥匙正在做的操作打架。打开本开关 ⇒ **只有下电状态才解锁**。
     *
     * 【判据】`powerGear == 3`（= 已上电，全项目唯一实测确认的值）⇒ 不解锁；
     * 取不到 / 非 3 一律放行（与 `docs/67` U4「未知时解锁放行」同口径）。
     * 被拦下时**把状态机推进到 TRIGGERED**（`BleHitDetector.onUnlockDeclined`），
     * 否则同一帧持续达标会每 30 s 反复走一遍"唤醒 + 等 12 s"，白耗流量与电。
     * **落锁会话照留**（`BleAutoLock.onUnlockWithheld`，2026-12-07 用户拍板）：
     * 被拦只是"这次不解锁"，不是"这趟不落锁"—— 人走开后照常按离车判定落锁，
     * 锁不锁再由落锁侧的 pg 门禁当场复核。
     *
     * 默认 **false**：与既有行为一致（只做车速校验）。
     */
    const val KEY_BLE_UNLOCK_POWER_CHECK = "bleUnlockPowerCheck"
    const val DEF_BLE_UNLOCK_POWER_CHECK = false

    /**
     * 静止判据：车速 **≤ 2 km/h** 视为静止，才允许下发解锁 / 落锁 / 下电。
     *
     * 【为什么是 2】与车控 App `CarStateGate` 完全一致（`speed <= 2.0` 放行、否则
     * 拒绝"车辆运行中"），它用的是同一条 watch 通道、同一个 `speed` 字段。
     * 不取 0 是因为 GPS/轮速上报有轻微抖动，静止时可能显示 1；不取更大是因为
     * 3 km/h 以上已经是"车在动"。
     */
    const val BLE_SPEED_LIMIT_KMH = 2.0

    /**
     * 离车落锁（4.3.0，docs/50）：人离开后自动下发 `LOCKDOOR`。默认 **false**。
     *
     * 只在「本次是 BLE 命中解锁的那一次会话」里生效 —— 状态机没进过 TRIGGERED 就说明
     * 这次上车不是我们解开的，模块不插手（用户自己开的车、自己锁的车不归我们管）。
     */
    const val KEY_BLE_AUTO_LOCK = "bleAutoLock"
    const val DEF_BLE_AUTO_LOCK = false

    /**
     * 落锁下电（4.3.0；4.8.0 起 UI 文案从「落锁时关闭空调」改为「落锁下电」）。
     *
     * 实际下发的是 `CLOSEAIR`，但**实车确认它会让整车下电**：2026-12-01 18:45 与 19:57
     * 两次实测，落锁后车况 `powerGear=1`、仪表断电。所以面向用户一律说"下电"，
     * 小字注明实现路径（"通过关闭空调指令实现下电"）。详见 [CMD_CLOSE_AIR]。
     *
     * 依赖 [KEY_BLE_AUTO_LOCK]（落锁关着时这一项无意义、UI 置灰）。
     */
    const val KEY_BLE_AUTO_LOCK_POWER_OFF = "bleAutoLockPowerOff"
    const val DEF_BLE_AUTO_LOCK_POWER_OFF = false

    /**
     * 自定义落锁阈值（4.7.0）：打开后不再用 `enter - BLE_EXIT_DELTA_DB`，改用下面那个绝对值。
     * 默认 false（= 沿用"解锁阈值 - 10 dB"）。
     */
    const val KEY_BLE_LOCK_CUSTOM = "bleLockCustom"
    const val DEF_BLE_LOCK_CUSTOM = false

    /**
     * 落锁阈值（dBm 绝对值，负数）。0 / 正数 = 未设置，回落到 `enter - 10`。
     * **不得大于解锁阈值**，读写两侧都会夹（见 `BleConfig.exitFor`）。
     */
    const val KEY_BLE_LOCK_THRESHOLD = "bleLockThreshold"
    const val DEF_BLE_LOCK_THRESHOLD = 0

    /**
     * BLE 配置版本号（毫秒时间戳，3.4.12）。
     *
     * 【为什么需要】蓝牙进程的 remote prefs 是「只读镜像 + 增量 diff」，一旦漏掉一次
     * 推送就永久落后（2026-11-27 实测：11-26 23:43 之后 15 小时没收到任何变更，
     * 一直在用 enter=-79 / pocket=false）。3.4.12 起配置同时落一份文件给蓝牙进程读，
     * 两侧都带 rev，取 rev 大的那份 —— 谁新用谁，通道自动切换，不会互相覆盖。
     */
    const val KEY_BLE_CFG_REV = "bleCfgRev"

    /** 口袋模式：息屏即视为口袋，使用 [KEY_BLE_POCKET_THRESHOLD]。默认 false。 */
    const val KEY_BLE_POCKET = "blePocket"

    /**
     * 夜间可用：22:00–06:00 是否允许判定解锁并保持扫描。默认 false（耗电）。
     *
     * 关着时夜间**不区分亮灭屏，一律不解锁**（5.0.9，`BleConfig.shouldJudge`）。
     */
    const val KEY_BLE_NIGHT = "bleNight"

    /** 亮屏进入阈值（dBm，负数越大越宽松）。默认 [DEF_BLE_SCREEN_THRESHOLD]。 */
    const val KEY_BLE_SCREEN_THRESHOLD = "bleScreenThreshold"

    /** 口袋进入阈值。默认 [DEF_BLE_POCKET_THRESHOLD]。 */
    const val KEY_BLE_POCKET_THRESHOLD = "blePocketThreshold"

    /** 目标车 BLE MAC（大写冒号，如 `CC:F2:15:BE:FB:CC`）。空 = 未学习，不判定。 */
    const val KEY_BLE_MAC = "bleMac"

    /** 目标车显示名（如 `BYD BLE3`）。**仅 UI**。 */
    const val KEY_BLE_NAME = "bleName"

    /**
     * **车机蓝牙（BR/EDR）MAC** —— 与 [KEY_BLE_MAC] 是两个不同的地址（`docs/74 §4` 实测：
     * 车机 `…EC:A3` / 车旁 BLE 广播 `…1A:9A`）。
     *
     * 用途（`docs/79`）：本机拿它判「车机是否仍在通电」——已连接 ⇒ 视为车仍在上电/通电 ⇒
     * 抑制解锁、抑制落锁、并给下电加一层 30 s 观察窗。空 = 用户没选，所有相关判据**全部不生效**
     * （保持既有行为，这是新功能默认不改变老行为的口径）。
     */
    const val KEY_BLE_CAR_BT_MAC = "bleCarBtMac"

    // ---- BLE 本地直连（6.0.0，`docs/109`；6.1.2 起不再有独立开关）----
    //
    // 【为什么要进 CFG_KEYS 与 ble_cfg.txt】蓝牙进程的 prefs 是"只读镜像 + 增量 diff"，
    // 实测会连续十几小时收不到变更（见 [KEY_BLE_CFG_REV] 注释）。而这份材料/标定
    // 恰恰是"设置页写入、蓝牙进程读取"——只写 prefs 的话，车库里改完永远不生效。
    // 所以这几个键必须同时出现在：① CFG_KEYS ② `buildBleConfigText` ③ ConfigStore。
    //
    // ⚠ 6.1.2（用户口径）：**`bleDirect` 开关已删除**。本地直连不再是"可选接管"，
    // 它就是 BLE 方案本身的实现 —— 探针卡片不该有能力关掉模块的基础功能。
    // 现在的接管条件只有两个：`bleEnabled`（总开关）+ 材料齐（pwd / dk）。
    // 存量 prefs 里的 `bleDirect` 会被当成未知键忽略，不需要迁移。


    // ---- 靠近解锁：预热建连 + 连接态判据（`docs/110`，2026-12-13）----
    //
    // 三个新键，**必须同时出现在 `XposedServiceGate.buildBleConfigText` 里** ——
    // 蓝牙进程真正读的是文件主通道（prefs 镜像会僵死十几小时）。

    // 6.3.10（docs/135）：建连确认离开的触发阈值 A 去掉配置键与设置页滑块，
    // 固定 = 落锁阈值 + 10 dB（`BleConfig.leaveAFor` 直接由 `exitFor(enter)` 推导）。

    /**
     * 断连冷却（秒）：主动断开后这段时间内**不再重建连接**。
     *
     * 【为什么是必需的配套而不是可选项】`docs/110` §10.1：取消预热信号阈值后，
     * "只要扫到就建连"，而实测手机扫描从不关闭（`enable=0` 出现 0 次），
     * 于是"连接窗口到 → 断开 → 立刻又扫到 → 重建"会变成死循环。
     * 冷却只作用在"主动断开之后"，不影响靠近时的响应速度。
     *
     * 6.3.1（`docs/126`）：去掉设置页滑块，**固定 60 s**（执行层直接读本常量）。
     */
    const val DEF_BLE_WARM_COOLDOWN_SEC = 60

    /**
     * 开门检测窗口（秒）：解锁成功到下发上电的最长等待（`docs/110` §4.4）。
     * 窗口内每秒**读缓存**门位（不主动 GATT read），门开即单发上电。
     */
    const val KEY_BLE_DOOR_WINDOW = "bleDoorWindow"
    const val DEF_BLE_DOOR_WINDOW_SEC = 60

    /** 车钥匙 dk（32 位 hex，大写）。空 = 没有材料，直连不接管。 */
    const val KEY_BLE_DIRECT_DK = "bleDirectDk"

    /** 首选 keyNo（探针 P3 会实测出真值）。 */
    const val KEY_BLE_DIRECT_KEYNO = "bleDirectKeyNo"

    /** 备选 keyNo；与首选相同（或缺失）表示只有一个候选。 */
    const val KEY_BLE_DIRECT_KEYNO_ALT = "bleDirectKeyNoAlt"

    /** 字节语义档案（[com.bydhooker.autostart.ble.BleCalibration.toText] 的文本）。 */
    const val KEY_BLE_DIRECT_CALIB = "bleDirectCalib"

    /**
     * 完整钥匙材料（[com.bydhooker.autostart.ble.KeyMaterial.toText] 的文本）。
     *
     * 【为什么不复用 [KEY_BLE_DIRECT_DK]】实车证明这个端点经常**没有 dk**：
     * legacy 族靠 `blueToothPassword` + 协议族号，DK 族才要 dk。一个键存一份
     * 结构化材料，比"dk / pwd / proto / state / mac 各开一个键"少四次三处同步。
     */
    const val KEY_BLE_DIRECT_MATERIAL = "bleDirectMaterial"

    // ---- 凭据键（裁定 G：设置页 AuthFlow 前移后经桥传入；宿主收到后 Keystore 加密落私有）----
    const val KEY_CRED_WATCH_IMEI = "cred.watchImei"
    const val KEY_CRED_SIGN_TOKEN = "cred.signToken"
    const val KEY_CRED_ENCRY_TOKEN = "cred.encryToken"
    const val KEY_CRED_PASSWORD = "cred.passWord"
    const val KEY_CRED_VIN = "cred.vin"
    const val KEY_CRED_IDENTIFIER = "cred.identifier"
    const val KEY_CRED_IDENTIFIER_TYPE = "cred.identifierType"
    const val KEY_CRED_VEHICLE_BRAND = "cred.vehicleBrand"
    const val KEY_CRED_APP_CHANNEL = "cred.appChannel"
    const val KEY_CRED_APP_VERSION = "cred.appVersion"
    const val KEY_CRED_AUTO_TYPE = "cred.autoType"
    const val KEY_CRED_AUTO_PLATE = "cred.autoPlate"
    const val KEY_CRED_TBOX_VERSION = "cred.tboxVersion"
    const val KEY_CRED_ACQUIRE_TS = "cred.acquireTokenTimestamp"
    const val KEY_CRED_PRESENT = "cred.present"

    /** 全部桥键（listener 过滤用；任何未知键一律忽略）。 */
    val ALL_KEYS: Set<String> = setOf(
        KEY_ENABLED, KEY_MODE, KEY_WINDOW_SECONDS, KEY_POLL_INTERVAL_MS,
        KEY_DOOR_OPEN_VALUE, KEY_CONNECT_TIMEOUT_MS,
        KEY_READ_TIMEOUT_MS, KEY_VERIFY_DELAY_MS, KEY_VERIFY_RETRY,
        KEY_CRED_WATCH_IMEI, KEY_CRED_SIGN_TOKEN, KEY_CRED_ENCRY_TOKEN,
        KEY_CRED_PASSWORD, KEY_CRED_VIN, KEY_CRED_IDENTIFIER,
        KEY_CRED_IDENTIFIER_TYPE, KEY_CRED_VEHICLE_BRAND, KEY_CRED_APP_CHANNEL,
        KEY_CRED_APP_VERSION, KEY_CRED_AUTO_TYPE, KEY_CRED_AUTO_PLATE,
        KEY_CRED_TBOX_VERSION, KEY_CRED_ACQUIRE_TS, KEY_CRED_PRESENT,
        // NFC（`docs/30` §3.1）：架构 C 下只剩「选项 + 选中卡」，事件键已删
        KEY_NFC_ENABLED, KEY_NFC_MODE, KEY_NFC_SELECTED_AID, KEY_NFC_SELECTED_CID,
        KEY_NFC_SELECTED_NAME,
        // 三击自动上电（`docs/125`）：独立于 APP 方案的 `enabled` / `mode`
        KEY_TRIPLE_AUTO_POWER, KEY_TRIPLE_POWER_MODE,
        // BLE（`docs/46` §7）
        KEY_BLE_ENABLED, KEY_BLE_AUTO_POWER, KEY_BLE_POWER_MODE,
        KEY_BLE_BOOST, KEY_BLE_CFG_REV, KEY_BLE_UNLOCK_POWER_CHECK,
        KEY_BLE_POCKET, KEY_BLE_NIGHT, KEY_BLE_SCREEN_THRESHOLD, KEY_BLE_POCKET_THRESHOLD,
        KEY_BLE_LOCK_CUSTOM, KEY_BLE_LOCK_THRESHOLD,
        KEY_BLE_MAC, KEY_BLE_NAME, KEY_BLE_CAR_BT_MAC,
        // 本地直连（`docs/109`）：材料/标定/槽位号。开关已删（6.1.2），随 `bleEnabled` 生效。
        KEY_BLE_DIRECT_DK, KEY_BLE_DIRECT_KEYNO,
        KEY_BLE_DIRECT_KEYNO_ALT, KEY_BLE_DIRECT_CALIB, KEY_BLE_DIRECT_MATERIAL,
        // 靠近解锁：预热建连 + 连接态判据（`docs/110`）
        KEY_BLE_DOOR_WINDOW,
    )

    /**
     * **可以给宿主看的车辆信息**（`docs/31` 第 3 步）。
     *
     * 快速授权（`WatchKeyLoginHook`）构造 `DiLinkAutoInfo` 只需要这几个字段，
     * 它们官方 App 界面本来就显示，不构成凭据泄露。
     */
    val HOST_VISIBLE_CRED_KEYS: Set<String> = setOf(
        KEY_CRED_VIN, KEY_CRED_AUTO_TYPE, KEY_CRED_TBOX_VERSION,
        KEY_CRED_VEHICLE_BRAND, KEY_CRED_APP_CHANNEL,
    )

    /**
     * **只能留在模块进程的敏感凭据**（`docs/31` 第 3 步）。
     *
     * 这几个能直接发车控指令，写进 remote prefs 就等于把 token 交到另一个进程，
     * 一旦宿主被逆向/抓内存就全暴露。执行层搬走后宿主不再需要它们。
     */
    val SECRET_CRED_KEYS: Set<String> = setOf(
        KEY_CRED_WATCH_IMEI, KEY_CRED_SIGN_TOKEN, KEY_CRED_ENCRY_TOKEN,
        KEY_CRED_PASSWORD, KEY_CRED_IDENTIFIER, KEY_CRED_IDENTIFIER_TYPE,
    )

    /** 凭据类键（收到任一即触发 CredentialVault 重载）。 */
    val CRED_KEYS: Set<String> = setOf(
        KEY_CRED_WATCH_IMEI, KEY_CRED_SIGN_TOKEN, KEY_CRED_ENCRY_TOKEN,
        KEY_CRED_PASSWORD, KEY_CRED_VIN, KEY_CRED_IDENTIFIER,
        KEY_CRED_IDENTIFIER_TYPE, KEY_CRED_VEHICLE_BRAND, KEY_CRED_APP_CHANNEL,
        KEY_CRED_APP_VERSION, KEY_CRED_AUTO_TYPE, KEY_CRED_AUTO_PLATE,
        KEY_CRED_TBOX_VERSION, KEY_CRED_ACQUIRE_TS, KEY_CRED_PRESENT,
    )

    // ---- 固定常量（`15` §6.2 / §10.3；不进桥，代码内使用）----
    const val APP_VERSION = "570"
    const val KEYSTORE_ALIAS = "bydhooker.cred.v1"

    /**
     * M2（解锁上电）内部新鲜度固定常量（用户 10:50 拍板 B：不读 dataAgeLimitSec）。
     *
     * ⚠️ 2026-12-05 起**不再被任何判定引用**：新鲜度已按字段拆到下面的
     * `FRAME_MAX_AGE_LOCK_SEC` / `FRAME_MAX_AGE_POWER_SEC`。保留这个常量只为
     * 设置页说明文字（`SettingsTab`）与历史文档引用，值仍是 30。
     */
    const val M2_STATUS_MAX_AGE_SEC = 30

    // ---- 字段级帧龄（2026-12-05 用户拍板：取帧/用帧分离）----
    //
    // 【为什么不再在取帧层按年龄重试】
    // 车休眠时服务端根本不上报（12-04 实测：`code=29 暂无车况数据`，或反复回同一份
    // 16.8 分钟前的快照）。按年龄重试 = 在 600 ms 内连发 3~8 次请求，正是 BYD 侧
    // 限流的触发条件，而且重试也拿不到新数据。**超龄帧必须照收**，新鲜度改由消费侧
    // 按字段判 —— 每个字段的真实变化速度差一个量级，共用一个 30 s 本来就不对。
    //
    // | 字段 | 真实变化速度 | 上限 | 超限降级为 |
    // |---|---|---|---|
    // | `leftFrontDoor` | 人开门的动作，秒级 | [FRAME_DOOR_MAX_AGE_SEC]（固定 30 s） | null ⇒ G-5「未知不触发」 |
    // | `doorLockFL` | 车端 1~2 s 回写 | [FRAME_MAX_AGE_LOCK_SEC] | 不更新 `lockTs`（不参与提醒/复核） |
    // | `powerGear` | 慢变量（状态跃迁） | [FRAME_MAX_AGE_POWER_SEC] | null ⇒ 不做 G-6 跳过 |
    // | `speedKmh` | 快变量 | 10 s（上电）/ 不限（下电） | 未知（`BleStatusCache`） |
    //
    // 唯一保留的**整帧丢弃**：`timeSec` 本身不可信（≤0 或超过 [FRAME_GARBAGE_AGE_SEC]）。

    /** 门锁值可用帧龄：车端 1~2 s 回写，旧值反映不了"刚锁上"这件事。 */
    const val FRAME_MAX_AGE_LOCK_SEC = 30

    /**
     * `powerGear` 可用帧龄。
     *
     * 超限时**降级为 null（不当"已上电"）**：宁可多发一次 start，也不能拿一份旧快照的
     * `powerGear=3` 把上电跳掉 —— 那是「开门不上电」的直接原因。
     */
    const val FRAME_MAX_AGE_POWER_SEC = 30

    /**
     * 帧龄绝对上限：超过即视为时间戳损坏。
     *
     * `time=0` 会算出 17 亿秒（1970 年至今），12-04 有 46 条这种帧。这类帧不是"旧数据"，
     * 是**没有时间戳的数据**，任何字段都不采信。
     */
    const val FRAME_GARBAGE_AGE_SEC = 86_400L

    // ---- 取帧会话：一次触发 + 同 serial 轮询（2026-12-05 用户拍板 A）----
    //
    // 【为什么】第三方车控（`qinl-car 3.26.116`，解包在 `.scratch/qinl`）的 `fetchRealtime`
    // 有四条实测结论，正好对上我们 12-04~12-05 的症状：
    //   ① 云端在 `vehicleRealTimeRequest` 响应里回的 `requestSerial` **才是取结果的钥匙**。
    //      用本端自己生成的号去问 → 云端固定回 `code=29 暂无车况数据`；
    //   ② 车把数据推上云要 3~6 s，只查一次永远拿空壳（全 0、onlineState=-1、时间戳 1970）；
    //   ③ 轮询时**时间戳/随机数每轮都要换、但 serial 必须不变**（换了就等于另一次触发，
    //      依旧查无结果 —— 官方注释原话）；
    //   ④ 并发触发会互相顶掉云端的 requestSerial ⇒ 必须串行。
    // 我们旧实现是**每个 tick 重新触发 + 立刻查结果**，正好落进"刚触发、还没推上来"的空窗，
    // 12-05 09:38 那 12 秒里的三个 `time=0` 帧就是这么产生的。

    /**
     * 同一 `requestSerial` 的**兜底**最长复用时间；超过就重新触发。
     *
     * ★ 2026-12-08（docs/78，用户拍板）起，**换号不再由 TTL 主导**，而由「是否已采到
     * 一份新帧」主导：`pollOnce` 只在读到**新鲜帧**（`time>0 && age≤30`）时置
     * `rtNeedNewSerial`。正常节奏下串号活 5~6 s。TTL 现在只负责一种情况：
     * **一直拿不到新鲜帧**（车休眠、云端只回 `code=29`/空壳/旧帧）时，防止串号永久不失效。
     *
     * ⚠ **必须 ≥ 车机「取数 + 上传」的实际耗时**（实测 3~10 s）。12-05 12:13 实测证明
     * **触发比上传快会把上报打断**：TTL=2 s 时 60 s 内 30 次触发，**一份新快照都没拿到**
     * （只有一份 16 分钟前的旧帧 + 一堆 `code=29` / `time=0`）。
     * 取 30 s = `FRAME_MAX_AGE_POWER_SEC`，超这个龄的帧本来就要作废，语义一致。
     *
     * 【对照数据（同一台车、同一天）】
     *
     * | 窗口 | TTL | 60 s 内的快照 |
     * |---|---|---|
     * | 11:51:16–11:52:13 | 10 s | **4 份新鲜帧**：11:51:16 / 33 / 43 / 54（age 均 0~9 s，间隔 10~17 s） |
     * | 12:13:52–12:14:51 | 2 s | **0 份新帧**：唯一一份是 11:57:43（age 971 s），其余全是 `code=29` / `time=0` |
     * | 12-08 00:36（docs/78） | 30 s + 见帧即换 | **40 s 拿 5 份新鲜帧**，步进 5~6 s |
     *
     * 机理：每次触发会让车机重新走一遍「采数据 → 加密 → 上传」，这个链路要 3~10 s。
     * 2 s 就换号等于在它传完之前再踢一脚，车机一直重启上传 ⇒ 云端永远拿不到完成品。
     * 这正是「催得太急反而没有」——2 s 那一版是本文件唯一一次实测**变差**的参数改动。
     *
     * 【与「见帧即换」为什么不冲突（5.0.27 修正版）】快换号之所以催死上传，是因为
     * **车机还没传完就换**。所以作废串号必须严格限定在「这一份确实到手了」之后：
     * `time=0`（车机正在传）和 `time>0` 但超龄（云端这一号还没有新采样）都**不能换号**。
     * 5.0.26 把这两种也当废帧换 ⇒ 现号寿命 3~4.5 s，60 s 开窗 0 份新鲜帧（`docs/80`）。
     *
     * 【曾经想解决的】3 s 的开门事件 vs ~10 s 一份快照，命中率上限只有 30%，第三方的思路是
     * 加密触发；实测证明此路不通：**快照频率是车端的硬上限，不是采样密度问题**。
     * 详见 `docs/59`（含「漏拍无法补救」的 106 字段核对）。
     */
    const val RT_SERIAL_TTL_MS = 30_000L

    /**
     * 两次 `vehicleRealTimeResult` 的最小间隔。
     *
     * ★ 2026-12-08（docs/78，用户拍板）：**1.5 s → 1 s**。
     *
     * docs/78 实测「同串号 1 s 连查 + 见帧即换」在 40 s 拿到 5 份新鲜帧（步进 5~6 s）；
     * 1.5 s 会把读取节拍拖回 ~7 s，白丢一档密度。这个节流**只约束 result 读**，
     * 不触发上传（触发是 `vehicleRealTimeRequest`，另受 [RT_TRIGGER_MIN_GAP_MS] 约束），
     * 所以降到 1 s 不会打断车机上传。
     *
     * ⚠ **限流回退开关**：若真机出现 `Rejected 224`（云端网络繁忙/频次），
     * 把本值调回 1_500L 即可（docs/57 §8.3 记过这个风险）。
     */
    const val RT_POLL_GAP_MS = 1_000L

    /**
     * **开窗取帧的「一轮」最长时长**（2026-12-08，5.1.6 周期制）。
     *
     * 一轮 = 换新号 + 打一发唤醒 → 之后每个 tick 只读不催 → 拿到有效车况
     * （`time>0` 且门/锁值非 null）或满本值 ⇒ 本轮结束，下一 tick 开新一轮。
     *
     * 【为什么 10 s】车端从被唤醒到把数据推上来实测 3~10 s（`docs/65` §7）。取 10 s 正好
     * 覆盖这条链路：到点还没有新记录，说明这一次唤醒没换来采样，该重新催了。
     *
     * 【调大/调小】调小 ⇒ 催得更急、唤醒次数多；调大 ⇒ 一轮里可能白等（车端早就不动了）。
     * 两轮之间还有 [POLL_CYCLE_MIN_MS] 地板，所以调小不会打成风暴。
     */
    const val POLL_CYCLE_MAX_MS = 10_000L

    /**
     * **两轮之间的最短间隔**（2026-12-08，5.1.6 周期制）。
     *
     * 值取 3.0 s = 换号地板 [RT_TRIGGER_MIN_GAP_MS]（2.5 s）**加 0.5 s 余量**。
     *
     * 【为什么比地板多 0.5 s】换号地板是从「上一次触发请求」算起，而触发发生在本轮
     * 起始**之后** —— 中间隔着那一发唤醒的 HTTP（`WakeGate` → `remoteAwakeRequest`，
     * 正常 0.2~0.5 s，超时路径可到 1.5 s）。两轮间隔若正好等于地板，落点差一个唤醒的耗时
     * 就会被地板挡回（`ensureSerial` 返回 null ⇒ `Failed("trigger")`）—— 那一轮已经打过
     * 唤醒，却连一次取帧都没做，白烧一轮。
     *
     * 【2026-12-08 夜间：3.5 → 3.0】地板同步从 3 s 降到 2.5 s（用户要求，见
     * [RT_TRIGGER_MIN_GAP_MS] 的说明）。**只降地板不降这个值等于什么都没改** ——
     * 两轮间隔被地板之外的第二道门卡在 3.5 s。两者必须一起动。
     *
     * 【为什么必须有地板】「有效车况」的判据不要求新鲜（用户口径）⇒ 云端回放冻结快照时
     * 那一帧（`time>0`、门=0、锁=2）同样成立 ⇒ 若只看「拿到就开下一轮」，1~2 s 就会换一次号。
     * 而「换号快于车机上传窗口」正是 5.0.26 实测失败的原因（60 s 窗 0 份新鲜帧，`docs/68`）。
     * 有了这个地板，每轮至少 3.0 s，一轮最多一次换号 + 一次唤醒。
     *
     * ★ **2026-12-08（5.1.10）起本常量只是下限与默认值** —— 运行时值由设置页
     * 「轮询间隔」滑块驱动（2.5 / 3.5 / 4.5 s），读 [ConfigStore.pollCycleMinMs]。
     * 本值同时充当 clamp 的下界：存量 prefs 里可能还是旧的 1000（旧语义 1 s）或
     * 3000（5.1.10 语义），若直接采信会退回「每 1 s 换一次号」的 5.0.26 画像。
     *
     * ★ **2026-12-09（5.1.12）：3 000 → 2 500**。理由见 [ROUND_FRAME_SKEW_SEC] 之后
     * 那一段「F3 与 tick 量化」：地板改从**真实触发**起算后，MIN 多了约 0.35 s（唤醒 HTTP）
     * 的偏移，落到 1 s 的 tick 网格上就整整多等一格 —— 实测 10:39 那窗变成 4 s 一轮
     * （`docs/94` §4）。取 2 500 后 tick 3 判 `3.0−0.35=2.65 ≥ 2.5` 通过 ⇒ 回到 3 s 一格；
     * 而「冻结快照抑制」仍是有效的 3 s（门槛只在 tick 上判，2.5 必然落到第 3 格）。
     */
    const val POLL_CYCLE_MIN_MS = 2_500L

    /** 「轮询间隔」滑块的上限（ms）：每轮最长 4.5 s。见 [POLL_CYCLE_MIN_MS]。 */
    const val POLL_CYCLE_MIN_MAX_MS = 4_500L

    /**
     * 「本窗有效车况」的**时间下限容差**（秒，2026-12-09，5.1.11 / F1）。
     *
     * 判据从「`time>0` 且门/锁值非 null」改为再加一条：`time ≥ 窗口开启时刻 − 本值`。
     *
     * 【为什么加这条】窗口刚开时车还在深睡，云端手里只有**上一窗/睡着前**的旧快照，
     * 而那份快照字段齐全（门=0、锁=2 全非 null）⇒ 按旧判据就算「有效」⇒ 本轮当场结束。
     * 2026-12-09 07:24 实测：窗口 +0.4 s 读到 `age=1146 s` 的 19 分钟旧帧 ⇒ 本轮 0.4 s 收工
     * ⇒ 接下来 3 s 只能空转（还带着 `GATE_SKIP 门值未知`），到期后再换一次号 —— 把第一发
     * 唤醒刚启动的那次采样作废掉。窗口头因此白烧 3~4 s，采样密度从 3 s/份掉到 5 s/份。
     *
     * 加下限后：旧帧不再能结束本轮 ⇒ 同一个 serial 每 1 s 连读（只读不催）⇒ 车端把本窗
     * 产出的那份采样推上来时才结束本轮，中间不再有第二次换号。
     *
     * 【为什么留 2 s】车端 `time` 与手机时钟有 ±1 s 偏差（`docs/90` §4.5 实测 −1 s），
     * 留 2 s 余量，避免把「窗口开启后 0.5 s 采到的那份」误判成旧帧。
     *
     * ⚠ 本值**只影响「本轮何时结束」**，不参与 Gate：超龄帧的 `0→1` 边沿照旧按
     * [DOOR_EDGE_ON_STALE] 采信，门开事件不会被这条挡掉。
     */
    const val ROUND_FRAME_SKEW_SEC = 2L

    /**
     * **手动「获取车况」的总预算**（2026-12-08，5.1.3）。
     *
     * 首页点一次「获取车况」= 换新号 + 连读到**一份有效帧**（`time>0`，**不限新旧**；
     * `time=0` 空壳不算）为止，期间按钮保持「获取中…」置灰、不可重复点击。
     *
     * 【为什么取 30 s】= [RT_SERIAL_TTL_MS]，正好覆盖「一个串号的完整寿命」：
     * 车机上传窗口 3~10 s，若这一个号始终推不上来，30 s 后会换新号再试一轮，
     * 用户最多等到的就是这一次换号的边界。
     *
     * 【必须有上限】车机彻底不上报（整车断电/停推）时若无限等，按钮会永远灰着，
     * 用户再也无法操作 —— 到点必须交回结论，由调用方给出「没有有效数据」的文案。
     */
    const val STATUS_QUERY_BUDGET_MS = 30_000L

    /**
     * 触发的最小间隔：网络失败时不许每个 tick 都重触发（把失败放大成请求风暴）。
     *
     * 【为什么 12-05 试过 1.5 s 又退回 3 s】1.5 s 能少浪费一个 tick，但「因快照陈旧而换号」
     * 同样受这道地板约束 —— 1.5 s 会让 `time=0` / 冻结快照触发**连续换号**（12:13 那窗
     * 2 s TTL 下就是每 2 s 踢一次车机，结果一份新快照都没拿到）。3 s 是 11:51 窗口
     * （唯一一次「10 s TTL + 4 份新鲜快照」）实测时的值，保持与之一致。
     *
     * ★ **2026-12-08 夜间：3 s → 2.5 s**（用户要求）。
     * 起因是周期制（5.1.6）里出现 `取车况失败（trigger）`：两轮间隔 3.0 s 是按「地板 3 s」
     * 算的，而触发发生在轮起始**之后**（中间夹着唤醒 HTTP），落点差几十毫秒~1.5 s 就被挡回。
     * 降到 2.5 s 是给「唤醒耗时」让出余量，不是因为「换号更快就能拿到更新鲜的帧」——
     * **换号快于车端上传窗口只会更差**（`docs/68` 5.0.26 事故，60 s 窗 0 份新鲜帧）。
     *
     * ⚠ 安全边界：本值仍须明显大于「车端 采样→加密→上传」的起点（实测新帧在唤醒后
     * ~2 s 出现，`docs/89` §9.6），且 [POLL_CYCLE_MIN_MS] 必须 ≥ 本值 + 唤醒耗时。
     * 若真机出现换号风暴（串号寿命 ≤3 s 且 `time` 不动），先退回 3 s。
     */
    const val RT_TRIGGER_MIN_GAP_MS = 2_500L

    /**
     * **「暂无数据」的宽限期**：触发后这段时间内收到 `code=29` / 空壳，一律视为
     * 「云端已受理、车机还在推」，**不计陈旧**。
     *
     * 官方实测推送 3~6 s；给 10 s 是留出车机刚被唤醒时的余量。若没有这条，
     * 旧的「连续 5 次陈旧就关窗」会在 5~6 s 把窗口提前关掉 —— A 的修复等于白做。
     */
    const val RT_READY_WAIT_MS = 10_000L

    /** 触发后这么久仍无数据 ⇒ 唤醒车端一次（G-4/A7 的接通点，配合下面的全局地板）。 */
    const val RT_AWAKE_AFTER_MS = 6_000L

    /**
     * 唤醒的全局地板：30 s 内最多唤醒一次。
     *
     * 官方口径是「自动刷新 5 min、用户主动刷新 30 s」。我们的窗口本身就是用户动作
     * （解锁/刷卡/三击）触发的，取 30 s —— 连续几次解锁不会把云端打爆。
     */
    const val AWAKE_MIN_GAP_MS = 30_000L

    /**
     * 一个窗口内最多唤醒几次（配合上面的 30 s 地板 ⇒ 60 s 窗口最多 2 次）。
     *
     * 【为什么不再是 1 次】2026-12-05 10:15 实测：窗口一开就唤醒了（HTTP 200），
     * **之后 50 s 车端一帧都没推上来**，直到 10:17:03 下发落锁指令才醒。一次唤醒
     * 显然不够 —— 指令能唤醒 T-Box，唤醒请求自己却不能（或延迟 60~90 s）。
     * 多补一次的成本只是一个 HTTPS POST，比"整窗瞎等"划算得多。
     */
    const val AWAKE_MAX_PER_WINDOW = 2

    // ---- 2026-12-06 取帧方案（docs/67，用户拍板）----

    /**
     * 唤醒的**去重地板**：3 s 内只发一发（`docs/67` §4.2 U2）。
     *
     * 开窗期 10 s 节拍 与 上电 +3 s 复核唤醒 会撞（例如 +23 / +26 两发），
     * 两源共用这一道地板：谁先到谁发，后者跳过并落一行日志（便于复盘时区分
     * "被去重"与"没发"）。
     *
     * ⚠️ 它**取代**了旧的 `AWAKE_MIN_GAP_MS`（30 s）在 M1 链路上的作用 ——
     * 旧 30 s 地板是"别把云端打爆"的猜测，实测 4 连发 4/4 `code=0` 无限流
     * （`docs/63` §3）。30 s 常量保留给非 M1 的自愈路径（[AWAKE_MAX_PER_WINDOW] 那一套）。
     */
    const val WAKE_DEDUP_MS = 3_000L

    /**
     * 开窗期唤醒周期（`docs/67` D7，**2026-12-06 由 10 s 改为 5 s**）：命令 **+3 s** 起，之后每 5 s。
     *
     * 【为什么改】`docs/71` 对 12-06 那次真车开门上电做了逐帧分解：端到端 28 s 里
     * 我方判定+下发只占 1 s，其余 27 s 全在等车端产帧（等首帧 9 s、等门开 8 s、等上电 10 s）。
     * 同一窗口出现 **4 发唤醒 → 4 份新快照（延迟 1/2/5/7 s）**，是迄今最强的正向证据。
     * 若"唤醒→新帧 1~7 s"成立，节拍 5 s 可把 13 s 的采样空档压到 5~7 s。
     *
     * 【为什么原来是 10 s】单发唤醒实测 ~2 份快照、产数窗口 ~15 s（`docs/68` R/F 对照），
     * 10 s 略短于 15 s ⇒ 相邻两发有部分重叠，宁可重叠不留缝。
     *
     * ⚠️ **知情选择**：`docs/66` 的对照结论是「60 s 窗内唤醒动作 8→15 次、份数不增」，
     * 与上面的 4/4 证据矛盾且未调和（`docs/71` §4 列了两者的干扰因素）。
     * 用户 2026-12-06 13:50 明确要求「直接改，压到 5 s」，**未先跑干净对照**。
     * ⇒ 将来若捕获率无改善、或出现限流/耗电问题，**不得当作实现 bug 复盘**，
     *   依据是 `docs/71` §7 与本注。
     */
    const val WAKE_CADENCE_PERIOD_MS = 5_000L

    /** 开窗期第一发唤醒的起点（命令后，`docs/67` D7）。避开命令执行本身（3~15 s）。 */
    const val WAKE_CADENCE_FIRST_MS = 3_000L

    /**
     * 开窗期唤醒的总次数上限——**不再有固定常量**，按窗口长度动态算。
     *
     * 见 `WindowManager.wakeCadenceMaxIdx(periodMs, firstMs)`：
     * `上限 = floor((窗口跨度 − firstMs) / periodMs) + 1`。
     * 60 s 窗口 + 5 s 档 ⇒ 12 发（+3/+8/+13/…/+58）；180 s 窗口 ⇒ 36 发；10 s 窗口 ⇒ 2 发。
     *
     * 【为什么去掉固定值】原 `WAKE_CADENCE_MAX = 6/12` 是按 60 s 默认窗口写死的，
     * 而 `ConfigStore.windowSeconds` 可调 10~180 s —— 180 s 时只覆盖到命令后 ~60 s，
     * 后半段等于没有节拍（`docs/71` §7.1 记过这个缺陷）。用户 2026-12-06 要求改为动态。
     */

    /**
     * 「无基线」时唤醒后等一帧的时间（`docs/67` D4）。
     *
     * 实测唤醒后首帧要 3~10 s 才上来（`docs/65` §7），12 s 是留了余量的上限。
     * 等不到 ⇒ 按「车速未知」处理（解锁/落锁放行、下电拒绝，`docs/67` §7）。
     */
    const val WAKE_AWAIT_MS = 12_000L

    /**
     * 预热（段一）总预算与换号上限（`docs/67` D3）。
     *
     * 拿不到可用帧时**不许无限轮询**：休眠车实测 12 次触发 / 90 s、0 份新数据
     * （`docs/65` P2 段），无限轮询等于每 5 s 催一次云端，零收益还要冒限流风险。
     * 超限即退回「等 RSSI 达标走唤醒分支」。
     */
    const val PREWARM_BUDGET_MS = 30_000L

    /** 预热期间最多换号触发几次（配合上面的时间上限）。 */
    const val PREWARM_MAX_TRIGGERS = 3

    /**
     * 「预热基线超龄」的判定线（秒）：超过它就在收工前**补一发唤醒**。
     *
     * 【为什么需要它（2026-12-09 5.1.14，用户口径）】预热只做 `read + 换号`、**不发唤醒**，
     * 而实测（`docs/68` R 组 + `docs/99` 11:55 窗）证明：**只 trigger 不唤醒，深睡车端
     * 一份采样都不出**。于是出现「解锁后 3 s 拉门 ⇒ 云端手上还是 8 分钟前的快照 ⇒ 门开
     * 这个事实压根没进云端 ⇒ 漏检，只能开第二次门」。
     *
     * 修法**不动**「拿到可用帧就停」的逻辑（基线照旧、可用、零延迟）—— 只在发现这份基线
     * 已经超龄（说明车在睡）时补一发唤醒，为几分钟后那次解锁提前把车叫醒：
     * 唤醒→首采样的 11 s（实测）就摊在「人走到车门」这段路里，而不是摊在窗口头。
     *
     * 取 30 s = [FRAME_DOOR_MAX_AGE_SEC]，与「门值新鲜」同一把尺子：30 s 内的帧说明
     * 车端还在出数，没必要多打一发唤醒。
     */
    const val PREWARM_STALE_WAKE_SEC = 30L

    /**
     * 上电复核的兜底唤醒时点（命令后 ms，`docs/67` D7 / §4）。
     *
     * 复核**下发即开跑**（不等唤醒），这一发只在"前几秒全是空壳帧"时补一脚。
     * 上电是快变量（`code=0` 受理后车即开始动作），所以比落锁早 2 s。
     *
     * ⚠ **2026-12-08（5.1.9）起本值不再被复核使用**： A4 复核改成与开窗同一套周期制
     * （每轮换号 + **每轮一发唤醒**，`POLL_CYCLE_MIN_MS` 3 s），不再有"唯一一发兜底"这个形态。
     * 常数保留供回退与文档引用（`docs/91`）；确认无回退需求后可删。
     */
    const val WAKE_POWER_VERIFY_MS = 3_000L

    /** 落锁/下电复核的兜底唤醒时点（命令后 ms，`docs/67` U1）。慢变量，晚 2 s。 */
    const val WAKE_LOCK_VERIFY_MS = 5_000L

    /**
     * **门值超龄时允许「0→1 边沿」命中**（2026-12-05 10:15 实测后新增）。
     *
     * 背景：`time` 字段在车端休眠时**不随字段刷新**。10:12~10:16 实测 `time` 一直停在
     * 09:51:18，同一段时间里 `doorLockFL` 却从 2 变成了 1（解锁已执行）—— 说明记录在刷新，
     * 只是 `time` 不是"推送时刻"。按帧龄一律弃门值，就永远看不到 `leftFrontDoor` 的 0→1。
     *
     * 边沿本身就是**活证据**：冻结快照的字段不会自己变。所以规则改为
     * 「新鲜帧照旧采信（含首帧即开）；超龄帧只认 0→1 沿」，并要求同帧锁位不是"已锁"
     * （第三方口径：解锁后锁位仍是 2 ⇒ 云端没刷新，门值不可信）。
     *
     * 开关留在这里：置 false 即退回「超龄门值一律不采信」的旧口径。
     */
    const val DOOR_EDGE_ON_STALE = true

    // ---- 默认配置值 ----
    const val DEF_WINDOW_SECONDS = 60

    /**
     * 「轮询间隔」滑块的默认值（ms）。**语义已改（2026-12-08，5.1.10）**：
     *
     * 以前它 = tick 间隔（1 s），决定「多久读一次车况」；
     * 现在它 = **两轮之间的最小间隔**，直接驱动 [POLL_CYCLE_MIN_MS]（滑块 2.5 / 3.5 / 4.5 s）。
     *
     * 【为什么改】周期制（5.1.6）之后 tick 固定 1 s（轮内读节拍 = [RT_POLL_GAP_MS]），
     * 「多久催一发」是被 [POLL_CYCLE_MIN_MS] 卡住的 —— 滑块却仍去改 tick，
     * 于是它的唯一效果是「把 MIN 量化到不同的 tick 网格」（1 s → 3 s 一轮、2 s → 4 s 一轮），
     * 用户完全预期不了。改成直连之后，滑块值 = 实际轮间隔。
     *
     * 键名 `pollIntervalMs` **保持不变**（存量 prefs / config.txt / ExecConfig 都在用），
     * 只改语义与取值范围。
     */
    const val DEF_POLL_INTERVAL_MS = 2_500

    /**
     * 门值的最大可采信帧龄（秒）—— **固定常量**（2026-12-08，5.1.10）。
     *
     * 原来这是设置页的「数据龄上限」滑块（10~60 s）。滑块已删除（用户要求），
     * 取值保持滑块曾用的默认 30 s，行为不变。消费点两处：
     * `StatusPoller.onFrame`（门值超龄 ⇒ 不参与 Gate）与 `WindowManager`（锁值新鲜度）。
     *
     * 【为什么不跟着「门值有效期」再配】实测门只开十几秒（`docs/86`），
     * 30 s 已经比车端快照间隔（3~4 s）宽一个量级；再放宽只会把「门其实早就关了」
     * 的旧帧当现状用（G-5 的本意正好相反）。
     */
    const val FRAME_DOOR_MAX_AGE_SEC = 30

    /** @deprecated 2026-12-08（5.1.10）「数据龄上限」滑块删除，改用 [FRAME_DOOR_MAX_AGE_SEC]。 */
    @Deprecated("改用 FRAME_DOOR_MAX_AGE_SEC")
    const val DEF_DATA_AGE_LIMIT_SEC = FRAME_DOOR_MAX_AGE_SEC
    const val DEF_DOOR_OPEN_VALUE = 1
    const val DEF_CONNECT_TIMEOUT_MS = 5000
    const val DEF_READ_TIMEOUT_MS = 8000
    /** 复核初延迟（B 优化：3000 → 1500；车实际 SEND 后 1~2 s 已上电） */
    const val DEF_VERIFY_DELAY_MS = 1500
    const val DEF_VERIFY_RETRY = 3

    /** 复核总上限（`15` §4.1 设计值 12 s；保留给 M1 未来使用）。 */
    const val DEF_VERIFY_TIMEOUT_MS = 12000

    /**
     * M2 复核总上限 20 s（实测修正）。
     *
     * `getStatusNow` 在 `leftFrontDoor` 缺失时走 `rtRequest` + 固定 sleep + `rtResult`
     * 两步（WatchRequest.kt:260-268），单次实际 2.5-3 s。按 12 s 上限 + 3 s 延时起查 +
     * 3 s 间隔，跑不完 3 次（实际只查 1-2 次），故 M2 单独放宽到 20 s。
     */
    /**
     * M2 复核窗口（2026-11-09 09:00 实测修正 20 s → 60 s）。
     *
     * 09:00 那次：指令 `code=0` 受理、车最终确实上电，但 20 s 内 `powerGear`
     * 连续 9 次采样都是 1（`age=0s`，数据新鲜）→ 车端执行远慢于 20 s，
     * 窗口太短导致误报 `VERIFY_PENDING`。拉长到 60 s 以测出真实「下发→上电」耗时。
     */
    const val DEF_VERIFY_TIMEOUT_MS_M2 = 60000

    // ---- BLE 默认值（`docs/46` §7）----
    /** 亮屏进入阈值：约 2 m 内（实测 2~3 m 为 -60~-70）。 */
    const val DEF_BLE_SCREEN_THRESHOLD = -62
    /** 口袋进入阈值：按口袋遮挡约 10 dB 衰减估。 */
    const val DEF_BLE_POCKET_THRESHOLD = -72
    /** 退出阈值 = 进入阈值 - 10。**不进桥、不上屏**，只由进阈值推导（防配成"退出比进入严"）。
     *  3.4.10 由 13 改 10（用户拍板）：13 dB 在走动距离几乎到不了，"确认离开"通道形同虚设
     *  （docs/47 §4.5 缺口 A 的根源之一）；10 dB 让走远时更容易拿到离开证据。
     *
     *  ⚠️ 4.2.0（docs/49）保留了这个出口，代价已经写进 `BleHitDetector` 头部注释：
     *  人体遮挡能把车内 RSSI 压到 -84（比 exit 低 12 dB），所以"口袋抖动两帧"仍可能凑出
     *  "跌破 exit"（4.7.2 起单帧即算）⇒ 复位 ⇒ 下一帧再命中的误解锁。兜底只剩 `BLE_MIN_INTERVAL_MS`
     *  与 4.6.0 起的车速校验。**改这个值等于直接改误解锁概率，别随手动。** */
    const val BLE_EXIT_DELTA_DB = 10
    /** 离开触发阈值 A（广播口径）= 落锁阈值 + 10 dB（6.3.10 固定，不再有滑块/配置键）。 */
    const val BLE_LEAVE_A_OFFSET_DB = 10
    // 4.8.0：随「双帧」一起删除 `BLE_WINDOW_MS` / `BLE_MIN_HITS`（单帧不需要窗口累计）。
    /** 两次触发最小间隔：挡"刚解完走到后备箱又解一次"。 */
    const val BLE_MIN_INTERVAL_MS = 30000L

    /**
     * 解锁后的**安静期**（6.1.27）：命中后 30 s 内，广播 RSSI 跌破 exit 不作为离开证据
     * （不退 IDLE、不触发落锁），断帧 30 s 仍照常复位。防"刚解锁掏兜/转身一帧 -91"误锁。
     */
    const val BLE_UNLOCK_QUIET_MS = 30_000L

    /**
     * 云端落锁后的**离开确认建连抑制窗口**（6.3.5，docs/130）。
     *
     * 云端兜底落锁受理 / 复核确认已锁后，这段时间内 `BleFlow.onLeaving` 直接跳过
     * 本地 LEAVE_CHECK 建连（避免车已锁、人继续走远时还白连一条链去握手）。
     * 窗口从「受理」或「复核成功」最后一次正向事件起算；复核失败或重新解锁立即解除。
     */
    const val BLE_CLOUD_LOCK_SUPPRESS_MS = 60_000L

    /**
     * 单次"不唤醒基线"（6.1.27）的等待上限：轮询云端车况帧，读到有效帧（time>0 且
     * 门/锁/电/速非空）即停；超时按未知。用户口径"阻塞几秒不是问题"。
     */
    const val BLE_BASELINE_FETCH_TIMEOUT_MS = 5_000L

    /**
     * 「落锁下电」打开时，车机蓝牙仍连接 ⇒ 先观察多久再拍板（`docs/79 §3.3`）。
     *
     * 【为什么是 30 s（用户拍板 2026-12-27，6.4.10/6.4.11）】实车日志（12-27 15:14）显示人已下车走远，
     * 但车机经典蓝牙 HFP 在 5 s 内仍显示 connected → 原 5 s 窗直接放弃且不重试，整次漏锁/漏下电。
     * 放宽到 30 s 给经典蓝牙断链留出时间；窗内每 1 s 轮询一次车机蓝牙状态与强帧。
     * 【只延迟不放弃（6.4.11 方案 B）】30 s 到点仍连接 ⇒ 不再放弃，照常按车况判并落锁/下电；
     * 窗内唯一的中止条件只剩 `rssi ≥ enter` 的强帧（人回到车边）。
     */
    const val BLE_CARBT_WINDOW_MS = 30_000L

    /** 车况在窗口后最多等到这里（= 唤醒上限；6.1.27 起改为窗内不取、BT 断开后再取单次基线 ≤5 s）。 */
    // 复用 WAKE_AWAIT_MS = 12_000L，不另设常量


    /**
     * 离车落锁的"断帧"门槛（4.7.4，docs/50）。
     *
     * **18 s**。
     *
     * 取值历史：
     *   · 4.3.0 取 16 s（= 11-30 那批 818 样本的最大值）
     *   · 4.3.1 改为 20 s：12-01 早通勤（304 帧）中位 6 s / P90 8 s / 最大 12 s，
     *     16 s 只剩 4 s 余量 —— 抖动到 17 s 就会"人在车里被锁"
     *   · 4.7.3 下调为 15 s：追求更快的离车响应
     *   · **4.7.4 回调到 18 s**：12-01 晚通勤（430 个间隔）实测 **最大 18 s**
     *     （19:19:38→19:19:56），15 s 余量只剩 0~2 s，已贴边；18 s 正好等于实测上限，
     *     既比 20 s 快 2 s，又留住了这一档真实抖动。
     *
     * 注意：`BLE_FRAME` 日志有 5 s 限流（`BleEnv.FRAME_LOG_GAP_MS`），日志里的间隔
     * 对应的真实间隔在 [gap-5s, gap]，判余量时别只盯日志数字。
     *
     * 与状态机的 `GAP_RESET_MS`（30 s）**故意不同**：状态机误复位会误解锁（必须保守），
     * 落锁误触发只是多锁一次（还能再解）。
     *
     * 【2026-12-13 回调到 20 s（`docs/110` §5.2）】这一条现在统计的是"**任何**信号"
     * （广播帧 + 连接态 RSSI，见 `BleHitDetector.onSignal`）。连接态 500 ms 一喂，
     * 所以链路活着时它根本不会到点；真正到点只有两种情形：人走远断开，或车机停播后断开。
     * 那时剩下的唯一信号是广播，而息屏 low-power 扫描下广播间隔可能被拉到 2~5 s ——
     * 20 s 只有 4~10 次机会，**不要再往下调**。
     */
    const val BLE_LOCK_GAP_MS = 20_000L

    // ---- 预热建连 / 连接态判据（`docs/110`，2026-12-13）----

    /**
     * 预热态（WARMING）与离开确认态（LEAVE_CHECK）共用的**连接窗口**：
     * 建连后这么久还没达到目的就主动断开、进入冷却（`docs/110` §2 / §8）。
     */
    const val BLE_WARM_WINDOW_MS = 60_000L

    /**
     * 6.3.7：预热握手失败后的 **LINK_ONLY 保持连接时长**（用户拍板 1 分钟）。
     *
     * 解锁统一走云端后，预热握手只服务于状态帧（门位/电源）；握手失败不必重试/断链/冷却，
     * 保持 GATT 仅取连接态 RSSI 用于接近判定。到点断链，并进入「预热抑制」直到广播
     * rssi ≥ enter 或 [BLE_WARM_SUPPRESS_FRAME_GAP_MS] 无帧。
     * 期间若云端解锁受理进入 M1 门窗口 / M2 上电复核，截止顺延到窗口/复核结束。
     */
    const val BLE_WARM_LINK_ONLY_MS = 60_000L

    /**
     * 6.3.7：LINK_ONLY 超时断链后解除「预热抑制」的断帧条件（用户拍板 20 s）：
     * 连续这么久收不到广播帧 ⇒ 视为车/人已远离，下一帧恢复认车即预热。
     */
    const val BLE_WARM_SUPPRESS_FRAME_GAP_MS = 20_000L

    /** 连接态判离开的趋势帧数（`docs/110` §5.1）。低于 B 不够，还要看"在走远"。 */
    const val BLE_LEAVE_FRAMES = 3

    /**
     * 连接态 RSSI 环形缓冲容量（6.1.22）：500 ms 一帧 × 10 帧 ≈ **5 s**。
     * 趋势判据要从缓冲里抽一组「3 帧、首末跨度 ≥2 s」—— 原来只留 [BLE_LEAVE_FRAMES] 条
     * （3 帧 ≈ 1 s），跨度 ≥2 s 在结构上永远凑不出来（12-16 07:47 实测离开确认窗口整整
     * 60 s 一次判定都没成立）。缓冲与趋势帧数因此解耦。
     */
    const val BLE_LEAVE_RING_SIZE = 10

    /** 趋势首末帧必须跨过的**最小跨度**：防止同一连接事件连读几次凑满。 */
    const val BLE_LEAVE_MIN_SPAN_MS = 2_000L

    /**
     * 判"在走远"的逐帧回弹容差（dB）。3 帧满足 `r1 > r2 > r3`，允许单帧 1 dB 回弹抗噪声。
     * 【为什么必须要趋势】低于阈值只说明"现在信号弱"，人坐在车里关门、身体遮挡也能掉到 B 以下，
     * 但那种情形信号是**稳定**的；真走开时 RSSI 是单调下降的。
     */
    const val BLE_LEAVE_TREND_TOLERANCE_DB = 1

    /** 落锁后多久再发下电指令（4.3.1）。两条云端指令挨着发容易撞冲突/限频，隔开 1.5 s。 */
    const val BLE_LOCK_POWER_OFF_DELAY_MS = 1_500L

    /**
     * 落锁链里**下电指令发出后到关窗**的间隔（6.1.12，用户口径"下电指令发出 1s 后接关窗"）。
     * 云端 CLOSEWINDOW 要求车辆已熄火（qinl 3.15.113 的 283 实证），1s 让下电先落地。
     */
    const val BLE_WINDOW_CLOSE_DELAY_MS = 1_000L

    // ---- 落锁后的车况复核（4.3.3 起步，4.8.1 拆成两个预算）----
    //
    // 【为什么要拆】门锁和"下电"的变化速度完全不同：
    //   · `doorLockFL` 是快变量：车端收到 LOCKDOOR 后 1~2 s 内回写，实测第 1 次查询就过；
    //   · 下电是**慢变量**：18:08 那次 CLOSEAIR 后 4.2 s 复核通过，18:45 那次 4 s 窗口内
    //     一直是 `powerGear=3`（直到 19:11 才看到 1）。两者共用一个 4.5 s 窗口时，
    //     慢的那个必然经常判不出来。
    //
    // 【4.8.1 的两个前提】① 复核已经挪到独立线程（`BleLocalExec.VERIFY`），不再占着
    // 下发线程和 `IN_FLIGHT` —— 否则窗口一拉长，人走回来那次解锁就会被静默丢掉；
    // ② 因此这里可以按"判据"给预算，而不是按"次数"。

    /**
     * 门锁判据的预算：**12 s**（2026-12-05 用户拍板：与下电同档）。
     *
     * 4.8.1 起原是 6 s（"车端 1~2 s 回写，超过 6 s 基本就是没锁上"），但 12-04/05 的
     * 复核日志里出现过"6 s 内没等到回写、判未确认，实际车已锁上"——B 通道取帧本身
     * 有 1~2 s 延迟，加上夜间车端睡眠，6 s 只剩 1~2 次有效查询。复核只写日志、
     * 不阻塞任何流程（VERIFY 线程），拉长没有代价，故与下电统一为 12 s。
     */
    const val BLE_VERIFY_LOCK_BUDGET_MS = 12_000L

    /**
     * 下电判据的预算：**12 s**。
     *
     * 12 不是拍出来的：`CLOSEAIR` 的下电延迟实测见过 >4 s（18:45 那次），而车端进入
     * 深度睡眠时更慢（docs/52 P2）。复核只写日志、不阻塞任何流程，所以给宽一点没有代价；
     * 再往长（>15 s）没有证据支撑，先不猜。
     */
    const val BLE_VERIFY_POWER_BUDGET_MS = 12_000L

    /** 两次复核查询的间隔（4.8.1：1.5 s → 2 s）。下电是分钟级的慢变量，查太勤只是白耗流量。 */
    const val BLE_VERIFY_INTERVAL_MS = 2_000L

    /** 全系比亚迪共用的 128-bit Service UUID（`42 59 44 20 41 55 54 4F` = "BYD AUTO"）—— filter 只认这个。 */
    const val BLE_BYD_SERVICE_UUID = "42594420-4155-544f-e0a9-e50e24dcca9e"


    // ---- 作用域宿主（唯一，`15` C-2）----
    const val HOST_PACKAGE = "com.byd.aeri.caranywhere"
    /** watch 通道 commandType（探针/车控 App【实测】；宿主 Hook 捕获用）。 */
    const val CMD_UNLOCK = "OPENDOOR"
    /**
     * 上锁（4.3.0，docs/50）。watch 通道的 `commandType` 真值：
     * · 车控 App `WatchCloud.CMD_TYPE`：`lock → LOCKDOOR`
     * · 官方 App `ControlConstant.CONTROL_COMMAND_TYPE_DOOR_LOCK = LOCKDOOR`
     * · 官方 App 云控阳性对照 `LOCKDOOR/1002` 全链成功（docs/00 §230）
     *
     * ⚠️ `1002` 是**云控通道**的 functionNum，本工程的 watch 通道**没有**该字段，
     * 不要把数字抄进报文（`WatchApiClient.remoteControl` 只有 10 个字段）。
     */
    const val CMD_LOCK = "LOCKDOOR"
    /**
     * 关空调 / 下电（4.3.0，docs/50）。
     *
     * 【语义已由实车确认（4.8.0 更正）】早前认为它"只是能拿到的最好近似、不等于下电"，
     * 但 2026-12-01 两次实测（18:45 / 19:57）都显示：上电驻车态下发 `CLOSEAIR` 之后
     * 车况 `powerGear` 从 3 掉到 1、仪表断电 —— **它就是会让车下电**。
     * 因此 UI 与日志统一叫「落锁下电」，小字注明"通过关闭空调指令实现下电"。
     *
     * 仍要留意的只有一处：官方 App 的「一键熄火」是 `CLOSEAIR` + 云控 `functionNum=1009`，
     * watch 通道没有 functionNum，`WatchCloud.CMD_TYPE` 里 `off` 与 `ac_off` 同值，
     * 能发的只有这一条；车控 App 的**回执文案**也只写「已确认空调」——引用原文时别改写。
     */
    const val CMD_CLOSE_AIR = "CLOSEAIR"
    const val CMD_ENGINE_START = "RUNENGINENODRIVE"

    /**
     * 云端**关窗**（6.1.12）：qinl `WatchCloud.CMD_TYPE` 的 `"windows" to "CLOSEWINDOW"`。
     * 参数用全 0 AC 表（qinl 里 CLOSEWINDOW 走 ZERO_PARAMS 分支）。
     * ⚠ qinl 3.15.113 实测：车未熄火时返回 code=283「请在车辆熄火状态下使用」——
     * 我们固定在**下电指令发出 1 s 后**才发它，正好满足前置。
     */
    const val CMD_CLOSE_WINDOW = "CLOSEWINDOW"
}
