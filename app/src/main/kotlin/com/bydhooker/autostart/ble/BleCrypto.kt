package com.bydhooker.autostart.ble

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * BLE 会话密钥与密封（**纯函数，无 Android 依赖**，可在 JVM 上单测）。
 *
 * 这是「手表域」算法 —— 与云端 watch HTTPS 那套白盒完全无关，也与原厂
 * `libJniBtLib.so` 的 Algorithm2 无关。选它的依据不是偏好，是 qinl 的对照统计
 * （`BleAuthSession.kt:370-405`）：
 *
 * | 造帧方式 | 认证尝试 | 成功 |
 * |---|---:|---:|
 * | 纯软件手表算法 | 190 | **190** |
 * | 原厂 so 帧 | 113 | **0**（全部 `2bd8=60`，且会把会话关掉） |
 *
 * 算法（协议口径，`docs/84` §3 / `WatchBleCrypto.kt`）：
 *
 * ```
 * SK‖CK = SHA256( hex(dk) ‖ carRandom8 ‖ appRandom8 )     SK=[0:16]  CK=[16:32]
 * 明文16 = DATA12 ‖ CMAC(CK, DATA12)[0:4]
 * 密文16 = AES-128-ECB(SK, 明文 XOR IV)                  IV = carRandom8 ‖ appRandom8
 * 帧20B  = 5B B5 ‖ 密文16 ‖ F5 FA
 * ```
 *
 * ⚠ 两条**不可协商**的前提：
 * 1. `carRandom8` 必须是**本次连接**换来的（车机自己产生），否则它解不开 —— 换连接必须重认证。
 * 2. 派生输入是 `hex(dk)` 的字节，不是 dk 字符串本身，也不是 base64 解码。
 *    云端下发的 dk 若为 base64（44 字符），必须先转 hex，否则算出来的密钥必然错。
 *
 * 【失败口径】本对象所有方法**返回 null 表示输入不合法**，不抛异常、不静默产出错帧 ——
 * 错帧发出去最坏触发相反动作（`docs/84` §7.1 的 0xFF 教训同源）。
 */
object BleCrypto {

    /** 会话密钥。派生一次、整个会话复用（换连接必须重新派生）。 */
    class SessionKeys(val sk: ByteArray, val ck: ByteArray) {
        override fun toString(): String =
            "SK=${bytesToHex(sk)} CK=${bytesToHex(ck)}"
    }

    // ───────────────────────── 十六进制 ─────────────────────────

