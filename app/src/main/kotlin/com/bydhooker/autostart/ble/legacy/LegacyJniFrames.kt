package com.bydhooker.autostart.ble.legacy

import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils

/**
 * [LegacyAuthFsm.Frames] 的**真实现**：全部造帧/解析只走原厂 so，逐项可用性报告。
 *
 * 【6.1.13（2026-12-15 用户拍板）：**删除所有软件兜底帧**】
 * 软件帧车机不认（版本帧 ver=-1、明文控车帧零响应），留着只会掩盖 so 故障 ——
 * 12-15 早晨 so 因 release 缺 SignCheck 全挂，日志里却一路"软件版本帧有回应"，
 * 让人误以为握手在正常走。现在 so 造不出来就是 null（FSM 立刻判握手失败），
 * 不再发任何无背书的替代帧。
 *
 * 【纪律】
 * 1. **每个造帧函数单独 try/catch**：一个重载失败只换下一个重载/判这一项不可用，不拖垮整条链；
 * 2. 失败日志必须带**异常 message**（native 的 ClassNotFoundException message 里就写着缺哪个类），
 *    只打 simpleName 会把根因吞掉（12-15 排查实证）；
 * 3. 应答码与解析函数同样只用 so（软件没有这套常量）。
 */
class LegacyJniFrames(
    private val uid11: String,
    private val pwd: String,
    /**
     * keyNo：仅保留字段（原 KA 软件帧用；6.1.13 起软兜底已删，so 的 KA 帧自带 keyNo）。
     * 留着是为了不破坏调用方签名与探针导出。
     */
    @Suppress("unused")
    private val keyNo: Int = 0,
    /**
     * 会话密钥种子（32 位 hex）。**只有 DK 族才有**；legacy 族云端不给，恒为 null。
     * 它唯一的用途是 [checkIkey] —— legacy 下没有就跳过，详见该方法注释。
     */
    private val dkHex: String? = null,
    private val log: (String) -> Unit = {},
) : LegacyAuthFsm.Frames {

    /**
     * ★ 2026-12-10（19:12 实车定性）：**会话开始就把库拉起来**。
     *
     * 此前这里直接调 `BtJniUtils.xxx()`，而该类的静态加载在我们这边是空的
     * （见 `LegacyJni` 注释）——只有点过「步骤0」的轮次 so 才在进程里，
     * 于是出现"同一份 so 时好时坏"的假象。现在构造即预热，结果落 items。
     */
    private val soOk: Boolean by lazy {
        LegacyJni.warmUp().also { ok ->
            note(
                "soLoad",
                if (ok) "so" else "不可用",
                if (ok) "wbsk→JniBtLib 已加载" else LegacyJni.error,
            )
        }
    }

    /**
     * 每类帧上次撞成功的重载下标（避免每帧都重新试 4 个名字、也避免日志刷屏）。
     * 换会话重建对象时自然重置。
     */
    private val chosen = HashMap<String, Int>()

    class Item(val name: String, val via: String, val detail: String) {
        override fun toString(): String = "$name=$via($detail)"
    }

    /** 每项的实际来源（so / 软件 / 不可用），探针导出用。 */
    val items = LinkedHashMap<String, Item>()

    private fun note(name: String, via: String, detail: String): Item {
        val it = Item(name, via, detail)
        items[name] = it
        log("FRAME/$name → $via $detail")
        return it
    }

    // ───────────── 造帧：只用原厂 so（6.1.13 起无软件兜底） ─────────────

    /**
     * 异常摘要：`类名: message`（截 140 字符）。
     *
     * ★ 2026-12-15：native 的 `ClassNotFoundException` 的 message 就是它 `FindClass` 想找的
     *   类名（如 `com.byd.ble.channel.utils.SignCheck`）——只打 simpleName 等于把根因扔掉。
     */
    private fun errText(t: Throwable): String {
        val m = t.message
        val s = if (m.isNullOrEmpty()) t.javaClass.simpleName else t.javaClass.simpleName + ": " + m
        return if (s.length <= 140) s else s.substring(0, 140) + "…"
    }

    /**
     * 握手前置（qinl 3.14.79 实证序列的第一步）：
     * `setBluetoothVersion(getBleProtocol()) + clearVerifyCode()`。
     * legacy 用标准协议 getBleProtocol()（取不到时兜底 1，qinl 历史硬编码值）。
     */
    override fun prepare(): Boolean {
        // so 不可用时不打一串 UnsatisfiedLinkError 噪音：直接说明"本会话无前置"。
        if (!soOk) {
            note("prepare", "跳过", "so 不可用 → 无前置调用")
            return false
        }
        var ok = true
        try {
            val proto = BtJniUtils.getBleProtocol()
            note("bleProtocol", "so", "=$proto")
            val r = BtJniUtils.setBluetoothVersion(proto)
            note("setBluetoothVersion", "so", "proto=$proto → $r")
        } catch (t: Throwable) {
            ok = false
            note("setBluetoothVersion", "so失败", errText(t))
        }
        try {
            BtJniUtils.clearVerifyCode()
            note("clearVerifyCode", "so", "ok")
        } catch (t: Throwable) {
            ok = false
            note("clearVerifyCode", "so失败", errText(t))
        }
        return ok
    }

    private fun soFrame(name: String, f: () -> ByteArray?): ByteArray? = try {
        val b = f()
        if (b == null || b.isEmpty()) {
            note(name, "so", "返回空")
            null
        } else {
            note(name, "so", "len=${b.size} " + LegacyFrames.hexOf(b.copyOfRange(0, minOf(4, b.size))) + "…")
            b
        }
    } catch (t: Throwable) {
        note(name, "so失败", errText(t))
        null
    }

    /**
     * 合法 legacy 帧：以 `F5 FA` 收尾。
     *
     * ★ 19:25 实车修正：**不能限定 20 字节**。原厂唤醒帧是 7 字节
     * `5A A5 D5 00 00 F5 FA`（qinl 实车一直是这个），我们原来的 `size == 20`
     * 把它判成"结构不符"丢掉、改发 20B 软件帧 —— 车机的唤醒状态机就没被正确叫醒，
     * 后面虽然版本/KA/认证都能走（宽容），但控车执行被拒（严格）。
     * 所以只认尾标，长度交给 so 自己决定。
     */
    private fun looksFrame(b: ByteArray?): Boolean =
        b != null && b.size >= 5 &&
            b[b.size - 2] == 0xF5.toByte() && b[b.size - 1] == 0xFA.toByte()

    /**
     * **撞重载**：同一个语义在这份 so 里可能只注册了其中一部分名字
     * （实证：`createUserIdFrame(String)` 未注册、`createAuthPwdFrame(String)` 可用，
     * 而两者在 qinl 的不同构建里正好对调）。所以不猜，逐个试，
     * 拿到第一个结构合法的 20B 帧就锁定它，后续同语义帧直接复用它。
     *
     * 每个失败的名字也会落一条 items —— 这就是"这份 so 到底注册了什么"的现场证据。
     */
    private fun firstFrame(
        key: String,
        attempts: List<Pair<String, () -> ByteArray?>>,
    ): ByteArray? {
        if (!soOk) return null
        val last = chosen[key]
        val order = if (last != null) listOf(last) + attempts.indices.filter { it != last }
        else attempts.indices.toList()
        for (i in order) {
            val (name, f) = attempts[i]
            val b = try {
                f()
            } catch (t: Throwable) {
                note(name, "so失败", errText(t))
                null
            }
            when {
                b == null || b.isEmpty() -> {
                    if (i != last) note(name, "so", "返回空")
                    null
                }
                !looksFrame(b) -> {
                    if (i != last) note(name, "so", "结构不符 len=${b.size} " + LegacyFrames.hexOf(b))
                    null
                }
                else -> {
                    // 撞中了：只在首次（或换了重载）时记一行，避免每帧刷屏
                    if (chosen[key] != i) {
                        chosen[key] = i
                        note(name, "so", "len=${b.size} " + LegacyFrames.hexOf(b.copyOfRange(0, 4)) + "…（已锁定此重载）")
                    }
                    return b
                }
            }
        }
        return null
    }

    override fun wake(): ByteArray? =
        firstFrame("wake", listOf("wake" to { BtJniUtils.createWakeUpFrame() }))

    override fun version(): ByteArray? =
        firstFrame("version", listOf("version" to { BtJniUtils.createVersionFrame() }))

    override fun ka(): ByteArray? {
        // qinl 3.14.79 实锤：老钥匙握手链路用三参版 `createKaFrame(0,0,0)`；
        // 无参版只是探测备胎。两个名字都要试（多声明没注册的名字只是调不通）。
        return firstFrame(
            "ka",
            listOf(
                "ka3" to { BtJniUtils.createKaFrame(0, 0, 0) },
                "ka" to { BtJniUtils.createKaFrame() },
            ),
        )
    }

    override fun uid(phone: String): ByteArray? =
        // ★ 19:12 实车：`createUserIdFrame(String)` 在本 so 上未注册（UnsatisfiedLinkError），
        //   而 qinl 运行路径写的正是它 —— 说明 qinl 自己也是靠多名字撞的。
        //   顺序：qinl 运行路径名 → 旧命名 → 其它重载，撞中即锁定。
        firstFrame(
            "uid",
            listOf(
                "uid/new" to { BtJniUtils.createUserIdFrame(phone) },
                "uid/auth" to { BtJniUtils.createAuthUserIdFrame(phone) },
                "uid/new2" to { BtJniUtils.createUserIdFrame(phone, 0) },
                "uid/auth2" to { BtJniUtils.createAuthUserIdFrame(phone, 0) },
            ),
        )

    override fun pwd(pwd: String): ByteArray? =
        firstFrame(
            "pwd",
            listOf(
                "pwd/new" to { BtJniUtils.createPwdFrame(pwd) },
                "pwd/auth" to { BtJniUtils.createAuthPwdFrame(pwd) },
            ),
        )

    // ───────────── 应答码与解析（只用 so） ─────────────

    override fun respType(payload: ByteArray): Int = soInt("respType") {
        BtJniUtils.parseRespTypeCodeResult(payload).toInt()
    } ?: payload[0].toInt() and 0xFF

    override fun parseVersion(payload: ByteArray): Int = soInt("parseVersion") {
        BtJniUtils.parseVersion(payload)
    } ?: -1

    override fun parseG2(payload: ByteArray): Int = soInt("parseG2") {
        BtJniUtils.parseG2(payload)
    } ?: -1

    override fun parseVerifyCode(payload: ByteArray): Int = soInt("parseVerify") {
        BtJniUtils.parseVerifyCode(payload)
    } ?: -1

    override fun respCtrlType(payload: ByteArray): Int = soInt("respCtrl") {
        BtJniUtils.parseRespCtrlCodeResult(payload).toInt()
    } ?: payload[0].toInt() and 0xFF

    override fun authPass(payload: ByteArray): Int = soInt("authPass") {
        BtJniUtils.isUserInfoAuthPass(payload)
    } ?: -1

    override fun setSocG2(g2: Int) {
        try {
            BtJniUtils.setSocG2(g2)
            note("setSocG2", "so", "g2=$g2")
        } catch (t: Throwable) {
            note("setSocG2", "so失败", errText(t))
        }
    }

    /**
     * 钥匙合法性校验 —— qinl 里是 `checkIkeyValid(String dk, String pwd, int crc)`。
     *
     * ★ 2026-12-10 21:00（查 uidFrame=null 时顺带发现的）：**第一个参数是 dk，不是手机号。**
     *   此前这里把 `phone` 塞进 dk 位，于是实测恒返回 1（不通过），而 qinl 的记录是
     *   「真实扫码钥匙恒返回 0」。虽然调用方只记录不拦截，但拿错的参数去调 so
     *   会污染它内部的 verify 状态 —— 而我们现在正卡在「帧造得出、车机也解得开回显、
     *   就是不执行」这种最难查的表现上，不敢再赌这个调用无副作用。
     *
     * 而且 qinl 3.26.116 **全源码里这个函数只有声明、没有任何调用点** ——
     * 老钥匙链路根本不做这步校验。所以 legacy 无 dk 时直接返回 0（=通过），
     * 不再拿 phone 顶替；只有 DK 族（真有 32 位 dk）才真的调 so。
     */
    override fun checkIkey(phone: String, pwd: String, verify: Int): Int {
        val dk = dkHex
        if (dk.isNullOrBlank() || dk.length != 32) {
            note("checkIkey", "跳过", "legacy 无 dk（qinl 无调用点）→ 不拿 phone 顶替")
            return 0
        }
        return soInt("checkIkey") {
            BtJniUtils.checkIkeyValid(dk, pwd, verify)
        } ?: -1000
    }

    override fun expectVersionCode(): Int = soInt("codeVer") {
        BtJniUtils.getBtResponseCodeVersion().toInt()
    } ?: 0x22

    override fun expectKaCode(): Int = soInt("codeKa") {
        BtJniUtils.getBtResponseCodeKA().toInt()
    } ?: 0x20

    override fun expectUserInfoCode(): Int = soInt("codeUserInfo") {
        BtJniUtils.getBtResponseCodeBtKeyUserInfo().toInt()
    } ?: 0x21

    override fun expectPwdCheckCode(): Int = soInt("codePwdCheck") {
        BtJniUtils.getBtReqCodePwdCheck().toInt()
    } ?: 0x07

    private inline fun soInt(name: String, f: () -> Int): Int? {
        if (!soOk) return null
        return try {
            val v = f()
            if (!items.containsKey(name)) note(name, "so", "=$v")
            v
        } catch (t: Throwable) {
            if (!items.containsKey(name)) note(name, "so失败", errText(t))
            null
        }
    }

    /** 一行摘要（探针导出）。 */
    fun summary(): String = items.values.joinToString(" · ") { it.toString() }

    companion object {
        private const val TAG = "BLE_LEGACY_FRAMES"
    }
}
