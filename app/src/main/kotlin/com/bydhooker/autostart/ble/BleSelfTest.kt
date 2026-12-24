package com.bydhooker.autostart.ble

/**
 * 纯算法自检（**无 Android 依赖**；装好即跑，探针 P0 的绿灯来源之一）。
 *
 * 为什么必须有它：这条链路全部靠"算对了车机才回包"。而算错的症状是**车机一声不响**，
 * 和信号差、车机深睡、GATT 没连上完全同形 —— 现场没有任何办法区分。
 * 所以把"算法本身对不对"这件事在进车库之前就用已知答案向量（KAT）锁死。
 *
 * KAT 的来源是**独立实现**（`tools/ble_verify/kat.py`：Python 标准库 + OpenSSL 做 AES），
 * 不是自己算完再抄回来 —— 否则同一个 bug 会在两边同时成立，校验等于没做。
 */
object BleSelfTest {

    /** 一条检查结果。`detail` 在失败时必须给出期望值/实际值，便于直接贴日志。 */
    data class Check(val name: String, val ok: Boolean, val detail: String = "")

    private const val DK = "00112233445566778899AABBCCDDEEFF"
    private const val CAR_HEX = "0001020304050607"
    private const val APP_HEX = "1011121314151617"

    private const val KAT_SK = "700A56870299D01F8208BE9C816F02FE"
    private const val KAT_CK = "C6178116C9EDA3727D5D77C4F744CA9F"
    private const val KAT_CMAC_AUTH = "6BA524A1"
    private const val KAT_AUTH_FRAME = "5BB5F3BDBDF67FFE8A370F3DC50FA88DDCE0F5FA"
    private const val KAT_CTRL_UNLOCK_1 = "5BB52A813F2DC878932E752414EF4B64924CF5FA"
    private const val KAT_SUB_0x23 = "5BB50D0C8EAAC4B11A0F12073DFAAF104A36F5FA"
    private const val KAT_APPRND_CRC17 = "5AA5D6101112131415161701FFFFFFFFFF53F5FA"
    private const val KAT_APPRND_CRC16 = "5AA5D6101112131415161701FFFFFFFFFFE2F5FA"
    private const val KAT_WAKE = "5AA5D50000F5FA"

    fun run(): List<Check> = ArrayList<Check>(16).apply {
        val car = BleCrypto.hexToBytes(CAR_HEX)!!
        val app = BleCrypto.hexToBytes(APP_HEX)!!

        // ---- 基础编解码 ----
        add(checkHex())
        add(checkCrc8())
        add(checkCrc32())

        // ---- 密钥派生与密封（KAT）----
        val keys = BleCrypto.deriveKeys(DK, car, app)
        add(Check("deriveKeys", keys != null &&
            BleCrypto.bytesToHex(keys.sk) == KAT_SK && BleCrypto.bytesToHex(keys.ck) == KAT_CK,
            if (keys == null) "返回 null" else keys.toString()))

        val mac = keys?.let { BleCrypto.cmac4(it.ck, ByteArray(12).also { d -> d[0] = 0xD8.toByte(); for (i in 1..11) d[i] = 0xFF.toByte() }) }
        add(Check("cmac4(auth)", mac != null && BleCrypto.bytesToHex(mac) == KAT_CMAC_AUTH,
            mac?.let { BleCrypto.bytesToHex(it) } ?: "null"))

        add(compareHex("authFrame", BleFrameCodec.authFrame(DK, car, app), KAT_AUTH_FRAME))
        add(compareHex("ctrlFrame(0x05,#1)", BleFrameCodec.ctrlFrame(DK, car, app, 0x05, 1), KAT_CTRL_UNLOCK_1))
        add(compareHex("subscribeFrame(0x23)", BleFrameCodec.subscribeFrame(DK, car, app, true, 1, 0x23), KAT_SUB_0x23))
        add(compareHex("appRndFrame(crc17)", BleFrameCodec.appRndFrame(app, 0x01, 17), KAT_APPRND_CRC17))
        add(compareHex("appRndFrame(crc16)", BleFrameCodec.appRndFrame(app, 0x01, 16), KAT_APPRND_CRC16))
        add(compareHex("wakeFrame", BleFrameCodec.wakeFrame(), KAT_WAKE))

        // ---- 确定性（同一输入必须逐字节一致）----
        val a1 = BleFrameCodec.authFrame(DK, car, app)
        val a2 = BleFrameCodec.authFrame(DK, car, app)
        add(Check("determinism", a1 != null && a2 != null && a1.contentEquals(a2), "two runs differ"))

        // ---- 入站解码 ----
        add(checkRxDecode())
        add(checkRxReject())
        add(checkAssemblerChunked())
        add(checkAssemblerNoiseAndTwoFrames())

        // ---- 失败口径 ----
        add(Check("hexToBytes 拒绝奇数长度", BleCrypto.hexToBytes("ABC") == null, "未拒绝"))
        add(Check("hexToBytes 拒绝非 hex", BleCrypto.hexToBytes("ZZ") == null, "未拒绝"))
        add(Check("seal 拒绝非 12B DATA", BleCrypto.seal(DK, car, app, ByteArray(11)) == null, "未拒绝"))
        add(Check("cmac 拒绝 >16B", BleCrypto.cmac4(ByteArray(16), ByteArray(17)) == null, "未拒绝"))
    }

