package com.bydhooker.autostart.ble

import com.bydhooker.autostart.ble.BleFrameCodec.Frame
import java.util.Locale

/**
 * 本地车况状态库：解析 `0x23 / 0x28 / 0x32 / 0x36 / 0x27`，**只信本地帧**。
 *
 * 设计要点（每一条都对应一个踩过的坑）：
 *
 * 1. **字段级新鲜度，不是整帧新鲜度。** 五类帧到达节奏完全不同：`0x28` 2 Hz 周期推；
 *    `0x23` 是事件帧（本车只在动作时推，可能半小时没有）；`0x32` 1~2 Hz；`0x36` 变化才推。
 *    用"最后一帧时刻"当整体新鲜度 ⇒ 拿一条 30 分钟前的 `0x23` 判档位。qinl 踩过（docs/104）。
 * 2. **`0x36` 是位域打包，绝不按 `0x28` 的 NT 布局解。** 错位会得到 0~255 随机跳的值，
 *    撞上"按下值"只是时间问题 ⇒ 曾导致"锁车后自己又解锁"（docs/82 §3.2）。
 * 3. **语义全部来自 [BleCalibration]，代码里不写死。** 锁位原始值本身两份资料说法相反，
 *    未标定时 [BleCalibration.lockedOf] 返回 null，本库就报"不知道"，不报"没锁"。
 * 4. **三源合并的上电判定用"任一为 ON 即 ON"。** 方向是保守的：宁可判"已上电"而不解锁，
 *    也不要在真上电时误判熄火去发上电帧。
 *
 * 线程约束：`onFrame` 只在会话线程调用；[snapshot] 可被 UI 线程读（内部持不可变快照引用）。
 */
