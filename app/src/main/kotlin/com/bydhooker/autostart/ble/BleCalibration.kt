package com.bydhooker.autostart.ble

/**
 * 档位（协议标定枚举，**不是**电源挡位）。
 *
 * 1=P / 2=R / 3=N / 4=D —— qinl 两包实测吻合（`_fz0047` 熄火挂 P、`_074028` 行驶 D）。
 * 但它仍是"很可能"而不是"必然"：本车必须由探针 P4 复核，所以 [BleCalibration.gearMap]
 * 是可替换的，代码里**不写死** `when (raw) { 1 -> P ... }`。
 */
enum class Gear { P, R, N, D, UNKNOWN;
    val isPark: Boolean get() = this == P
}

/** 三态布尔：把"读不到"与"读到假"分开。**判据一律不许把 UNKNOWN 当 false**。 */
enum class Tri {
    ON, OFF, UNKNOWN;

    fun toBoolean(): Boolean? = when (this) {
        ON -> true
        OFF -> false
        UNKNOWN -> null
    }

    companion object {
        fun of(v: Boolean?): Tri = when (v) {
            true -> ON
            false -> OFF
            null -> UNKNOWN
        }
    }
}

/**
 * 字节语义档案 —— **生产逻辑唯一的语义来源**。
 *
 * 为什么要有这一层：状态帧的字节含义在不同车型/不同固件上并不统一，
 * qinl 自己就踩过两次（`0x36` 位域按 `0x28` 布局解析得到随机垃圾，导致"锁车后自己又解锁"；
 * `0x08` 只在 legacy 档用过）。所以"哪个字节的哪个位是什么意思"不能写进业务判断，
 * 只能来自**实测标定**；没标定就走保守口径（见 [lockedOf] / [gearOf] 的 null 语义）。
 *
 * 三段来源，代码里全部标清：
 * - 【实测】qinl 两包 + 本仓库 docs 实证过；
 * - 【二手】qinl 源码注释/官方报告，本车未复核；
 * - 【存疑】两份资料互相打架，必须探针定案（如 `0x32` 锁位 0x00 到底是锁还是解）。
 *
 * 序列化成 `key=value` 文本（不依赖 JSON 库，JVM 可直接单测；Android 侧落
 * `SharedPreferences`/文件均可）。
 */