    fun failures(): List<Check> = run().filter { !it.ok }

    fun summary(): String {
        val all = run()
        val bad = all.count { !it.ok }
        return if (bad == 0) "全部通过（${all.size} 项）"
        else "失败 $bad/${all.size}：${all.filter { !it.ok }.joinToString { it.name }}"
    }

    // ───────────── 单项 ─────────────

    private fun checkHex(): Check {
        val b = BleCrypto.hexToBytes("00FF7f")
        val ok = b != null && b.size == 3 && b[2].toInt() == 0x7F &&
            BleCrypto.bytesToHex(b) == "00FF7F"
        return Check("hex 往返", ok, b?.let { BleCrypto.bytesToHex(it) } ?: "null")
    }

    /**
     * CRC-8 向量：qinl 注释里写 `crc8({5A,A1,D6},2)==0xD6`，但**按它的代码实算是 0xE0**。
     * 这里断言 0xE0，并在失败信息里写清原因 —— 免得后来的人以为是实现错了。
     */
    private fun checkCrc8(): Check {
        val d = byteArrayOf(0x5A, 0xA1.toByte(), 0xD6.toByte())
        val v = BleCrypto.crc8(d, 0, 2)
        return Check("crc8(5A A1)=E0", v == 0xE0,
            String.format(java.util.Locale.US,
                "实际=%02X（qinl 注释写 D6，但其代码实算为 E0，注释有误）", v))
    }

    private fun checkCrc32(): Check {
        val v = BleCrypto.crc32("123456789".toByteArray())
        return Check("crc32(IEEE KAT)", v == 0xCBF43926L,
            String.format(java.util.Locale.US, "实际=%08X", v))
    }

    private fun compareHex(name: String, actual: ByteArray?, expected: String): Check {
        val hex = actual?.let { BleCrypto.bytesToHex(it) } ?: "null"
        return Check(name, hex == expected, "实际=$hex 期望=$expected")
    }

    /** 造一帧合法的车机上行（A5 5A 2B D8 …），再用 decode 取回。 */
    private fun rxSample(body14: ByteArray, crcLen: Int = 17): ByteArray {
        val f = ByteArray(BleFrameCodec.FRAME_LEN)
        f[0] = 0xA5.toByte()
        f[1] = 0x5A
        f[2] = 0x2B
        f[3] = 0xD8.toByte()
        System.arraycopy(body14, 0, f, 4, 14)
        f[17] = BleCrypto.crc8(f, 0, crcLen).toByte()
        f[18] = 0xF5.toByte()
        f[19] = 0xFA.toByte()
        return f
    }

    private fun checkRxDecode(): Check {
        val body = ByteArray(14)
        body[0] = 0x01
        val raw = rxSample(body)
        val f = BleFrameCodec.decode(raw)
        val ok = f != null && f.type == 0x2B && f.sub == 0xD8 &&
            f.body.size == 14 && f.payload16.size == 16 && f.crcLen == 17
        return Check("decode 车机帧", ok, f?.toString() ?: "null")
    }

    private fun checkRxReject(): Check {
        val raw = rxSample(ByteArray(14))
        raw[7] = (raw[7].toInt() xor 0xFF).toByte()   // 改载荷 → CRC 必失效
        return Check("decode 拒绝 CRC 不符", BleFrameCodec.decode(raw) == null, "未拒绝")
    }

    /** 逐字节喂（模拟 1 字节分片），必须拼回同一帧。 */
    private fun checkAssemblerChunked(): Check {
        val raw = rxSample(ByteArray(14) { 0x11 })
        val asm = BleFrameCodec.Assembler()
        val got = ArrayList<BleFrameCodec.Frame>()
        for (b in raw) got.addAll(asm.feed(byteArrayOf(b)))
        return Check("assembler 逐字节分片", got.size == 1 && got[0].raw.contentEquals(raw),
            "got=${got.size}")
    }

    /** 噪声前缀 + 两帧粘连，必须恰好取出两帧。 */
    private fun checkAssemblerNoiseAndTwoFrames(): Check {
        val f1 = rxSample(ByteArray(14) { 0x01 })
        val f2 = rxSample(ByteArray(14) { 0x02 })
        val noise = byteArrayOf(0x00, 0x11, 0x22, 0xA5.toByte(), 0x00)   // 含半个假头
        val asm = BleFrameCodec.Assembler()
        val got = asm.feed(noise + f1 + f2)
        val ok = got.size == 2 &&
            got[0].body[0].toInt() == 0x01 && got[1].body[0].toInt() == 0x02
        return Check("assembler 噪声+粘连", ok, "got=${got.size}")
    }
}