    /**
     * 严格 hex 解码：奇数长度、非 hex 字符、空串一律返回 null。
     *
     * 为什么严格：dk / pwd 这类材料一旦解错，症状是"车机不回包"，
     * 与信号差、车机睡眠完全同形，事后极难定位。宁可在入口就判失败并留日志。
     */
    fun hexToBytes(hex: String): ByteArray? {
        val t = hex.trim()
        if (t.isEmpty() || t.length % 2 != 0) return null
        val out = ByteArray(t.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(t[2 * i], 16)
            val lo = Character.digit(t[2 * i + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** 大写 hex（日志/导出统一口径，便于肉眼比对与 grep）。 */
    fun bytesToHex(b: ByteArray, from: Int = 0, until: Int = b.size): String {
        val lo = from.coerceIn(0, b.size)
        val hi = until.coerceIn(lo, b.size)
        if (hi == lo) return ""
        val sb = StringBuilder((hi - lo) * 2)
        for (i in lo until hi) {
            val v = b[i].toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

    /** 只露长度与前 6 位，给日志/导出用（凭据不落明文）。 */
    fun fingerprint(hex: String): String {
        val t = hex.trim()
        if (t.isEmpty()) return "空"
        val head = if (t.length >= 6) t.substring(0, 6) else t
        return "$head…(${t.length}字符/${t.length / 2}字节)"
    }

    // ───────────────────────── 校验和 ─────────────────────────

    /**
     * CRC-8/ATM：poly=0x07，init=0x00，非反射，无末异或。
     *
     * 取自 qinl `LegacyBleFrames.crc8` 的**代码**（不是注释）。注意它的注释里写
     * `crc8({5A,A1,D6},2)==0xD6`，而按该代码实算是 **0xE0** —— 注释示例是错的，
     * 以代码为准（这正是 `docs/84` §12-6 记的"三处表述不一致"之一）。
     *
     * ⚠ 原厂 so 里那个 `crc8` 是否与此完全一致**未证实**（so 是加固的，静态读不出来）。
     * 这直接影响"我们自己造的 AppRnd 帧车机认不认"，所以：
     * 覆盖范围做成 [BleFrameCodec.APP_RND_CRC_LEN] 可调，由探针 P3 实测定型。
     *
     * @param until 结束索引（不含）
     */
    fun crc8(data: ByteArray, from: Int = 0, until: Int = data.size): Int {
        val lo = from.coerceIn(0, data.size)
        val hi = until.coerceIn(lo, data.size)
        var c = 0
        for (i in lo until hi) {
            c = c xor (data[i].toInt() and 0xFF)
            repeat(8) {
                c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF
            }
        }
        return c and 0xFF
    }

    /** CRC-32/IEEE（与 `java.util.zip.CRC32` 同值）—— legacy 族凭据校验会用到。 */
    fun crc32(data: ByteArray, until: Int = data.size): Long {
        val hi = until.coerceIn(0, data.size)
        var crc = 0xFFFFFFFFL
        for (i in 0 until hi) {
            crc = crc xor (data[i].toLong() and 0xFF)
            repeat(8) {
                crc = if (crc and 1L != 0L) (crc shr 1) xor 0xEDB88320L else crc shr 1
            }
        }
        return (crc xor 0xFFFFFFFFL) and 0xFFFFFFFFL
    }

    // ───────────────────────── 密钥派生 / 密封 ─────────────────────────

    /**
     * 会话密钥派生。
     *
     * @param dkHex 云端下发的 dk（hex，通常 32 字符 / 16 字节；长度不硬性限制）
     * @param carRandom8 车机在随机数应答里给的 8 字节
     * @param appRandom8 我们自己在 AppRnd 帧里发的 8 字节
     */
    fun deriveKeys(dkHex: String, carRandom8: ByteArray, appRandom8: ByteArray): SessionKeys? {
        if (carRandom8.size != 8 || appRandom8.size != 8) return null
        val dk = hexToBytes(dkHex) ?: return null
        if (dk.isEmpty()) return null
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(dk)
            md.update(carRandom8)
            md.update(appRandom8)
            val h = md.digest()
            SessionKeys(h.copyOfRange(0, 16), h.copyOfRange(16, 32))
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * AES-CMAC（SP 800-38B）单块，取前 4 字节。
     *
     * 只处理 msg ≤ 16 字节 —— 协议里 DATA 固定 12 字节，多出来的复杂度不会用到，
     * 写全反而给了"长度不对也能跑"的错觉。
     */
    fun cmac4(ck: ByteArray, msg: ByteArray): ByteArray? {
        if (ck.size != 16 || msg.size > 16) return null
        return try {
            val l = aesEcb(ck, ByteArray(16))
            var k1 = shiftLeftOne(l)
            if ((l[0].toInt() and 0x80) != 0) k1[15] = (k1[15].toInt() xor 0x87).toByte()
            var k2 = shiftLeftOne(k1)
            if ((k1[0].toInt() and 0x80) != 0) k2[15] = (k2[15].toInt() xor 0x87).toByte()
            val m = if (msg.size == 16) {
                xor16(msg, k1)
            } else {
                val pad = ByteArray(16)
                System.arraycopy(msg, 0, pad, 0, msg.size)
                pad[msg.size] = 0x80.toByte()
                xor16(pad, k2)
            }
            aesEcb(ck, m).copyOfRange(0, 4)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 把 12 字节 DATA 封成 20 字节整帧（认证 / 控车 / 订阅 共用）。
     *
     * @param data12 必须正好 12 字节（不足由调用方补 0xFF，与官方 `mp.d()` 一致）
     * @return 20B `5B B5 ‖ 密文16 ‖ F5 FA`；输入不合法返回 null
     */
    fun seal(dkHex: String, carRandom8: ByteArray, appRandom8: ByteArray, data12: ByteArray): ByteArray? {
        if (data12.size != 12) return null
        val keys = deriveKeys(dkHex, carRandom8, appRandom8) ?: return null
        return try {
            val mac = cmac4(keys.ck, data12) ?: return null
            val plain = ByteArray(16)
            System.arraycopy(data12, 0, plain, 0, 12)
            System.arraycopy(mac, 0, plain, 12, 4)
            val iv = ByteArray(16)
            System.arraycopy(carRandom8, 0, iv, 0, 8)
            System.arraycopy(appRandom8, 0, iv, 8, 8)
            val cipher = aesEcb(keys.sk, xor16(plain, iv))
            val frame = ByteArray(20)
            frame[0] = 0x5B
            frame[1] = 0xB5.toByte()
            System.arraycopy(cipher, 0, frame, 2, 16)
            frame[18] = 0xF5.toByte()
            frame[19] = 0xFA.toByte()
            frame
        } catch (_: Throwable) {
            null
        }
    }

    // ───────────────────────── 内部 ─────────────────────────

    private fun aesEcb(key: ByteArray, block: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return c.doFinal(block)
    }

    private fun xor16(a: ByteArray, b: ByteArray): ByteArray {
        val o = ByteArray(16)
        for (i in 0 until 16) o[i] = (a[i].toInt() xor b[i].toInt()).toByte()
        return o
    }

    /** 大端整体左移 1 位（CMAC 的 K1/K2 生成用）。 */
    private fun shiftLeftOne(src: ByteArray): ByteArray {
        val o = ByteArray(16)
        var carry = 0
        for (i in 15 downTo 0) {
            val v = src[i].toInt() and 0xFF
            o[i] = ((v shl 1) or carry).toByte()
            carry = (v ushr 7) and 0x01
        }
        return o
    }
}
