package com.bydhooker.autostart.core

import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 车况响应体落盘 —— **只服务模块 App 自身的「获取车况」按钮**（2026-12-05）。
 *
 * ## 为什么只给模块 App
 *
 * 12-04 那天蓝牙进程 222 次车况里 **152 次门/锁/powerGear 全为 `null`**、46 次 `time=0`，
 * 而 `rtRequest` / `rtResult` 的失败分支当时是 `?: return null` —— **一行日志都没有**，
 * 于是分不清三种完全不同的原因：
 *
 *   a. 服务端正常受理，但 `data` 里就是没这几个字段；
 *   b. 请求本身失败（HTTP 非 2xx / 超时 / DNS）；
 *   c. 响应解密失败（拿到密文但表/so 出问题）。
 *
 * 三者修法完全不同，必须看**原始响应体**。
 *
 * 但落盘不能挂在被注入的进程上：蓝牙 / 官方 App / tsmclient 都是一天几百上千次轮询，
 * 一旦开写就是持续 I/O，且这些进程的存储权限与目录各不相同，出问题还会污染它们的行为。
 * 用户 2026-12-05 明确要求：**只让模块 App 自身 dump**，用首页那个「获取车况」按钮手动触发。
 *
 * ## 三道闸门（缺一不可）
 *
 * 1. **进程闸门**：`/proc/self/cmdline` 必须等于 [MODULE_PKG]。蓝牙 / 宿主 / tsmclient /
 *    system_server 里调用一律返回 `null`，连目录都不探测。
 * 2. **武装闸门**：必须先 [arm]（按钮点击时调用），[WINDOW_MS] 内有效；用完 [disarm]。
 *    即使模块 App 里将来有别的线程取车况，也不会意外落盘。
 * 3. **条数闸门**：一次点击最多写 [MAX_PER_ARM] 条（实测一次点击 1 次 `rtRequest` +
 *    最多 2 次 `rtResult` = 3 条），狂点也不会把文件刷爆。
 *    **不按 kind 去重** —— 两次 `rtResult` 可能拿到不同的帧，正是要对比的东西。
 *
 * ## 一次点击记录什么
 *
 * **成功也要记**。这正是本次排查的核心诉求 —— 只有看到"成功响应的 `data` 里到底有没有
 * `leftFrontDoor`"，才能判定是服务端不给字段，而不是模块解析错了。
 *
 * ## 写到哪
 *
 * 模块 App **没有存储权限**（manifest 只有 INTERNET / BLUETOOTH / LOCATION），
 * 所以 `/storage/emulated/0/BYDHooker` 通常建不出来，会自动降级：
 *
 * 1. `/storage/emulated/0/BYDHooker/` —— 用户要求的「SD 卡根目录」（有权限时生效）；
 * 2. `<外部私有>/bydhk-dump/` —— 即 `/sdcard/Android/data/com.bydhooker.autostart/files/bydhk-dump/`，
 *    **无需权限、必定可写**，文件管理器 / `adb pull` 均可取；
 * 3. `<内部 files>/bydhk-dump/` —— 最后兜底，root 可读。
 *
 * 实际落点见 [currentFile]（日志里会写一条），路径也会回显在按钮的结果里。
 *
 * ## 隐私
 *
 * 响应体带 VIN / watchImei / token。落盘前统一打码（[mask]）。**仅本地排查，
 * 不要上传网盘、不要贴公开仓库。**
 */
object StatusDump {

    /** 唯一允许落盘的进程。被注入的进程一律拒绝。 */
    private const val MODULE_PKG = "com.bydhooker.autostart"

    /** 单文件上限；到顶裁到尾部 [KEEP_BYTES]。一次点击约 3–10 KB，2 MB 够存几百次。 */
    private const val MAX_BYTES = 2 * 1024 * 1024L
    private const val KEEP_BYTES = 1024 * 1024L

    /** 原始密文最多保留这么多字符（base64 动辄几 KB，全留会淹没 decoded）。 */
    private const val MAX_RAW_CHARS = 12 * 1024

