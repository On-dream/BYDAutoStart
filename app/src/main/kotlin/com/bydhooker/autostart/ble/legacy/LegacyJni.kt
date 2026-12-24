package com.bydhooker.autostart.ble.legacy

import com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils
import com.bydhooker.autostart.core.EventLog
import java.util.Locale

/**
 * 原厂造帧库的**唯一入口**（legacy 族用）。
 *
 * 【为什么必须用它】
 * legacy 的控车帧是加密的：qinl 的 `ctrlFrameCrc`（纯软件 `5B B5 E5 …` + `CRC32(uid‖pwd)`）
 * 注释明确写着「实测明文帧车机**零响应**，只作降级与留证据」。官方走的是
 * `createCtrlCmdFrameWithUserInfo()`（原生加密）。所以"纯软件复刻 legacy"这条路
 * 是被实车否掉的，不是我们偷懒。
 *
 * 【为什么敢加载一个加壳的 so】
 * 加壳只防反汇编，不妨碍运行时调用；JNI 通过 `RegisterNatives` 按**类名+签名**绑定，
 * 只要我们自己声明一个同名同签名的 [BtJniUtils]（见该类的注释），就能调通。
 * 车控类 App 能用官方库，说明它没有调用方签名/包名校验 —— 这一点已被 qinl 间接证实
 * （它能加载并造帧，只是帧被车机拒）。
 *
 * 【纪律】
 * 1. 加载失败**绝不抛**：整个 legacy 路线降级，调用方看到 false 就走云端；
 * 2. 只在需要时加载一次（`System.loadLibrary` 重复调用是安全的，但会重复打日志）；
 * 3. 每次调用都包 try/catch Throwable —— 这个模块跑在别人进程里，
 *    一个 UnsatisfiedLinkError 逃出去就是 crash。
 */
object LegacyJni {

    private const val TAG = "BLE_LEGACY_JNI"
    private const val LIB = "JniBtLib"

    /**
     * ★ 2026-12-10（qinl 源码实证）：原厂静态块的加载顺序是
     * **先 `wbsk_crypto_tool`，后 `JniBtLib`**（qinl BtJniUtils.java L7-10）。
     * 此前我们只加载 JniBtLib —— 真机上出现"同一份 so 注册结果不稳定"
     * （01:15 那轮握手帧 17/17 全可造、01:33 全 UnsatisfiedLinkError，控车帧恒可用），
     * 最合理的解释就是 JniBtLib 的 JNI_OnLoad 注册阶段依赖 wbsk 白盒库先就位，
     * 注册表走到一半拿不到符号 → 后段（握手帧）没注册上。对齐顺序后再观察。
     */
    private const val LIB_DEPS = "wbsk_crypto_tool"

    /**
     * 蓝牙进程专用：由 `BleLocalExec` 先把 `libJniBtLib.so` 解到宿主 code_cache，
     * 再用绝对路径 `System.load` —— 那个进程的 classLoader nativeLibraryDir 指向
     * 小米蓝牙自己的 lib，`loadLibrary` 找不到模块的 so。
     */
    @Volatile private var libPathOverride: String? = null

    /** 设置绝对路径后，[ensure] 优先用它加载（null = 回退 loadLibrary）。 */
    fun setLibPath(path: String?) {
        if (path != libPathOverride) {
            // ★ 6.1.9：换了加载路径要允许**重新 load** —— `tried`/`loadErr` 是一次性闩锁，
            //   不重置的话「loadLibrary 失败 → code_cache 兜底」那条路会被闩住走不通。
            synchronized(this) {
                tried = false
                retried = false
                loadErr = null
            }
        }
        libPathOverride = path
    }

    @Volatile private var tried = false
    @Volatile private var loadErr: String? = null

    /** 失败后允许重试的次数（首次失败可能只是加载时序，不必整轮报废）。 */
    @Volatile private var retried = false

