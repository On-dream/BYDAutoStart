package com.bydhooker.autostart.model

/** 触发事件（`15` §3.2 ② TriggerSource 产出；B3：指令即起点，不等回执）。 */
data class UnlockEvent(
    val source: String,
    val ts: Long,
)

/** 车况帧（`15` §4.1 ④；105 字段中本模块只消费以下字段）。 */
data class StatusFrame(
    val timeSec: Long,          // 服务端数据时间戳（epoch 秒）
    val leftFrontDoor: Int?,    // 云端口：0=关 / 1=开（rt-result-1 实测 0=关）/ 其他=未知
    val powerGear: Int?,        // 3=已上电（【实测】）；0/1 语义【不知道】
    val requestSerial: String?, // 掩码后落日志
    val doorLockFL: Int? = null, // 左前门锁 2=已锁（rt-result-1 实测；诊断显示用）
    val vehicleState: Int? = null, // 车辆状态（rt-result-1 实测字段名）
    /**
     * 车速（km/h），4.6.0 起用于"静止才下发指令"的闸门。
     *
     * 来源：rt-result 105 字段里的顶层 `speed`（`E-V3-完整链路.md:169/219` 实测，
     * 静止时为 0；车控 App `CarStateGate` 也用这个字段 + 2 km/h 阈值）。
     * `null` = 这一帧没有该字段（如 `getStatusNow` 的 66 字段座舱帧）。
     *
     * ⚠️ 它是**快变量**：判定时必须连同时刻一起看数据龄（见 `BleStatusCache`）。
     */
    val speedKmh: Double? = null,
    /**
     * 车机连接态（rtResult 顶层 `connectState`）：**-1 = TBOX 离线**。
     *
     * 离线时云端那份 `leftFrontDoor/doorLock` 是**最后一次上报的冻结快照**，不是现状。
     * 第三方 3.26.95 的工单就是栽在这上面（connectState 连续 -1，云端仍报"2 扇开着"，
     * 把自己锁车拦了 30 s × 15 轮）。我们靠帧龄已经能挡住绝大部分，这个字段用来**如实说明**
     * 日志里的"老帧"到底是车沉默还是自己取帧有问题。`null` = 该车型/该报文没上报。
     */
    val connectState: Int? = null,
    /** 在线态（`onlineStatus` 1=在线/-1=未在线；`onlineState` 1=在线/2=离线）。仅日志与诊断用。 */
    val onlineState: Int? = null,
)

/** 凭据快照（`15` §6.1；宿主内解密后的形态，永不出宿主进程）。 */
data class Credential(
    val watchImei: String,
    val signToken: String,
    val encryToken: String,
    val passWord: String,
    val vin: String,
    val identifier: String,
    val identifierType: String,
    val vehicleBrand: String,
    val appChannel: String,
    val autoType: String?,
    val tboxVersion: String?,
    val acquireTokenTimestamp: Long,
)

/** token 有效性（`18` §6.2；三态，UNKNOWN = 桥/宿主未就绪）。 */
enum class TokenState { NONE, AUTHORIZED, EXPIRING, UNKNOWN }

/** 白盒组件状态。 */
enum class WhiteboxState { OK, FAILED, UNKNOWN }

/** 事件日志条目（`15` §6.3；敏感字段由 EventLog 写入前统一掩码）。 */
data class LogEntry(
    val ts: Long,
    val level: String,   // INFO / DEBUG / WARN / ERROR
    val event: String,   // UNLOCK / WINDOW_OPEN / ...（英文事件名，18 §12.6）
    val summary: String, // 中文摘要（去代号化，18 §12.2）
)