    /** 武装有效期：按钮点击 → fetch 全链（最坏 3 次 HTTP × 8 s 超时）留足余量。 */
    private const val WINDOW_MS = 30_000L

    /** 目录探测失败后，隔这么久再试（用户可能中途授权）。 */
    private const val DIR_RETRY_MS = 60_000L

    /** 单次点击最多写多少条（正常 3 条；留余量给未来的额外步骤）。 */
    private const val MAX_PER_ARM = 20

    /** 进程名判定结果缓存（`null` = 还没判过）。 */
    @Volatile private var isModuleProc: Boolean? = null

    @Volatile private var armedUntil = 0L

    /** 本次点击已写条数（[arm] 时清零）。 */
    @Volatile private var written = 0

    @Volatile private var dir: File? = null
    @Volatile private var dirFailTs = 0L

    /** 本次点击内的序号（写进条目头，方便看一次点击产生了几条）。 */
    @Volatile private var seq = 0

    private val tsFmt = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    /**
     * 按钮点击时调用：开启一次抓取窗口。
     *
     * @return 抓取是否真的生效（非模块进程 / 目录不可写时为 false，UI 可据此提示）
     */
    fun arm(): Boolean {
        if (!inModuleProcess()) return false
        synchronized(this) {
            written = 0
            seq = 0
        }
        armedUntil = System.currentTimeMillis() + WINDOW_MS
        return ensureDir() != null
    }

    /** 抓取结束（按钮线程 `finally` 里调用）。 */
    fun disarm() {
        armedUntil = 0L
    }

    /** 是否处于抓取窗口内（[WatchRequest] 用它决定要不要记录）。 */
    fun isArmed(): Boolean =
        armedUntil != 0L && System.currentTimeMillis() <= armedUntil && inModuleProcess()

    /**
     * 记一条车况响应。**只在 [isArmed] 为 true 时写盘**，其余情况立即返回。
     *
     * @param kind   步骤标签（`rtRequest-ok` / `rtResult-null` / `rtResult-empty` / `http` / `decrypt` …），
     *               同一点击序列内同 kind 只写第一条
     * @param path   接口路径
     * @param http   HTTP 状态；0 = 请求没发出去（网络异常 / 报文构造失败）
     * @param raw    原始响应体（解 base64 之前的那层 JSON 文本）；null = 没拿到
     * @param decoded 解密后的 JSON；null = 没解出来
     * @param parsed 解析结果摘要（字段有没有值一句话说清）
     * @param note   人读的一句话原因
     */
    fun record(
        kind: String,
        path: String,
        http: Int,
        raw: String?,
        decoded: JSONObject?,
        parsed: String,
        note: String,
    ) {
        try {
            if (!isArmed()) return
            val n: Int
            synchronized(this) {
                if (written >= MAX_PER_ARM) return
                written++
                seq++
                n = seq
            }
            val d = ensureDir() ?: return
            val now = System.currentTimeMillis()

            val sb = StringBuilder(2048)
            sb.append("───── ").append(tsFmt.get()!!.format(Date(now)))
                .append(" | ").append(kind).append(" | #").append(n).append(" ─────\n")
            sb.append("path=").append(path).append('\n')
            sb.append("http=").append(http).append('\n')
            sb.append("note=").append(note).append('\n')
            sb.append("parsed: ").append(parsed).append('\n')
            decoded?.let { sb.append("decoded: ").append(mask(it.toString())).append('\n') }
            if (raw != null) {
                sb.append("raw(").append(raw.length).append("B): ")
                sb.append(
                    mask(
                        if (raw.length > MAX_RAW_CHARS) raw.take(MAX_RAW_CHARS) + "…(截断)"
                        else raw
                    )
                )
                sb.append('\n')
            } else {
                sb.append("raw: <null>\n")
            }
            sb.append('\n')

            append(d, sb.toString().toByteArray(Charsets.UTF_8))
        } catch (_: Throwable) {
            // 落盘失败绝不能影响车况链路本身
        }
    }