class BleStatusStore(
    calib: BleCalibration = BleCalibration.DEFAULT,
) {

    /** 上电判定的多源合并窗口（qinl 口径 15 s）。 */
    var powerMaxAgeMs: Long = 15_000L

    /** 档位交叉校验窗口。 */
    var gearMaxAgeMs: Long = 15_000L

    @Volatile
    var calib: BleCalibration = calib
        set(value) {
            field = value
            rebuild(nowHint)
        }

    // ───────────── 各源最新值 ─────────────

    private class Src(var v: Int = -1, var at: Long = 0L) {
        fun set(value: Int, t: Long) { v = value; at = t }
        val valid: Boolean get() = at > 0L && v >= 0
        fun fresh(now: Long, maxAge: Long): Boolean = valid && now - at <= maxAge
    }

    private val p23 = Src()      // 0x23 p[1] 电源挡位
    private val p28 = Src()      // 0x28 p[1] 电源挡位
    private val p32 = Src()      // 0x32 p[4]&7
    private val p36 = Src()      // 0x36 p[1]&7
    private val s36 = Src()      // 0x36 p[1]>>3 &3 显式启动态
    private val ne = Src()       // 新能源启动态（0x23/0x28 的 p[2]）
    private val oil = Src()      // 燃油启动态（0x23/0x28 的 p[3]）

    private val lock32 = Src()   // 0x32 p[2]
    private val gear36 = Src()   // 0x36 p[2]&0x0F
    private val gear32 = Src()   // 0x32 p[10]
    private val gear28 = Src()   // 0x28 p[11]（默认只交叉校验）
    private val doors23 = Src()
    private val doors28 = Src()
    private val win32 = Src()
    private val small23 = Src()  // 0x23 p[7]（微动位，本方案不做判定，仅供探针）
    private val small28 = Src()  // 0x28 p[14]

    private val counts = HashMap<Int, Int>()
    private val lastHex = HashMap<Int, String>()
    private val lastAt = HashMap<Int, Long>()
    private var nowHint = 0L

    /** 上一次已发出的"变化"值，用于去重（事件只在翻转时发一次）。 */
    private var lastDoorOpen: Boolean? = null
    private var lastLocked: Boolean? = null
    private var lastGear: Gear = Gear.UNKNOWN
    private var lastPower: Tri = Tri.UNKNOWN

    @Volatile
    private var snap: Snapshot = Snapshot.EMPTY

    // ───────────── 入帧 ─────────────

    /**
     * 喂一帧车机上行数据，返回**本帧引起的变化事件**（没有变化就是空表）。
     *
     * 不认识的帧类型直接返回空表，只记计数 —— 不要把"未知类型"当错误，
     * 车型差异下本来就会出现没见过的帧（`0x27`/`0x37` 就属于这一类）。
     */
    fun onFrame(frame: Frame, now: Long): List<Event> {
        val type = frame.type
        val pl = frame.payload16          // 与 qinl 的 payload 口径一致：pl[0] = 类型
        nowHint = now

        counts[type] = (counts[type] ?: 0) + 1
        lastHex[type] = BleCrypto.bytesToHex(pl)
        lastAt[type] = now

        val events = ArrayList<Event>(2)
        when (type) {
            BleFrameCodec.Type.STATE_MAIN -> parse23(pl, now, events)
            BleFrameCodec.Type.STATE_AUX -> parse28(pl, now, events)
            BleFrameCodec.Type.LOCK -> parse32(pl, now, events)
            BleFrameCodec.Type.BODY_V3 -> parse36(pl, now, events)
            BleFrameCodec.Type.BODY_27 -> Unit   // 0x27 布局未知，只留原始 hex（探针用）
            else -> return events
        }
        rebuild(now)
        return events
    }

    /** 0x23 主状态（事件帧）。布局见 docs/84 §8，raw 偏移 = pl 下标。 */
    private fun parse23(pl: ByteArray, now: Long, out: MutableList<Event>) {
        if (pl.size < 8) return
        p23.set(u8(pl, 1), now)                 // 电源挡位【二手】1=OFF 3=上电
        ne.set(u8(pl, 2), now)                  // 新能源启动态
        oil.set(u8(pl, 3), now)                 // 燃油启动态
        val doors = u8(pl, 4)
        doors23.set(doors, now)
        small23.set(u8(pl, 7), now)             // 微动位【二手】仅记录
        emitDoor(doors, now, out)
        emitPower(now, out)
        // 注：0x23 的 p[1] 是**电源挡位**，不是 P/R/N/D 档位 —— 别拿它当 gear 用。
    }

    /** 0x28 辅助状态 A（2 Hz 周期帧）。一字段一字节的 NT 布局。【二手】 */
    private fun parse28(pl: ByteArray, now: Long, out: MutableList<Event>) {
        if (pl.size < 5) return
        p28.set(u8(pl, 1), now)
        ne.set(u8(pl, 2), now)
        oil.set(u8(pl, 3), now)
        val doors = u8(pl, 4)
        doors28.set(doors, now)
        if (pl.size > 11) gear28.set(u8(pl, 11) and 0xFF, now)
        if (pl.size > 14) small28.set(u8(pl, 14), now)   // 微动位【二手】
        emitDoor(doors, now, out)
        emitPower(now, out)
        if (calib.auxGearTrusted) emitGear(now, out)
    }

    /** 0x32 车况帧 B：锁位 / 车窗。布局【二手】+ 锁位取值【存疑】。 */
    private fun parse32(pl: ByteArray, now: Long, out: MutableList<Event>) {
        if (pl.size > 2) {
            val raw = u8(pl, 2)
            lock32.set(raw, now)
            val locked = calib.lockedOf(raw)
            if (locked != null && locked != lastLocked) {
                lastLocked = locked
                out.add(Event.Lock(raw = raw, locked = locked, at = now))
            }
        }
        if (pl.size > 3) win32.set(u8(pl, 3), now)
        if (pl.size > 4) p32.set(u8(pl, 4) and 0x07, now)
        if (pl.size > 10) gear32.set(u8(pl, 10), now)
        emitPower(now, out)
        emitGear(now, out)
    }

    /** 0x36 车身状态 V3：**位域打包**，位宽见 docs/84 §8 + qinl `decode36`。 */
    private fun parse36(pl: ByteArray, now: Long, out: MutableList<Event>) {
        if (pl.size < 3) return
        val b1 = u8(pl, 1)
        p36.set(b1 and 0x07, now)               // 电源挡位（0=OFF 1=ACC 2=ON 3=START）
        s36.set((b1 shr 3) and 0x03, now)       // 显式启动态（0=初始化 1=OFF 2=ON 3=禁用）
        val b2 = u8(pl, 2)
        gear36.set(b2 and 0x0F, now)            // 档位态 1=P 2=R 3=N 4=D
        emitPower(now, out)
        emitGear(now, out)
    }

    // ───────────── 事件 ─────────────

    private fun emitDoor(raw: Int, now: Long, out: MutableList<Event>) {
        val open = calib.driverDoorOpenOf(raw) ?: return
        if (open != lastDoorOpen) {
            lastDoorOpen = open
            out.add(Event.Doors(raw = raw, driverOpen = open, at = now))
        }
    }

    private fun emitGear(now: Long, out: MutableList<Event>) {
        val g = mergedGear(now) ?: return
        if (g != lastGear) {
            lastGear = g
            out.add(Event.GearChanged(gear = g, raw = primaryGearRaw(now), at = now))
        }
    }

    private fun emitPower(now: Long, out: MutableList<Event>) {
        val p = mergedPower(now)
        if (p != Tri.UNKNOWN && p != lastPower) {
            lastPower = p
            out.add(Event.Power(on = p == Tri.ON, why = powerWhy(now), at = now))
        }
    }

    // ───────────── 合并口径 ─────────────

    /**
     * 三源（实为七源）合并上电判定。**任一源判 ON 即 ON**；没有 ON 但有 OFF 才判 OFF；
     * 全部读不到 → UNKNOWN（调用方必须按"不知道"处理，见 docs/109 §5 的"读不到时放行"口径）。
     */
    fun mergedPower(now: Long): Tri {
        var on = false
        var off = false
        val maxAge = powerMaxAgeMs
        if (p23.fresh(now, maxAge)) when (calib.powerOf(p23.v)) {
            Tri.ON -> on = true; Tri.OFF -> off = true; Tri.UNKNOWN -> Unit
        }
        if (p28.fresh(now, maxAge)) when (calib.powerOf(p28.v)) {
            Tri.ON -> on = true; Tri.OFF -> off = true; Tri.UNKNOWN -> Unit
        }
        if (p32.fresh(now, maxAge)) when (calib.powerOf(p32.v)) {
            Tri.ON -> on = true; Tri.OFF -> off = true; Tri.UNKNOWN -> Unit
        }
        if (p36.fresh(now, maxAge)) when (calib.powerOf(p36.v)) {
            Tri.ON -> on = true; Tri.OFF -> off = true; Tri.UNKNOWN -> Unit
        }
        if (s36.fresh(now, maxAge)) when (calib.start36Of(s36.v)) {
            Tri.ON -> on = true; Tri.OFF -> off = true; Tri.UNKNOWN -> Unit
        }
        if (ne.fresh(now, maxAge)) when (calib.startNeOf(ne.v)) {
            Tri.ON -> on = true; Tri.OFF -> off = true; Tri.UNKNOWN -> Unit
        }
        if (oil.fresh(now, maxAge)) when (calib.startOilOf(oil.v)) {
            Tri.ON -> on = true; Tri.OFF -> off = true; Tri.UNKNOWN -> Unit
        }
        return when {
            on -> Tri.ON
            off -> Tri.OFF
            else -> Tri.UNKNOWN
        }
    }

    /** 合并判定的文字依据（写日志/探针用，别在 UI 上显示给用户）。 */
    fun powerWhy(now: Long): String {
        val maxAge = powerMaxAgeMs
        val sb = StringBuilder()
        fun add(name: String, src: Src, tri: Tri) {
            if (!src.fresh(now, maxAge) || tri == Tri.UNKNOWN) return
            if (sb.isNotEmpty()) sb.append(" + ")
            sb.append(name).append('=').append(src.v).append(if (tri == Tri.ON) "(上电)" else "(熄火)")
        }
        add("0x23", p23, calib.powerOf(p23.v))
        add("0x28", p28, calib.powerOf(p28.v))
        add("0x32", p32, calib.powerOf(p32.v))
        add("0x36", p36, calib.powerOf(p36.v))
        add("0x36启动", s36, calib.start36Of(s36.v))
        add("0x23新能源", ne, calib.startNeOf(ne.v))
        add("0x23燃油", oil, calib.startOilOf(oil.v))
        if (sb.isEmpty()) return "十五秒内没有任何状态帧"
        return sb.toString()
    }

    /**
     * 档位合并：`0x36` 优先（位域权威），其次 `0x32`，`0x28` 仅在标定允许时参与。
     * 都读不到 → null（**不要**返回 P：把"不知道档位"当成 P 正好是落锁误发的前提）。
     */
    fun mergedGear(now: Long): Gear? {
        val maxAge = gearMaxAgeMs
        if (gear36.fresh(now, maxAge)) {
            val g = calib.gearOf(gear36.v)
            if (g != Gear.UNKNOWN) return g
        }
        if (gear32.fresh(now, maxAge)) {
            val g = calib.gearOf(gear32.v)
            if (g != Gear.UNKNOWN) return g
        }
        if (calib.auxGearTrusted && gear28.fresh(now, maxAge)) {
            val g = calib.gearOf(gear28.v)
            if (g != Gear.UNKNOWN) return g
        }
        return null
    }

    private fun primaryGearRaw(now: Long): Int = when {
        gear36.fresh(now, gearMaxAgeMs) -> gear36.v
        gear32.fresh(now, gearMaxAgeMs) -> gear32.v
        gear28.fresh(now, gearMaxAgeMs) -> gear28.v
        else -> -1
    }

    /**
     * 档位交叉校验：`0x36` 与 `0x32` 都新鲜但映射不同 ⇒ 返回冲突描述。
     *
     * 为什么值得单列：这两个字节是同一个"档位态"的两处副本（(docs/84) 记两个包都吻合），
     * 一旦不一致，说明要么位偏移错、要么标定表错。**冲突时不该继续用档位做保护判断**。
     */
    fun gearConflict(now: Long): String? {
        val maxAge = gearMaxAgeMs
        if (!gear36.fresh(now, maxAge) || !gear32.fresh(now, maxAge)) return null
        val a = calib.gearOf(gear36.v)
        val b = calib.gearOf(gear32.v)
        if (a == Gear.UNKNOWN || b == Gear.UNKNOWN || a == b) return null
        return String.format(
            Locale.US, "0x36 p2&0F=%02X(%s) ≠ 0x32 p10=%02X(%s)",
            gear36.v, a.name, gear32.v, b.name
        )
    }

    /** 主驾门是否开；两帧都读不到 → null。 */
    fun driverDoorOpen(now: Long, maxAge: Long = 15_000L): Boolean? {
        val a = if (doors23.fresh(now, maxAge)) calib.driverDoorOpenOf(doors23.v) else null
        if (a != null) return a
        return if (doors28.fresh(now, maxAge)) calib.driverDoorOpenOf(doors28.v) else null
    }

    /** 锁位；**未标定或没有 0x32 → null**（"不知道"，不是"没锁"）。 */
    fun locked(now: Long, maxAge: Long = 15_000L): Boolean? {
        if (!lock32.fresh(now, maxAge)) return null
        return calib.lockedOf(lock32.v)
    }

    fun lockedRaw(): Int = lock32.v

    /** 微动位原始值（不做判定；本方案不做微动解锁，只给探针留证）。 */
    fun smallSwitchRaw(): Pair<Int, Int> {
        val a = if (small23.at > 0) small23.v else -1
        val b = if (small28.at > 0) small28.v else -1
        return Pair(a, b)
    }

    // ───────────── 快照 ─────────────

    private fun rebuild(now: Long) {
        snap = Snapshot(
            at = now,
            power = mergedPower(now),
            powerWhy = powerWhy(now),
            gear = mergedGear(now),
            gearRaw = primaryGearRaw(now),
            gearConflict = gearConflict(now),
            locked = locked(now),
            lockRaw = lock32.v,
            lockAt = lock32.at,
            doorsRaw = if (doors23.at >= doors28.at) doors23.v else doors28.v,
            doorsAt = maxOf(doors23.at, doors28.at),
            driverDoorOpen = driverDoorOpen(now),
            windowRaw = win32.v,
            small23 = small23.v,
            small28 = small28.v,
            counts = HashMap(counts),
            lastAt = HashMap(lastAt),
        )
    }

    fun snapshot(): Snapshot = snap

    /**
     * 按给定时钟重算快照并返回。
     *
     * 为什么要单独一个入口：状态帧是"按需到达"的，两次到帧之间可能过去很久，
     * 而"过期"本身就是一个必须能被观察到的状态（判据要能说"我不知道"）。
     * 探针与 UI 都用它按当前时刻重算，而不是等下一帧来刷新。
     */
    fun refresh(now: Long): Snapshot {
        rebuild(now)
        return snap
    }

    fun reset() {
        for (s in listOf(p23, p28, p32, p36, s36, ne, oil, lock32, gear36, gear32, gear28,
            doors23, doors28, win32, small23, small28)) {
            s.set(-1, 0L)
        }
        counts.clear(); lastHex.clear(); lastAt.clear()
        lastDoorOpen = null; lastLocked = null; lastGear = Gear.UNKNOWN; lastPower = Tri.UNKNOWN
        snap = Snapshot.EMPTY
    }

    /** 最近一帧原始 hex（探针导出/排障用）。 */
    fun lastFrameHex(type: Int): String? = lastHex[type]

    fun frameCount(type: Int): Int = counts[type] ?: 0

    // ───────────── 内部工具 ─────────────

    private fun u8(b: ByteArray, i: Int): Int =
        if (i in b.indices) b[i].toInt() and 0xFF else -1

    // ───────────── 对外类型 ─────────────

    /** 一次状态变化事件。**只在值翻转时产生**，调用方不用自己去重。 */
    sealed class Event {
        abstract val at: Long

        data class Doors(val raw: Int, val driverOpen: Boolean, override val at: Long) : Event()
        data class Lock(val raw: Int, val locked: Boolean, override val at: Long) : Event()
        /** 档位变化。名字不能叫 Gear —— 会把顶层的 [Gear] 枚举在 Event 作用域内遮住。 */
        data class GearChanged(val gear: Gear, val raw: Int, override val at: Long) : Event()
        data class Power(val on: Boolean, val why: String, override val at: Long) : Event()
    }

    /** 不可变快照。所有"读不到"一律是 null / UNKNOWN，不给默认值。 */
    class Snapshot(
        val at: Long,
        val power: Tri,
        val powerWhy: String,
        val gear: Gear?,
        val gearRaw: Int,
        val gearConflict: String?,
        val locked: Boolean?,
        val lockRaw: Int,
        val lockAt: Long,
        val doorsRaw: Int,
        val doorsAt: Long,
        val driverDoorOpen: Boolean?,
        val windowRaw: Int,
        val small23: Int,
        val small28: Int,
        val counts: Map<Int, Int>,
        val lastAt: Map<Int, Long>,
    ) {
        fun ageOf(type: Int, now: Long): Long {
            val t = lastAt[type] ?: return -1L
            return now - t
        }

        /** 有没有收到过这条帧（探针判"订阅是否生效"用）。 */
        fun seen(type: Int): Boolean = (counts[type] ?: 0) > 0

        fun summary(): String = buildString {
            append("上电=").append(
                when (power) {
                    Tri.ON -> "是"
                    Tri.OFF -> "否"
                    Tri.UNKNOWN -> "未知"
                }
            )
            append(" 档位=").append(gear?.name ?: "未知")
            append(" 主驾门=").append(
                when (driverDoorOpen) {
                    true -> "开"
                    false -> "关"
                    null -> "未知"
                }
            )
            append(" 锁=").append(
                when (locked) {
                    true -> "已锁"
                    false -> "已解"
                    null -> "未知(0x" + String.format(Locale.US, "%02X", lockRaw and 0xFF) + ")"
                }
            )
            if (gearConflict != null) append(" ⚠档位冲突:").append(gearConflict)
        }

        companion object {
            val EMPTY = Snapshot(
                at = 0L, power = Tri.UNKNOWN, powerWhy = "无帧",
                gear = null, gearRaw = -1, gearConflict = null,
                locked = null, lockRaw = -1, lockAt = 0L,
                doorsRaw = -1, doorsAt = 0L, driverDoorOpen = null,
                windowRaw = -1, small23 = -1, small28 = -1,
                counts = emptyMap(), lastAt = emptyMap(),
            )
        }
    }
}