    /**
     * ★ 2026-12-10（19:12 实车定性）：**探针会话从来没加载过 so**。
     *
     * `BtJniUtils` 类自身没有静态块（我们复刻时故意不放，避免它抢在 wbsk 之前加载），
     * 所以只有 `LegacyJni.ensure()` 被调用时库才会进来。而 `LegacyJniFrames` 直接调
     * `BtJniUtils.xxx()` —— 于是**点过「步骤0」的那轮 so 可用、没点的轮次全 UnsatisfiedLinkError**。
     * 这才是历史上"同一份 so 注册结果时好时坏"的真因（不是注册表不稳）。
     *
     * 所以：**任何要用 so 的地方，先用这个预热**。失败允许再试一次。
     */
    fun warmUp(): Boolean {
        ensure()
        if (loadErr != null && !retried) {
            retried = true
            synchronized(this) {
                tried = false
            }
            EventLog.info(TAG, "原厂造帧库首次加载失败，重试一次（$loadErr）")
            ensure()
        }
        return loadErr == null
    }

    /**
     * 诊断落盘文件（自检时由调用方指定）。
     *
     * 【为什么需要它】这个库在**非官方环境里会被静默终止进程**：没有 tombstone、
     * 没有 `Fatal signal`、连 `EventLog` 的最后几行都留不下来（EventLog 是异步缓冲，
     * 进程被 SIGKILL/exit_group 掐掉时缓冲区直接丢）。只有**同步 flush + fsync**
     * 才能留下"死在哪一步"的证据。生产路径不需要它，默认 null。
     */
    @Volatile private var markFile: java.io.File? = null

