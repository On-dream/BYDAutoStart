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

    /** 夜间可用：22:00–06:00 息屏继续扫描。默认 false（耗电）。 */
    const val KEY_BLE_NIGHT = "bleNight"

    /** 亮屏进入阈值（dBm，负数越大越宽松）。默认 [DEF_BLE_SCREEN_THRESHOLD]。 */
    const val KEY_BLE_SCREEN_THRESHOLD = "bleScreenThreshold"

    /** 口袋进入阈值。默认 [DEF_BLE_POCKET_THRESHOLD]。 */
    const val KEY_BLE_POCKET_THRESHOLD = "blePocketThreshold"

    /** 目标车 BLE MAC（大写冒号，如 `CC:F2:15:BE:FB:CC`）。空 = 未学习，不判定。 */
    const val KEY_BLE_MAC = "bleMac"

    /** 目标车显示名（如 `BYD BLE3`）。**仅 UI**。 */
    const val KEY_BLE_NAME = "bleName"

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
        KEY_DATA_AGE_LIMIT_SEC, KEY_DOOR_OPEN_VALUE, KEY_CONNECT_TIMEOUT_MS,
        KEY_READ_TIMEOUT_MS, KEY_VERIFY_DELAY_MS, KEY_VERIFY_RETRY,
        KEY_CRED_WATCH_IMEI, KEY_CRED_SIGN_TOKEN, KEY_CRED_ENCRY_TOKEN,
        KEY_CRED_PASSWORD, KEY_CRED_VIN, KEY_CRED_IDENTIFIER,
        KEY_CRED_IDENTIFIER_TYPE, KEY_CRED_VEHICLE_BRAND, KEY_CRED_APP_CHANNEL,
        KEY_CRED_APP_VERSION, KEY_CRED_AUTO_TYPE, KEY_CRED_AUTO_PLATE,
        KEY_CRED_TBOX_VERSION, KEY_CRED_ACQUIRE_TS, KEY_CRED_PRESENT,
        // NFC（`docs/30` §3.1）：架构 C 下只剩「选项 + 选中卡」，事件键已删
        KEY_NFC_ENABLED, KEY_NFC_MODE, KEY_NFC_SELECTED_AID, KEY_NFC_SELECTED_CID,
        KEY_NFC_SELECTED_NAME,
        // BLE（`docs/46` §7）
        KEY_BLE_ENABLED, KEY_BLE_AUTO_POWER, KEY_BLE_POWER_MODE,
        KEY_BLE_BOOST, KEY_BLE_CFG_REV,
        KEY_BLE_POCKET, KEY_BLE_NIGHT, KEY_BLE_SCREEN_THRESHOLD, KEY_BLE_POCKET_THRESHOLD,
        KEY_BLE_LOCK_CUSTOM, KEY_BLE_LOCK_THRESHOLD,
        KEY_BLE_MAC, KEY_BLE_NAME,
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

    /** M2（解锁上电）内部新鲜度固定常量（用户 10:50 拍板 B：不读 dataAgeLimitSec）。 */
    const val M2_STATUS_MAX_AGE_SEC = 30

    // ---- 默认配置值 ----
    const val DEF_WINDOW_SECONDS = 60
    const val DEF_POLL_INTERVAL_MS = 1000
    const val DEF_DATA_AGE_LIMIT_SEC = 30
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
    // 4.8.0：随「双帧」一起删除 `BLE_WINDOW_MS` / `BLE_MIN_HITS`（单帧不需要窗口累计）。
    /** 两次触发最小间隔：挡"刚解完走到后备箱又解一次"。 */
    const val BLE_MIN_INTERVAL_MS = 30000L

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
     */
    const val BLE_LOCK_GAP_MS = 18_000L

    /** 落锁后多久再发下电指令（4.3.1）。两条云端指令挨着发容易撞冲突/限频，隔开 1.5 s。 */
    const val BLE_LOCK_POWER_OFF_DELAY_MS = 1_500L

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

    /** 门锁判据的预算：3 次就能判断（车端 1~2 s 回写，超过 6 s 基本就是没锁上）。 */
    const val BLE_VERIFY_LOCK_BUDGET_MS = 6_000L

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
}
