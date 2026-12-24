package com.bydhooker.autostart.ble

/**
 * BLE 帧编解码（**纯函数 + 一个收帧缓冲，无 Android 依赖**，可 JVM 单测）。
 *
 * 方向铁律（`docs/84` §5.3，3.9.17 曾写反导致几十版全废）：
 *
 * | 方向 | ATT | 帧头 |
 * |---|---|---|
 * | 手机 → 车机 | Write | `5A A5` / `5B B5` |
 * | 车机 → 手机 | Notify | `A5 5A` / `B5 5B` |
 *
 * 出站帧三种形态：
 *
 * ```
 * 唤醒    7B   5A A5 D5 00 00 F5 FA                       （无载荷、无 CRC）
 * AppRnd  20B  5A A5 D6 ‖ appRnd8 ‖ keyNo ‖ FF×5 ‖ CRC8 ‖ F5 FA
 * 密封帧  20B  5B B5 ‖ 密文16 ‖ F5 FA                      （认证/控车/订阅共用）
 * ```
 *
 * ⚠ **两处没实证的口径，已做成常量 + 探针可验**（不要静默"看起来对就行"）：
 * 1. [APP_RND_CRC_LEN]：AppRnd 的 CRC 覆盖多少字节。协议说明按"CRC 在 [17]、覆盖它之前全部"
 *    推是 17；qinl 收帧注释写的是 `crc8(frame,0,16)`。so 是加固的（节区表/动态段都是假的），
 *    静态读不出来 ⇒ 默认 17，探针 P3 会用"车不回包时换 16 重试一次（新连接）"来定案。
 * 2. [RX_CRC_LENS]：入站校验同样接受 16 / 17 两种覆盖范围，命中哪种记哪种，供探针统计。
 *
 * 帧内"类型"口径：`raw[2]` 是主类型、`raw[3]` 是子类型（如 `2A D6` / `2B D8` / `24 E5`）。
 * `docs/84` §12-6 记过三处表述不一致，所以这里只暴露**字节位置**，不解释语义 ——
 * 语义归 [BleStatusStore] / 认证状态机，且必须由探针动作矩阵标定。
 */
object BleFrameCodec {

    // ───────────── 帧头/尾 ─────────────

    const val HDR_TX_PLAIN = 0x5AA5      // 手机→车机（5A A5），唤醒/AppRnd
    const val HDR_TX_SEALED = 0x5BB5     // 手机→车机（5B B5），密封帧
    const val HDR_RX_PLAIN = 0xA55A      // 车机→手机（A5 5A）
    const val HDR_RX_SEALED = 0xB55B     // 车机→手机（B5 5B）
    const val TAIL = 0xF5FA

    /** 定长帧长度（`BleFrameAssembler` 口径：定长 20B）。 */
    const val FRAME_LEN = 20

    /** AppRnd 的 CRC 覆盖长度（默认 17 = 含 keyNo 与 5 个 FF；见类注释）。 */
    const val APP_RND_CRC_LEN = 17

    /**
     * 入站 CRC 允许的覆盖长度，按顺序尝试。
     *
     * 为什么两个都收：口径未实证，先都认、并记录命中哪个；等探针统计出来
     * 就把数组收敛成一个。**不要**因此放宽到"CRC 不校验"—— 那会让串帧/噪声当数据用。
     */
    val RX_CRC_LENS = intArrayOf(17, 16)

    // ───────────── 出站：握手 ─────────────

    /** 唤醒帧（7B，固定值，一个字节都不能改）。 */
    fun wakeFrame(): ByteArray = byteArrayOf(
        0x5A, 0xA5.toByte(), 0xD5.toByte(), 0x00, 0x00, 0xF5.toByte(), 0xFA.toByte(),
    )

