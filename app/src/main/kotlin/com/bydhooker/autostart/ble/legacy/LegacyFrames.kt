package com.bydhooker.autostart.ble.legacy

import com.bydhooker.autostart.ble.BleCrypto

/**
 * 老钥匙的**纯软件**帧（抄自 qinl `LegacyBleFrames.kt`，那份是从官方 `BydKeyFrame` 原样抄回）。
 *
 * 【为什么还需要软件帧】so 的 `createPwdFrame` 造出来的是**密文**帧（头 `5B B5 C0…`），
 * 而车机认的明文帧是 `5B B5 E2…` —— qinl 的原话：「官方密文帧解密后 = 这套明文帧，逐字节一致」。
 * 也就是说这套软件帧是**官方密文的明文形态**，可当"可比对基线"，
 * 也能在 so 不可用时降级用。
 *
 * 【格式】
 * - UserId：`5B B5 E1 ‖ uid11(11B) ‖ FF FF FF ‖ crc8(frame[0..16]) ‖ F5 FA`
 * - Pwd　 ：`5B B5 E2 ‖ pwd14(14B)          ‖ crc8(frame[0..16]) ‖ F5 FA`
 *
 * ⚠ CRC-8 是 poly=0x07 / init=0x00（= 我们 [BleCrypto.crc8] 的口径）。
 * 原厂 so 的 `crc8(byte[],int,int)` 对同一输入给的是 **0x82** 而不是 0xE0 ——
 * 两者不是同一个算法；legacy 帧用哪一套，只能实车验（P3/P4 的产出）。
 */
object LegacyFrames {

    /** `5B B5 E1 ‖ uid11 ‖ FFFFFF ‖ crc8 ‖ F5 FA` */
    fun userIdFrame(uid11: String): ByteArray {
        val u = uid11.toByteArray(Charsets.UTF_8)
        val b = ByteArray(20)
        b[0] = 0x5B
        b[1] = 0xB5.toByte()
        b[2] = 0xE1.toByte()
        System.arraycopy(u, 0, b, 3, minOf(11, u.size))
        for (i in 14..16) b[i] = 0xFF.toByte()
        b[17] = BleCrypto.crc8(b, 0, 16).toByte()
        b[18] = 0xF5.toByte()
        b[19] = 0xFA.toByte()
        return b
    }

    /** `5B B5 E2 ‖ pwd14 ‖ crc8 ‖ F5 FA`（pwd14 = 14 字节 hex 解出来的字节） */
    fun pwdFrame(pwd14: ByteArray): ByteArray {
        val b = ByteArray(20)
        b[0] = 0x5B
        b[1] = 0xB5.toByte()
        b[2] = 0xE2.toByte()
        System.arraycopy(pwd14, 0, b, 3, minOf(14, pwd14.size))
        b[17] = BleCrypto.crc8(b, 0, 16).toByte()
        b[18] = 0xF5.toByte()
        b[19] = 0xFA.toByte()
        return b
    }

    /**
     * 纯软件**控车**帧：`5B B5 E5 cmd seqHi seqLo (cmd==3?00:FF) FF×6 ‖ CRC32BE(uid11‖pwd14) ‖ crc8 ‖ F5 FA`
     *
     * ⚠ **车机对明文控车帧零响应**（qinl 实测），只作降级与比对基线，
     * 正式下发必须用 so 的密文帧（`createCtrlCmdFrameWithUserInfo(byte, String, String)`）。
     */
    fun ctrlFrameCrc(cmd: Int, seq: Int, uid11: String, pwd14: ByteArray): ByteArray {
        val b = ByteArray(20)
        b[0] = 0x5B
        b[1] = 0xB5.toByte()
        b[2] = 0xE5.toByte()
        b[3] = cmd.toByte()
        b[4] = ((seq shr 8) and 0xFF).toByte()
        b[5] = (seq and 0xFF).toByte()
        b[6] = if (cmd == 3) 0x00 else 0xFF.toByte()
        for (i in 7..12) b[i] = 0xFF.toByte()
        val ident = uid11.toByteArray(Charsets.UTF_8) + pwd14
        val c32 = BleCrypto.crc32(ident)
        b[13] = ((c32 shr 24) and 0xFF).toByte()
        b[14] = ((c32 shr 16) and 0xFF).toByte()
        b[15] = ((c32 shr 8) and 0xFF).toByte()
        b[16] = (c32 and 0xFF).toByte()
        b[17] = BleCrypto.crc8(b, 0, 16).toByte()
        b[18] = 0xF5.toByte()
        b[19] = 0xFA.toByte()
        return b
    }

    fun hexOf(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append(String.format(java.util.Locale.US, "%02X", x.toInt() and 0xFF))
        return sb.toString()
    }
}