data class BleCalibration(
    /** true = 来自探针实测；false = 默认口径。生产逻辑据此决定是否允许上电/落锁。 */
    val measured: Boolean = false,
    /** 主驾门位掩码【实测】：0x23/0x28 的门位图里 bit0 = 主驾门，置位 = 开。 */
    val doorOpenMask: Int = 0x01,
    /** 门位图"置位 = 开" 还是 "置位 = 关"。【实测】：置位 = 开（qinl DoorStartWatcher）。 */
    val doorBitSetMeansOpen: Boolean = true,
    /** 锁位：已上锁的原始值【存疑】。qinl 代码注释 0x00=已上锁/0x0F=已解锁；
     *  docs/84 记的是"00 = 已解锁"。**两种说法相反**，所以默认 null（不判）。 */
    val lockLockedValue: Int? = null,
    /** 锁位：已解锁的原始值【存疑】，同上。 */
    val lockUnlockedValue: Int? = null,
    /** 档位映射【二手】：1=P/2=R/3=N/4=D。 */
    val gearMap: Map<Int, Gear> = DEFAULT_GEAR_MAP,
    /** 电源挡位 >= 此值判"已上电"【二手】：实测上电=3、熄火=1，故阈值 2。 */
    val powerOnThreshold: Int = 2,
    /** 新能源启动态 = 此值判"启动"【二手】：qinl 实测 ne==1。 */
    val startNeOnValue: Int = 1,
    /** 燃油启动态落在区间内判"启动"【二手】：qinl 实测 oil in 1..3。 */
    val startOilOnRange: IntRange = 1..3,
    /** 0x36 的 startState 位域取值【二手】：1=OFF 2=ON 0=初始化 3=禁用。 */
    val start36OffValue: Int = 1,
    val start36OnValue: Int = 2,
    /** 0x28 的 p[11] 是否可信当档位源【存疑】：qinl 没把它接进判据，默认只做交叉校验。 */
    val auxGearTrusted: Boolean = false,
    /** 档案来源说明（探针导出/人工填写），只用于展示与排障。 */
    val note: String = "",
) {

    // ───────────── 映射 ─────────────

    fun gearOf(raw: Int): Gear = gearMap[raw] ?: Gear.UNKNOWN

    /**
     * 锁位映射。**未标定返回 null**（而不是猜一个），调用方必须把它当"不知道"处理。
     * 这是本方案对"锁完自己又解"那类事故的唯一结构性防线。
     */
    fun lockedOf(raw: Int): Boolean? {
        val l = lockLockedValue
        val u = lockUnlockedValue
        return when {
            l != null && raw == l -> true
            u != null && raw == u -> false
            else -> null
        }
    }

    /** 门位图 → 主驾门是否开。门位掩码是【实测】项，所以有默认值也敢用。 */
    fun driverDoorOpenOf(raw: Int): Boolean? {
        if (raw < 0) return null
        // 0xFF / 0x3F 在实测里出现过"未就绪"，当成未知而不是"全关"。
        if (raw == 0xFF || raw == 0x7F || raw == 0x3F) return null
        val bit = (raw and doorOpenMask) != 0
        return if (doorBitSetMeansOpen) bit else !bit
    }

    /** 电源挡位（0x23 i1 / 0x28 p[1] / 0x32 p[4]&7 / 0x36 p[1]&7）→ 三态。 */
    fun powerOf(v: Int): Tri = when {
        v < 0 || v == 0xFF -> Tri.UNKNOWN
        v >= powerOnThreshold -> Tri.ON
        v <= 1 -> Tri.OFF
        else -> Tri.UNKNOWN
    }

    fun startNeOf(v: Int): Tri = when {
        v < 0 || v == 0xFF -> Tri.UNKNOWN
        v == startNeOnValue -> Tri.ON
        v == 0 -> Tri.OFF
        else -> Tri.UNKNOWN
    }

    fun startOilOf(v: Int): Tri = when {
        v < 0 || v == 0xFF -> Tri.UNKNOWN
        v in startOilOnRange -> Tri.ON
        v == 0 -> Tri.OFF
        else -> Tri.UNKNOWN
    }

    /** 0x36 的显式 startState 枚举（位域 p[1] bit3-4），比电源挡位更直接。 */
    fun start36Of(state: Int): Tri = when (state) {
        start36OffValue -> Tri.OFF
        start36OnValue -> Tri.ON
        else -> Tri.UNKNOWN
    }

    // ───────────── 序列化 ─────────────

    fun toText(): String {
        val sb = StringBuilder()
        sb.append("version=1\n")
        sb.append("measured=").append(if (measured) 1 else 0).append('\n')
        sb.append("doorOpenMask=").append(hex2(doorOpenMask)).append('\n')
        sb.append("doorBitSetMeansOpen=").append(if (doorBitSetMeansOpen) 1 else 0).append('\n')
        sb.append("lockLocked=").append(lockLockedValue?.let { hex2(it) } ?: "-").append('\n')
        sb.append("lockUnlocked=").append(lockUnlockedValue?.let { hex2(it) } ?: "-").append('\n')
        sb.append("gearMap=").append(
            gearMap.entries.sortedBy { it.key }
                .joinToString(",") { "${it.key}:${it.value.name}" }
        ).append('\n')
        sb.append("powerOnThreshold=").append(powerOnThreshold).append('\n')
        sb.append("startNeOn=").append(startNeOnValue).append('\n')
        sb.append("startOilOn=").append(startOilOnRange.first).append('-').append(startOilOnRange.last).append('\n')
        sb.append("start36Off=").append(start36OffValue).append('\n')
        sb.append("start36On=").append(start36OnValue).append('\n')
        sb.append("auxGearTrusted=").append(if (auxGearTrusted) 1 else 0).append('\n')
        if (note.isNotEmpty()) sb.append("note=").append(note.replace('\n', ' ')).append('\n')
        return sb.toString()
    }

    companion object {

        /** 【二手】默认档位映射。 */
        val DEFAULT_GEAR_MAP: Map<Int, Gear> = mapOf(
            1 to Gear.P, 2 to Gear.R, 3 to Gear.N, 4 to Gear.D,
        )

        /** 默认口径：没标定。锁位不判、档位按二手映射、上电/落锁必须降级（见 docs/109 §4.6）。 */
        val DEFAULT = BleCalibration()

        fun parse(text: String): BleCalibration {
            var c = DEFAULT
            // 两种分隔符都要认：prefs 通道里是多行文本；`ble_cfg.txt` 是每行 `key=value`，
            // 多行值会被压成 `|`（见 XposedServiceGate.buildBleConfigText）。
            for (line in text.replace('|', '\n').lineSequence()) {
                val s = line.trim()
                if (s.isEmpty() || s.startsWith("#") || !s.contains('=')) continue
                val k = s.substringBefore('=').trim()
                val v = s.substringAfter('=').trim()
                c = when (k) {
                    "measured" -> c.copy(measured = v == "1" || v.equals("true", true))
                    "doorOpenMask" -> c.copy(doorOpenMask = v.toIntOrNull(16) ?: c.doorOpenMask)
                    "doorBitSetMeansOpen" -> c.copy(doorBitSetMeansOpen = v == "1")
                    "lockLocked" -> c.copy(lockLockedValue = if (v == "-") null else v.toIntOrNull(16))
                    "lockUnlocked" -> c.copy(lockUnlockedValue = if (v == "-") null else v.toIntOrNull(16))
                    "gearMap" -> c.copy(gearMap = parseGearMap(v) ?: c.gearMap)
                    "powerOnThreshold" -> c.copy(powerOnThreshold = v.toIntOrNull() ?: c.powerOnThreshold)
                    "startNeOn" -> c.copy(startNeOnValue = v.toIntOrNull() ?: c.startNeOnValue)
                    "startOilOn" -> {
                        val a = v.substringBefore('-').toIntOrNull()
                        val b = v.substringAfter('-', v).toIntOrNull()
                        if (a != null && b != null) c.copy(startOilOnRange = a..b) else c
                    }
                    "start36Off" -> c.copy(start36OffValue = v.toIntOrNull() ?: c.start36OffValue)
                    "start36On" -> c.copy(start36OnValue = v.toIntOrNull() ?: c.start36OnValue)
                    "auxGearTrusted" -> c.copy(auxGearTrusted = v == "1")
                    "note" -> c.copy(note = v)
                    else -> c
                }
            }
            return c
        }

        private fun parseGearMap(s: String): Map<Int, Gear>? {
            if (s.isBlank()) return null
            val m = LinkedHashMap<Int, Gear>()
            for (item in s.split(',')) {
                val k = item.substringBefore(':').trim().toIntOrNull() ?: continue
                val g = try {
                    Gear.valueOf(item.substringAfter(':').trim().uppercase(java.util.Locale.US))
                } catch (_: Throwable) {
                    continue
                }
                m[k] = g
            }
            return if (m.isEmpty()) null else m
        }

        private fun hex2(v: Int): String =
            String.format(java.util.Locale.US, "%02X", v and 0xFF)
    }
}