    /**
     * AppRnd 帧（20B）：`5A A5 D6 ‖ appRnd8 ‖ keyNo ‖ FF×5 ‖ CRC8 ‖ F5 FA`。
     *
     * keyNo 只有 1 字节，取 `keyNo and 0xFF`；候选表与"车回 keyState≠1 就换号"的策略
     * 在认证状态机里，不在编解码层。
     *
     * @param appRnd8 8 字节 App 随机数（**同一会话内必须保留**，认证帧要它派生密钥）
     * @param crcLen  CRC 覆盖长度，默认 [APP_RND_CRC_LEN]
     */
    fun appRndFrame(appRnd8: ByteArray, keyNo: Int, crcLen: Int = APP_RND_CRC_LEN): ByteArray? {
        if (appRnd8.size != 8) return null
        if (crcLen !in 1..17) return null
        val f = ByteArray(FRAME_LEN)
        f[0] = 0x5A
        f[1] = 0xA5.toByte()
        f[2] = 0xD6.toByte()
        System.arraycopy(appRnd8, 0, f, 3, 8)
        f[11] = (keyNo and 0xFF).toByte()
        for (i in 12..16) f[i] = 0xFF.toByte()
        f[17] = BleCrypto.crc8(f, 0, crcLen).toByte()
        f[18] = 0xF5.toByte()
        f[19] = 0xFA.toByte()
        return f
    }

    // ───────────── 出站：密封帧 ─────────────

    /** 认证帧：DATA = `D8 ‖ FF×11`。 */
    fun authFrame(dkHex: String, carRnd8: ByteArray, appRnd8: ByteArray): ByteArray? {
        val data = ByteArray(12)
        data[0] = 0xD8.toByte()
        for (i in 1 until 12) data[i] = 0xFF.toByte()
        return BleCrypto.seal(dkHex, carRnd8, appRnd8, data)
    }

    /**
     * 控车帧：DATA = `E5 ‖ cmd ‖ counter(BE16) ‖ payload8`（payload8 默认 FF×8）。
     *
     * @param cmd     控车码（见 [Cmd]）
     * @param counter 计数值，16 位大端；调用方自增并保存（同会话内单调递增）
     */
    fun ctrlFrame(
        dkHex: String,
        carRnd8: ByteArray,
        appRnd8: ByteArray,
        cmd: Int,
        counter: Int,
        payload8: ByteArray? = null,
    ): ByteArray? {
        if (payload8 != null && payload8.size != 8) return null
        val data = ByteArray(12)
        data[0] = 0xE5.toByte()
        data[1] = (cmd and 0xFF).toByte()
        data[2] = ((counter ushr 8) and 0xFF).toByte()
        data[3] = (counter and 0xFF).toByte()
        if (payload8 != null) {
            System.arraycopy(payload8, 0, data, 4, 8)
        } else {
            for (i in 4 until 12) data[i] = 0xFF.toByte()
        }
        return BleCrypto.seal(dkHex, carRnd8, appRnd8, data)
    }

    /**
     * 状态帧订阅：DATA = `D2 ‖ on ‖ interval ‖ frameType ‖ 00 ‖ FF×7`。
     *
     * DK 族下，so 的订阅帧函数返回 null（会话域不同），必须用本会话密钥自行密封 ——
     * 这正是 `docs/84` §6.3 记的 `2B D8 60` 反复拒绝的根因（拿了 so 的帧给手表域会话用）。
     *
     * @param on          true=订阅 / false=退订
     * @param intervalSec 车机上报周期（秒），具体可用值由探针 P4 定
     * @param frameType   要订阅的帧类型（`0x23` / `0x28` / `0x32` / `0x36`）
     */
    fun subscribeFrame(
        dkHex: String,
        carRnd8: ByteArray,
        appRnd8: ByteArray,
        on: Boolean,
        intervalSec: Int,
        frameType: Int,
    ): ByteArray? {
        val data = ByteArray(12)
        data[0] = 0xD2.toByte()
        data[1] = if (on) 0x01 else 0x00
        data[2] = (intervalSec and 0xFF).toByte()
        data[3] = (frameType and 0xFF).toByte()
        data[4] = 0x00
        for (i in 5 until 12) data[i] = 0xFF.toByte()
        return BleCrypto.seal(dkHex, carRnd8, appRnd8, data)
    }

    // ───────────── 入站：解码与组装 ─────────────