    /** dump 文件当前完整路径（日志/UI 里告诉用户去哪找）；目录未探测出时返回 null。 */
    fun currentFile(): String? = try {
        ensureDir()?.let { File(it, fileName()).absolutePath }
    } catch (_: Throwable) {
        null
    }

    // ---- 内部 ----

    private fun inModuleProcess(): Boolean {
        isModuleProc?.let { return it }
        val ok = readProcName() == MODULE_PKG
        isModuleProc = ok
        return ok
    }

    private fun readProcName(): String? = try {
        val buf = ByteArray(256)
        java.io.FileInputStream("/proc/self/cmdline").use { ins ->
            val n = ins.read(buf)
            if (n <= 0) return null
            var end = 0
            while (end < n && buf[end] != 0.toByte()) end++
            String(buf, 0, end, Charsets.UTF_8)
        }
    } catch (_: Throwable) {
        null
    }

    private fun fileName(): String {
        val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        return "status-$day.log"
    }

    private fun ensureDir(): File? {
        dir?.let { if (it.isDirectory) return it }
        synchronized(this) {
            dir?.let { if (it.isDirectory) return it }
            val now = System.currentTimeMillis()
            if (dirFailTs != 0L && now - dirFailTs < DIR_RETRY_MS) return null

            val cands = ArrayList<File>(3)
            // ① 用户要求的「SD 卡根目录」（模块 App 无存储权限时通常建不出来）
            cands.add(File("/storage/emulated/0/BYDHooker"))
            // ② 外部私有目录：无需任何权限，必定可写
            ctx()?.getExternalFilesDir(null)?.let { cands.add(File(it, "bydhk-dump")) }
            // ③ 内部私有目录（root 可读，最后兜底）
            ctx()?.filesDir?.let { cands.add(File(it, "bydhk-dump")) }

            for (c in cands) {
                try {
                    if (!c.isDirectory && !c.mkdirs()) continue
                    // mkdirs 成功但目录不可写的组合存在，真写一次才算通
                    val probe = File(c, ".w")
                    probe.writeBytes(byteArrayOf(0))
                    probe.delete()
                    dir = c
                    dirFailTs = 0L
                    return c
                } catch (_: Throwable) {
                }
            }
            dirFailTs = now
            return null
        }
    }

    private fun append(d: File, bytes: ByteArray) {
        synchronized(this) {
            val f = File(d, fileName())
            try {
                if (f.length() + bytes.size > MAX_BYTES) trim(f)
                java.io.FileOutputStream(f, true).use { it.write(bytes) }
            } catch (_: Throwable) {
            }
        }
    }

    /** 按行裁到尾部 [KEEP_BYTES]，不切断多字节字符。 */
    private fun trim(f: File) {
        try {
            val text = f.readText(Charsets.UTF_8)
            val keep = text.takeLast(KEEP_BYTES.toInt())
            val from = keep.indexOf('\n')
            val tail = if (from >= 0 && from + 1 < keep.length) keep.substring(from + 1) else keep
            f.writeText("[已达 2 MB，更早内容已截断]\n" + tail, Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }

    /** 反射拿 Application（注入进程也通用；这里只在模块 App 进程求值）。 */
    private fun ctx(): android.content.Context? = try {
        val at = Class.forName("android.app.ActivityThread")
        at.getMethod("currentApplication").invoke(null) as? android.content.Context
    } catch (_: Throwable) {
        null
    }

    /**
     * 敏感字段打码。车况响应正常只该有车况字段，但 `vin` / `watchImei` / token
     * 可能夹带 —— 一律替换成 `***` 再落盘。
     */
    internal fun mask(s: String): String = try {
        s.replace(
            Regex("\"(objective|vin|watchImei|identifier|commandPwd|signToken|encryToken|token|deviceSn|imei)\"\\s*:\\s*\"[^\"]*\""),
            "\"${'$'}1\":\"***\"",
        )
    } catch (_: Throwable) {
        s
    }
}