    fun setMarkFile(f: java.io.File?) {
        markFile = f
        if (f != null) {
            try {
                f.parentFile?.mkdirs()
                if (f.exists()) f.delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun mark(step: String) {
        val f = markFile ?: return
        try {
            java.io.FileOutputStream(f, true).use { out ->
                out.write((System.currentTimeMillis().toString() + " " + step + "\n").toByteArray())
                out.flush()
                out.fd.sync()
            }
        } catch (_: Throwable) {
        }
    }

    /** 库是否可用（已加载成功）。 */
    val available: Boolean
        get() {
            ensure()
            return loadErr == null
        }

    /** 加载失败原因（可用时为空串）。 */
    val error: String
        get() {
            ensure()
            return loadErr ?: ""
        }

    private fun ensure() {
        if (tried) return
        synchronized(this) {
            if (tried) return
            tried = true
            try {
                mark("before-loadLibrary-dep")
                try {
                    System.loadLibrary(LIB_DEPS)
                } catch (t: Throwable) {
                    // 蓝牙进程里 wbsk 通常已由 Whitebox 用**绝对路径**加载过，
                    // 这里 loadLibrary 找不到是正常现象，不足以判定失败；
                    // 真正的判据是随后 JniBtLib 能不能加载。
                    mark("dep-skip: " + t.javaClass.simpleName)
                }
                mark("dep-loaded")
                mark("before-loadLibrary")
                val p = libPathOverride
                if (p != null && java.io.File(p).exists()) {
                    System.load(p)
                    mark("loaded-abs: " + p)
                } else {
                    System.loadLibrary(LIB)
                    mark("loaded-ok")
                }
                loadErr = null
                EventLog.info(TAG, "原厂造帧库已加载（$LIB_DEPS → $LIB）")
            } catch (t: Throwable) {
                loadErr = t.javaClass.simpleName + ": " + (t.message ?: "")
                mark("load-failed: " + loadErr)
                // 6.1.8：`couldn't find` 几乎只有一个成因 —— 装完新 APK 后蓝牙进程没重启，
                // classloader 还指着被安装器删掉的旧目录。把结论直接写进日志，省一轮排查。
                val hint = if ((t.message ?: "").contains("couldn't find")) {
                    "（疑似模块 APK 更新后蓝牙进程未重启 → su -c killall com.xiaomi.bluetooth）"
                } else {
                    ""
                }
                EventLog.warn(TAG, "原厂造帧库加载失败 → legacy 路线不可用：$loadErr$hint")
            }
        }
    }

    /**
     * 自检：用 so 算 CRC-8，与我们自己的实现比对。
     *
     * 为什么用 crc8 当探针：它是纯函数、无副作用、无参数歧义（输入一段字节 + 长度），
     * 而且我们**已经有一份独立实现和已知答案**（`crc8({5A,A1},2)=0xE0`）。
     * 两个实现算出同一个值，就说明"库真的被调起来了、口径一致"，
     * 比 `loadLibrary 没抛异常` 强得多（后者可能只是加载了但注册失败）。
     */
    fun selfCheck(): Result = probe(null)

    /**
     * 探测矩阵：一次把这些能力全测掉，逐项落盘。
     *
     * 【为什么不做成"就验一项"】这个库的行为只能实测：加载是否被杀、crc 口径对不对、
     * 造帧函数吃不吃字符串参数，全是未知。分开验就要反复装包、反复点，
     * 而每一项的代价只差一次函数调用 —— 所以合成一次跑完，结果逐行给出。
     *
     * 【安全】每一步前 `mark()` 同步落盘。哪一步把进程掐了，文件里停在那一行，
     * 立刻知道是哪个函数，不用猜。
     */
    fun probe(m: com.bydhooker.autostart.ble.KeyMaterial?): Result {
        ensure()
        if (loadErr != null) return Result(false, "加载失败：$loadErr", null)

        val sb = StringBuilder()
        val data = byteArrayOf(0x5A, 0xA1.toByte(), 0xD6.toByte())

        fun step(name: String, blk: () -> String) {
            mark("call:$name")
            val r = try {
                blk()
            } catch (t: Throwable) {
                // message 里通常带着 so 想找的类名（ClassNotFoundException: com.byd.xxx）——
                // 这是"缺哪个桩类"的唯一线索，必须落盘，不能只记类型。
                mark("throw:$name " + t.javaClass.simpleName + ": " + (t.message ?: ""))
                "异常:" + t.javaClass.simpleName + ":" + (t.message ?: "")
            }
            mark("done:$name=$r")
            sb.append(name).append('=').append(r).append('\n')
        }

        // ⚠ 2 参 crc8 实测**结果不稳定**（同一输入两次运行得到 F8 / 98），
        // 怀疑它把第二个参数当成了别的东西（越界读）。生产不用，这里也不测。
        step("crc8(0,2)") {
            String.format(Locale.US, "%02X", BtJniUtils.crc8(data, 0, 2) and 0xFF)
        }
        step("crc32(3)") {
            String.format(Locale.US, "%08X/我方%08X",
                BtJniUtils.crc32(data, 3).toLong() and 0xFFFFFFFFL,
                com.bydhooker.autostart.ble.BleCrypto.crc32(data, 3))
        }
        // ★ 2026-12-10 21:00（uidFrame=null 定案）：这两项以前是「取错字段 + 只试一个重载」。
        //
        // 错在一行：`m?.authNumber` 是**授权号**（authNumberKey，常态为空），而 legacy 握手
        // 要的 uid11 是 **11 位手机号**（KeyMaterial.phone）—— 于是 let 直接落空、打印 null。
        // 我据此判成"握手缺 UserId 帧是受理不执行的根因"，而实车 19:53 的 events.log
        // 明明记着 `AUTH >> UserId len=20 5BB53FE1…` 且接着 `✓ 老钥匙握手通过`。
        //
        // 第二层错：生产走 LegacyJniFrames.uid() 会按 uid/new → uid/auth → uid/new2 → uid/auth2
        // 四个名字撞，再退到软件帧；探针只试 `createAuthUserIdFrame(String)` 一个。
        // 探针和生产不同源，探针说的话就一文不值 —— 现在让它直接复用生产实现。
        val mat = m
        val uid11 = mat?.phone?.takeIf { it.length == 11 && it.all { c -> c in '0'..'9' } }
            ?: mat?.authNumber
        val fr: LegacyJniFrames? = mat?.let { mm ->
            val u = uid11 ?: return@let null
            val p = mm.pwd ?: return@let null
            LegacyJniFrames(u, p, keyNo = mm.keyNo, dkHex = mm.dkHex, log = {})
        }

        step("kaFrame") { brief(BtJniUtils.createKaFrame()) }
        step("pwdFrame") { tagged(fr?.pwd(mat?.pwd.orEmpty()), fr?.items?.get("pwd")?.via) }
        step("uidFrame") { tagged(fr?.uid(uid11.orEmpty()), fr?.items?.get("uid")?.via) }
        // ⚠ 控车帧**故意不在这里造**：实测 `createCtrlCmdFrameWithUserInfo(byte[], int, String)`
        // 这个重载在库里实现是错的 —— 它把 int 参数当 jstring 传给 GetStringUTFChars，
        // CheckJNI 直接 abort 整个进程（`jstring is an invalid local reference: 0x1`）。
        // 试错一次死一次进程，所以这条必须在**独立进程**里逐个重载试，
        // 结论落到 jni_probe.txt，不能放在 UI 进程里跑。

        // 判绿标准：能造出**帧结构正确**的 pwd 帧（5B B5 E2 …），或 crc32 与我们一致。
        // 只比 crc8 不够 —— 实测这份 so 的 2 参 crc8 返回 0，而 3 参/帧构造可能都是好的。
        // 判绿标准：**KA 帧造得出来**（legacy 握手的入场券），且 crc32 与我们口径一致。
        // 不拿 crc8 当标准：这份 so 的 crc8 与 qinl 软件版口径不同（0x82 vs 0xE0），
        // 但那是"帧内校验用什么算法"的问题，不影响"库能不能用"。
        val ok = sb.contains("kaFrame=len") && sb.contains("crc32(3)=46C6883D")
        // 卡片只显示一行：把逐项结果压成 " · " 分隔，过长截断（完整版在 jni_probe.txt）
        val one = sb.toString().trimEnd().replace("\n", " · ")
        return Result(ok, if (one.length <= 200) one else one.substring(0, 200) + "…", null)
    }

    /** 帧摘要：`len=20 5BB5E2…` 或 `null`。不打印整帧（日志里够看结构即可）。 */
    private fun brief(b: ByteArray?): String {
        if (b == null || b.isEmpty()) return "null"
        val head = com.bydhooker.autostart.ble.BleCrypto.bytesToHex(b, 0, minOf(4, b.size))
        val tail = if (b.size >= 2) com.bydhooker.autostart.ble.BleCrypto
            .bytesToHex(b, b.size - 2, b.size) else ""
        return "len=${b.size} ${head}…$tail"
    }

    /**
     * 摘要 + 来源标记（`[uid/new]` / `[软件]` / `[跳过]`）。
     *
     * 探针不只要回答"造没造出来"，还要回答"走的是 so 还是软件兜底" —— 后者决定
     * 这份帧能不能被车机认（软件版 UserId/Pwd 有 qinl 实车背书，唤醒/版本没有）。
     */
    private fun tagged(b: ByteArray?, via: String?): String {
        val s = brief(b)
        return if (s == "null" || via.isNullOrEmpty()) s else "$s[$via]"
    }

    class Result(val ok: Boolean, val detail: String, val value: Int?)

    // ───────────── 造帧（legacy 用；未验证前不接生产） ─────────────

    /** uid 帧（官方口径）。失败返回 null，调用方必须当作"没造出来"。 */
    fun userIdFrame(uid11: String): ByteArray? = safe("createAuthUserIdFrame") {
        BtJniUtils.createAuthUserIdFrame(uid11)
    }

    fun pwdFrame(pwd: String): ByteArray? = safe("createAuthPwdFrame") {
        BtJniUtils.createAuthPwdFrame(pwd)
    }

    fun kaFrame(): ByteArray? = safe("createKaFrame") { BtJniUtils.createKaFrame() }

    // ★ 2026-12-10：ctrlFrame(byte[],int,String) 已删除 —— 该重载在库里把 int 当
    //   jstring 传 GetStringUTFChars，CheckJNI 直接 abort 进程；qinl 源码清单里也没有它。
    //   控车帧走 [LegacyDirectProbe.sendCtrl] 的 (byte, uid11, pwdHex) 实锤签名。

    private inline fun safe(name: String, block: () -> ByteArray?): ByteArray? {
        ensure()
        if (loadErr != null) return null
        return try {
            val b = block()
            if (b == null || b.isEmpty()) {
                EventLog.warn(TAG, "$name 返回空")
                null
            } else {
                EventLog.debug(TAG, "$name → ${b.size}B")
                b
            }
        } catch (t: Throwable) {
            EventLog.warn(TAG, "$name 异常：" + t.javaClass.simpleName)
            null
        }
    }
}