    /**
     * 一帧车机上行数据。
     *
     * @property raw 原始 20 字节（探针原样落盘用，**不要只存解析结果**）
     * @property type      `raw[2]`：主类型
     * @property sub       `raw[3]`：子类型
     * @property body      `raw[4..18)`：14 字节载荷
     * @property payload16 `raw[2..18)`：16 字节（与 qinl 的 payload 口径一致，便于对照它的解析逻辑）
     * @property crcLen    本次 CRC 校验命中的覆盖长度；**0 = 未校验**（已知应答类型在
     *                     CRC 口径不匹配时放行，见 [decode] 的说明）。
     */
    class Frame(
        val raw: ByteArray,
        val type: Int,
        val sub: Int,
        val body: ByteArray,
        val payload16: ByteArray,
        val crcLen: Int,
    ) {
        fun hex(): String = BleCrypto.bytesToHex(raw)
        fun bodyHex(): String = BleCrypto.bytesToHex(body)
        override fun toString(): String =
            java.util.Locale.US.let { "type=%02X sub=%02X crcLen=%d body=%s".format(it, type, sub, crcLen, bodyHex()) }
    }

    /**
     * 尝试把一段 20 字节解码成帧；不合法返回 null。
     *
     * 合法性 = 头命中（`A5 5A` / `B5 5B`）+ 尾 `F5 FA` + CRC 命中任一允许长度。
     */
    fun decode(raw: ByteArray): Frame? {
        if (raw.size != FRAME_LEN) return null
        val hdr = ((raw[0].toInt() and 0xFF) shl 8) or (raw[1].toInt() and 0xFF)
        if (hdr != HDR_RX_PLAIN && hdr != HDR_RX_SEALED) return null
        val tail = ((raw[18].toInt() and 0xFF) shl 8) or (raw[19].toInt() and 0xFF)
        if (tail != TAIL) return null
        val want = raw[17].toInt() and 0xFF
        var matched = 0
        for (len in RX_CRC_LENS) {
            if (BleCrypto.crc8(raw, 0, len) == want) {
                matched = len
                break
            }
        }
        if (matched == 0) {
            /*
             * ★ 2026-12-13：**已知应答不再强制整帧 CRC**。
             *
             * qinl 从不自己校验整帧 CRC —— 它把 payload 交给 so 的
             * `parseVehicleRndFrame` / `parseAuthResultFrame` 解析，只读车机**自报**的
             * `crc8CheckResult` 字段。我们额外加的这道校验，在 CRC 覆盖口径与车机不一致时
             * 会把**合法帧当噪声丢掉**，表现是"车机没回包"——与真的没回完全同形，
             * 而且 DK 族没有实车可对照，一旦踩上就无从判断。
             *
             * 折中：只对「头尾已命中 + 定长 20 + 已知应答类型」放行（crcLen=0 表示未校验），
             * 其余照旧丢弃。噪声要同时蒙对 `A5 5A`/`B5 5B` 头、`F5 FA` 尾和已知 type/sub，
             * 概率远低于"合法帧被 CRC 口径误杀"的代价。
             */
            val t = raw[2].toInt() and 0xFF
            val s = raw[3].toInt() and 0xFF
            if (!isKnownReply(t, s)) return null
        }
        return Frame(
            raw = raw.copyOf(),
            type = raw[2].toInt() and 0xFF,
            sub = raw[3].toInt() and 0xFF,
            body = raw.copyOfRange(4, 18),
            payload16 = raw.copyOfRange(2, 18),
            crcLen = matched,
        )
    }

    /**
     * 是不是"我们要处理的应答类型"（用于 CRC 未命中时的放行判断）。
     *
     * 注意 `0x24` 的 sub 是**回显的命令码**（0x05/0x07…），不是固定值，所以只看主类型。
     */
    private fun isKnownReply(type: Int, sub: Int): Boolean = when (type) {
        Type.RANDOM_RESP -> sub == 0xD6
        Type.ACK -> sub == 0xD8
        Type.CTRL_ACK -> true
        else -> false
    }

    /**
     * 收帧组装器：把 BLE 通知的分片（可能 1 字节、也可能粘包）拼回 20 字节整帧。
     *
     * 口径与 qinl `BleFrameAssembler` 一致，但做了两处加固：
     * - 找不到头时**逐字节前移**（不是整块丢弃），避免噪声吞掉紧随其后的真帧；
     * - 缓冲上限 [MAX_BUF]，超限只保留尾部 64 字节（与 qinl 同口径），防内存膨胀。
     *
     * 非线程安全：只在 BLE 回调线程使用（单线程）。
     */
    class Assembler(private val maxBuf: Int = MAX_BUF) {

        private var buf = ByteArray(64)
        private var len = 0

        /** 最近一次因 CRC/尾不匹配被丢弃的字节数（探针诊断用）。 */
        var droppedBytes = 0
            private set

        fun reset() {
            len = 0
        }

        fun feed(chunk: ByteArray): List<Frame> {
            if (chunk.isEmpty()) return emptyList()
            append(chunk)
            val out = ArrayList<Frame>(2)
            var i = 0
            while (i + FRAME_LEN <= len) {
                val h = ((buf[i].toInt() and 0xFF) shl 8) or (buf[i + 1].toInt() and 0xFF)
                if (h != HDR_RX_PLAIN && h != HDR_RX_SEALED) {
                    i++
                    continue
                }
                val tail = ((buf[i + 18].toInt() and 0xFF) shl 8) or (buf[i + 19].toInt() and 0xFF)
                if (tail != TAIL) {
                    droppedBytes++
                    i++
                    continue
                }
                val raw = buf.copyOfRange(i, i + FRAME_LEN)
                val f = decode(raw)
                if (f == null) {
                    droppedBytes++
                    i++
                    continue
                }
                out.add(f)
                i += FRAME_LEN
            }
            if (i > 0) {
                System.arraycopy(buf, i, buf, 0, len - i)
                len -= i
            }
            if (len > maxBuf) {
                val keep = 64
                if (len > keep) {
                    System.arraycopy(buf, len - keep, buf, 0, keep)
                    len = keep
                }
            }
            return out
        }

        private fun append(chunk: ByteArray) {
            if (len + chunk.size > buf.size) {
                var cap = buf.size
                while (cap < len + chunk.size) cap = cap shl 1
                buf = buf.copyOf(cap)
            }
            System.arraycopy(chunk, 0, buf, len, chunk.size)
            len += chunk.size
        }

        companion object {
            const val MAX_BUF = 4096
        }
    }

    // ───────────── 常量表（语义待探针标定，勿当定论） ─────────────

    /** 车机上行主类型。**仅记录观察到的值**，语义以探针动作矩阵为准。 */
    object Type {
        const val RANDOM_RESP = 0x2A   // 随机数应答（子类型 D6）
        const val ACK = 0x2B           // 通用应答（子类型 D8；认证结果也在这条上）
        const val CTRL_ACK = 0x24      // 控车回执（子类型 E5 = 回显指令）
        const val STATE_MAIN = 0x23    // 主状态（事件帧）
        const val STATE_AUX = 0x28     // 辅助状态（周期帧，2 Hz）
        const val LOCK = 0x32          // 锁态（DK 族）
        const val BODY_V3 = 0x36       // 车身状态 V3（位域打包，勿按 0x28 布局解析）
        const val BODY_27 = 0x27       // 车身状态（原厂把开关状态挂在 p[14]，布局未标定）
        const val CONDITION = 0x3D     // 车况响应（不是执行确认！qinl 踩过）
    }

    /** 控车码。前四条有据（qinl 实车/源码），后两条**待 P5 实测**。 */
    object Cmd {
        const val UNLOCK = 0x05        // 解锁四门
        const val LOCK = 0x07          // 锁车
        const val POWER_ON = 0x02      // 上电（启动不挂挡）—— ⚠ 部分车型拒收，P5 一票否决项
        const val AC_OFF = 0x08        // 关空调／下电 —— ⚠ qinl 仅 legacy 档用过，待实测
        const val CLOSE_WINDOW = 0x0c  // 关窗（升窗）—— qinl BleDirectSession 回显码表
        //   「0x05 解锁 / 0x07 锁车 / 0x09 熄火 / 0x0c 关窗」；diag-20261027 实车
        //   LIVE 链路 0x0c 回执 `结果=1`。造帧同控车帧（WithUserInfo）。
        const val STALL = 0x09         // 熄火 —— ⚠ 部分车型拒收

        /**
         * ★ 2026-12-10（qinl 实机标定）：**闪灯 0x16 / 寻车鸣笛 0x0a**。
         *
         * 这两个码的价值不是功能，而是**诊断**：解锁/锁车的效果可能看不出来
         * （车本来就锁着、解防不等于开门），而闪灯有灯、寻车有喇叭 ——
         * 一按就知道车机到底执不执行帧。qinl 实测「闪灯 0x16 / 寻车 0x0a / 解锁 0x05 全部成功」。
         */
        const val FLASH = 0x16         // 闪灯
        const val FIND = 0x0a          // 寻车（闪灯鸣笛）
    }
}
