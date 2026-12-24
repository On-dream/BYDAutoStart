package com.bydhooker.autostart.core

import android.content.Context
import com.bydhooker.autostart.model.LogEntry
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * 事件日志（`15` §6.3 / §8）—— **宿主进程**写自己的 `files/bydhooker/events.log`，
 * 设置页进程写自己的一份，两端互不可读（不同 UID）。
 *
 * - 单文件上限**按进程可配**（2026-12-17 起）：BLE 蓝牙扩展 512 KB，三击（system_server）、
 *   官方 App、NFC（tsmclient）128 KB，模块 App 自己保持默认 256 KB；触顶裁到尾部约一半
 *   （见 [init] 的 `maxKb` 参数）
 * - 内存缓冲上限 500 条（`18` §7.2 滚动表现）
 * - 敏感字段写入前统一掩码（13 类字段，含 DEBUG 级；裁定 E：统计仍须如实）
 * - **导出（2026-11-10 改）**：设置页点「导出」时由 [com.bydhooker.autostart.data.LogExporter]
 *   合并两端原始文本 → SAF 由用户选保存位置。宿主端靠 root `cat`（[com.bydhooker.autostart.data.HostLogReader]），
 *   模块端直接 [rawText]。旧方案「宿主经系统分享面板」已废弃（按钮长期禁用）。
 * - 日志页**只读本进程**（`LogRefresher` → [tail]），不再尝试读宿主（实测 root 不可靠）。
 */
object EventLog {

    private const val MAX_ENTRIES = 500
    private const val DIR_NAME = "bydhooker"
    private const val FILE_NAME = "events.log"
    private const val EXPORT_PREFIX = "bydautostart-log-"

    /**
     * 单文件字节上限默认值 **256 KB**（2026-12-03 用户下调，原 512 KB）。
     *
     * 为什么要限：宿主进程里 DEBUG 级 `STATUS` / `RECEIPT` 每秒一条，长时间挂机后
     * `events.log` 会无限增长（官方 App 私有目录，用户很难自己清），既占空间又让
     * 导出文件臃肿。且本模块的日志最终是给人看的，超出部分没人会读。
     *
     * 触顶后**保留尾部**约一半字节（[trimKeepBytes]，默认约 128 KB）：近期事件才是排查所需，
     * 砍掉最早的一半，比「清空」保留的信息多，也比「滚动成多个文件」简单
     * （多文件会让导出与 root 读取的路径处理都变复杂，收益不成正比）。
     *
     * ★ 2026-12-17 用户口径：**按链路分档** —— BLE 链路（蓝牙扩展）放宽到 512 KB；
     * 三击（system_server）、官方 App、NFC（tsmclient）缩减到 128 KB；其余默认 256 KB。
     * 由 [init] 的 `maxKb` 参数在进程装配时设定（每进程一份 events.log，互不影响）。
     */
    private const val DEFAULT_MAX_KB = 256

    /** 当前进程的单文件字节上限（默认 256 KB，可经 [init] 的 `maxKb` 覆盖）。 */
    @Volatile private var maxFileBytes: Long = DEFAULT_MAX_KB * 1024L

    /** 触顶后保留的尾部字节数（约为上限的一半）。按**行边界**切，不会切断多字节字符。 */
    @Volatile private var trimKeepBytes: Long = DEFAULT_MAX_KB * 1024L / 2

    /** 截断标记行（保留在文件头，说明前面还有更早的内容已被丢弃）；按当前上限显示 KB 数。 */
    private fun trimMark(): String = "[日志超过 " + (maxFileBytes / 1024L) + " KB，更早的内容已截断]"

    /**
     * 当前文件字节数缓存（-1 = 未知，下次 append 时读 `length()` 重建）。
     * 用计数代替每次 `f.length()`：宿主进程 append 频率可达每秒数条。
     */
    @Volatile private var fileBytes = -1L

    /**
     * 落盘互斥锁（2026-12-03）。
     *
     * 两条路径都会写这个文件：**异步**的 DEBUG/INFO（IO 线程）与**同步**的 WARN/ERROR
     * （调用线程，见 [log]）。`fileBytes` 计数与「触顶 → [trimToTail] 重写全文」必须在
     * 同一把锁内完成，否则一句 WARN 可能落在 trim 的 `readText` 与 `writeText` 之间被覆盖掉。
     */
    private val ioLock = Any()

    /**
     * 专属日志 IO 单线程（2026-12-03）。
     *
     * 【为什么需要它】原实现每条日志都在调用线程上同步 `open→write→close`，而蓝牙侧的
     * 写入点位于**扫描回调线程**里；更糟的是触顶时的 [trimToTail] 要 `readText`(256 KB)
     * → `split`(数千行) → `writeText`，单次 30–80 ms 也压在这个回调上 —— 会直接卡住
     * 蓝牙帧处理，进而影响解锁判定的时序。
     *
     * 【现在的口径】DEBUG/INFO（占总量 99%：帧、屏幕、配置回显）只入队，由本线程串行落盘
     * 并顺带完成裁剪；WARN/ERROR 仍**同步**写（每天仅数条，且崩溃前的最后一条必须已在盘上）。
     * 线程为 daemon 且 [Thread.MIN_PRIORITY]：进程被杀时最多丢掉队列里还没落盘的几条 DEBUG，
     * 内存 [buffer]（500 条）仍是完整的近期副本，导出不受影响。
     */
    private val ioExec: java.util.concurrent.ScheduledExecutorService =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "bydhooker-log-io").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }

    /** 已提交但尚未落盘的条数；超过 [MAX_PENDING_WRITES] 说明 IO 线程被拖住，直接丢弃。 */
    private val pendingWrites = java.util.concurrent.atomic.AtomicInteger()

    /** 因落盘积压而**被丢弃**的 DEBUG/INFO 条数（进程内累计）。丢一条就 +1，便于判断日志空洞。 */
    private val droppedWrites = java.util.concurrent.atomic.AtomicInteger()

    /** 队列上限：正常水位是个位数，只有 IO 线程卡死（如存储满）才会触及。 */
    private const val MAX_PENDING_WRITES = 2048

    /** 装配期探针签名索引（见 [hookMounted]）。这是**索引文件不是日志**，上限只防异常膨胀。 */
    private const val SEEN_HOOK_FILE = "hook.sig"

    /** 签名条目上限：正常约 50 个探针点，留 10 倍余量给版本升级后的旧签名累积。 */
    private const val SEEN_HOOK_MAX = 512

    private val seenHook = LinkedHashSet<String>()
    @Volatile private var seenHookLoaded = false
    @Volatile private var seenHookDirty = false
    private var seenHookFlushTask: java.util.concurrent.ScheduledFuture<*>? = null

    /**
     * 行内时间格式。**必须带日期**（2026-11-09 修复）：原先只写 `HH:mm:ss`，
     * `tail()` 用 `SimpleDateFormat("HH:mm:ss")` 反解时缺失年份 → 落到 **1970-01-01**，
     * 日志页显示日期全错；且跨天后无法区分同一天的不同时刻。
     */
    private const val TS_PATTERN = "yyyy-MM-dd HH:mm:ss"

    /**
     * 时间格式器：**线程局部复用**（R-02，2026-11-16）。
     *
     * `SimpleDateFormat` 非线程安全，不能做共享单例；但每次调用都 `new` 一个是纯浪费：
     * `appendFile` 每条日志一次、`parseTs` 每行 1~2 次，而 `tail(50)` 默认每 3 s 跑一轮
     * ⇒ 稳态下光构造 SDF 就占了刷新开销的大头。
     */
    private val TS_FMT: ThreadLocal<SimpleDateFormat> =
        object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat(TS_PATTERN, Locale.US)
        }

    private fun tsFmt(): SimpleDateFormat = TS_FMT.get()!!

    /** 旧格式（仅 `HH:mm:ss`、无日期）的解析器，同样复用（R-02）。 */
    private val TIME_ONLY_FMT: ThreadLocal<SimpleDateFormat> =
        object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
        }

    /**
     * 行解析正则：**只编译一次**（R-02）。
     *
     * 原实现把 `Regex(...)` 写在 `mapNotNull` 内部 —— 每解析一行就重新编译一次，
     * `tail(50)` 每轮 50 次编译，代价远超那一次读盘。
     */
    private val LINE_RE = Regex(
        """(?:(\d{4}-\d{2}-\d{2}) )?(\d{2}:\d{2}:\d{2}) \|\s*(\w+)\s*\|\s*(\S+)\s*\| (.*)""",
    )

    /**
     * `tail()` 反向扩窗的上限（R-02）。
     *
     * 从 8 KB 开始，行数不够就 ×4（8→32→128 KB），到达本上限仍不够就返回已有部分。
     * 日志单文件封顶 256 KB，而 50 行通常只要几 KB ⇒ 稳态只读几 KB，不再全文读盘。
     */
    private const val MAX_TAIL_WINDOW_BYTES = 64L * 1024L

    private val buffer = ArrayDeque<LogEntry>()

    /** 反向推送器（宿主装配时注入：把 JSON 写进 remote prefs）；null = 未装配。 */

    /** 上次推送时间（节流：日志写入频繁，最多每 1500 ms 推一次快照）。 */

    /**
     * 框架日志桥（2026-11-09）：宿主装配时注入 `XposedModule.log(priority, tag, msg)`。
     * 这是**官方日志通道** —— 输出进 LSPosed 管理器「日志」页，同时进 logcat，
     * 不需要任何跨进程共享（remote prefs 反向写实测无效）。
     */
    @Volatile private var frameworkLogger: ((Int, String, String) -> Unit)? = null

    /** remote prefs 反向推送实测失败后永久停用，避免反复尝试与刷日志。 */
    private var file: File? = null

    /** 宿主进程内初始化（onPackageLoaded 后调用一次；幂等）。默认上限 256 KB。 */
    fun init(filesDir: java.io.File) {
        init(filesDir, DEFAULT_MAX_KB)
    }

    /**
     * 宿主进程内初始化（幂等）：`maxKb` = 本进程 events.log 的单文件上限（KB）。
     *
     * 2026-12-17 按链路分档：BLE 512、三击/官方 App/NFC 128、其余 256。
     * 裁剪保留尾部 = 上限的一半；截断标记行按当前上限动态生成。
     */
    fun init(filesDir: java.io.File, maxKb: Int) {
        if (file != null) return
        try {
            maxFileBytes = maxKb.coerceAtLeast(16).toLong() * 1024L
            trimKeepBytes = maxFileBytes / 2
            val dir = File(filesDir, DIR_NAME).apply { mkdirs() }
            val f = File(dir, FILE_NAME)
            // 预创建空文件（2026-11-09）：目录建好后若尚无任何事件，文件并不存在，
            // 外部读取方（设置页 root 直读）会拿到 ENOENT，被误判成「路径错误」。
            if (!f.exists()) {
                try {
                    f.createNewFile()
                } catch (_: Throwable) {
                }
            }
            file = f
            // 初始化字节计数：进程重启后第一次 append 就能正确判断是否触顶。
            fileBytes = try {
                f.length()
            } catch (_: Throwable) {
                -1L
            }
        } catch (_: Throwable) {
            file = null
        }
    }

    fun info(event: String, summary: String) = log("INFO", event, summary)
    fun debug(event: String, summary: String) = log("DEBUG", event, summary)
    fun warn(event: String, summary: String) = log("WARN", event, summary)
    fun error(event: String, summary: String) = log("ERROR", event, summary)

    /**
     * 幂等初始化（供 Java 侧 / Provider 冷启动路径调用）。
     *
     * 架构 C：四个进程（模块 App / 官方 App / tsmclient / system_server）各自
     * 调一次 `init(自己的 filesDir)`，各自落一份 `events.log`（单份上限 256 KB）。
     * Provider 冷启动、Hook 装配等入口可能比 Activity 更早，故由写入方自己兜底初始化。
     */
    fun ensureInit(filesDir: java.io.File) {
        init(filesDir)
    }

    /** 幂等初始化（指定本进程上限 KB，2026-12-17 按链路分档）。 */
    fun ensureInit(filesDir: java.io.File, maxKb: Int) {
        init(filesDir, maxKb)
    }

    /**
     * 供 Java 侧写入一条日志（级别 + 事件名 + 摘要）。
     *
     * 走的是与 Kotlin 侧**完全相同**的写入路径（同一 buffer、同一文件、同一掩码与裁剪），
     * 这样「模块自身事件」与「NFC 链路事件」合并后格式统一、也只有一个 256 KB 上限。
     */
    fun logExternal(level: String, event: String, summary: String) {
        log(level, event, summary)
    }

    private fun log(level: String, event: String, rawSummary: String) {
        val entry = LogEntry(System.currentTimeMillis(), level, event, mask(rawSummary))
        synchronized(buffer) {
            buffer.addLast(entry)
            while (buffer.size > MAX_ENTRIES) buffer.removeFirst()
        }
        // WARN/ERROR 必须确保落盘：它们量极少（每天数条），却是崩溃/失败现场的唯一凭据。
        // 但**不能绕开队列直接写**——那会让它们的行序跑到尚未落盘的 INFO 之前，日志看起来
        // 时间倒流。所以走同一队列，并等它写完（正常 1–5 ms，最多 500 ms 兜底）。
        if (level == "WARN" || level == "ERROR") {
            submitWrite(entry, waitForDone = true)
        } else {
            submitWrite(entry, waitForDone = false)
        }
        // 框架日志（LSPosed 管理器 + logcat）：**只发 INFO 及以上**。
        // DEBUG 级里有每秒一轮的 STATUS/RECEIPT 轮询，打进管理器会冲掉关键事件。
        if (level != "DEBUG") {
            try {
                frameworkLogger?.invoke(priorityOf(level), "BYDAutoStart", "$event | ${entry.summary}")
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 把一条日志交给 IO 线程串行落盘（2026-12-03）。
     *
     * [waitForDone] = true（WARN/ERROR）：等它真正写完再返回，保证「崩溃前最后一条」在盘上，
     * 同时保持与前面 INFO 的相对顺序。等不到（500 ms 超时）就放弃等待，不拖住调用方。
     *
     * 队列积压超 [MAX_PENDING_WRITES] 时**直接丢弃本条**（只丢 DEBUG/INFO）：
     * 这种水位只可能出现在存储写不动（满 / IO 错误）时，继续堆积换来的只是 OOM，
     * 而内存 [buffer] 仍保留最近 500 条可供导出。
     */
    private fun submitWrite(entry: LogEntry, waitForDone: Boolean) {
        if (file == null) return
        if (!waitForDone && pendingWrites.get() >= MAX_PENDING_WRITES) {
            // ★ 2026-12-14：丢弃**必须留痕**。以前这里是静默 return，日志里出现空洞时
            //   完全无法判断是"没发生"还是"被丢了" —— 排查最怕这种假阴性。
            //   每 100 条报一次（走框架日志 + logcat，不进文件，避免自己再占额度）。
            val n = droppedWrites.incrementAndGet()
            if (n % 100 == 1) {
                try {
                    frameworkLogger?.invoke(
                        5,
                        "BYDAutoStart",
                        "LOG_DROP | 落盘积压 ≥ $MAX_PENDING_WRITES，已丢弃 $n 条 DEBUG/INFO" +
                            "（内存仍保留最近 $MAX_ENTRIES 条，导出文件会有空洞）",
                    )
                } catch (_: Throwable) {
                }
            }
            return
        }
        pendingWrites.incrementAndGet()
        val latch = if (waitForDone) java.util.concurrent.CountDownLatch(1) else null
        try {
            ioExec.execute {
                try {
                    appendFile(entry)
                } catch (_: Throwable) {
                } finally {
                    pendingWrites.decrementAndGet()
                    latch?.countDown()
                }
            }
        } catch (_: Throwable) {
            // 线程池已关闭（极少见）：退化为同步写，至少不丢
            pendingWrites.decrementAndGet()
            latch?.countDown()
            appendFile(entry)
            return
        }
        if (latch != null) {
            try {
                latch.await(500L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
            }
        }
    }

    /** 日志级别 → android.util.Log 优先级（4=INFO / 5=WARN / 6=ERROR）。 */
    private fun priorityOf(level: String): Int = when (level) {
        "WARN" -> 5
        "ERROR" -> 6
        else -> 4
    }

    /** 注入框架日志桥（`XposedModule.log`）；宿主装配时调用一次。 */
    fun attachFrameworkLogger(logger: (Int, String, String) -> Unit) {
        frameworkLogger = logger
    }

    /** 读取当前缓冲（设置页经桥分页读取时使用；最新在最后的快照）。 */
    fun snapshot(): List<LogEntry> = synchronized(buffer) { buffer.toList() }

    fun clear() {
        synchronized(buffer) { buffer.clear() }
        synchronized(ioLock) {
            try {
                file?.writeText("")
                fileBytes = 0
            } catch (_: Throwable) {
                fileBytes = -1
            }
        }
        // 探针签名一并清掉：用户点「清空」后，下一次冷启动应能重新看到完整的装配明细
        // （否则会因为签名仍命中而整批静默，看起来像"日志没了"）。
        synchronized(seenHook) {
            seenHook.clear()
            seenHookDirty = false
        }
        try {
            seenHookFile()?.delete()
        } catch (_: Throwable) {
        }
    }

    // ---- 装配期探针日志：跨启动「内容没变就不写」（2026-12-03）----

    /**
     * 记录一条**装配成功**类探针日志，同一个签名跨进程只写一次。
     *
     * 【为什么】官方 App 每次冷启动，`XposedModuleEntry.assemble()` 会把 41 个探针点
     * 逐个写一条「xxx 探针挂载：类名#方法」——而这些内容是**完全确定的**：同一版本
     * 每次启动都一样。实测一天 25 次冷启动 ≈ 1025 条，占该进程日志的 50% 以上，把
     * 256 KB 的额度挤掉，导致真正的 `SEND`/`VERIFY` 反而先被裁。
     *
     * 【做法】签名集合落盘在 `files/bydhooker/hook.sig`（每行一个摘要，几十字节到几 KB）。
     * 命中即静默；只有「新出现的探针点」（如官方 App 升级后结构漂移）才写一条 INFO。
     * **失败分支不走这里**（[hook] 的 warn 照旧立即写），所以"挂载失败"永远不会被吞。
     *
     * 【严禁用于功能链路的注册日志】2026-12-03 真机验证发现：目标类首次装配必抛
     * `ClassNotFoundException`、约 3 s 后才延迟补挂成功（既有行为，见 docs/32 §9②）。
     * 若「注册成功」也走去重，日志里就只剩 ERROR 而看不到后续成功，会被误判成"没挂上"。
     * 所以 `UnlockHooker` / `ReceiptHooker` / `updateParams` / `WatchKeyLoginHook` 四条
     * 关键链路一律用 [info] 恒写，本方法只给纯诊断探针（scan / activity / lifecycle）。
     */
    fun hookMounted(summary: String) {
        loadSeenHook()
        var isNew = false
        synchronized(seenHook) {
            if (seenHook.size < SEEN_HOOK_MAX) isNew = seenHook.add(summary)
        }
        if (!isNew) return
        seenHookDirty = true
        info("HOOK", summary)
        scheduleSeenHookFlush()
    }

    private fun seenHookFile(): File? = file?.parentFile?.let { File(it, SEEN_HOOK_FILE) }

    private fun loadSeenHook() {
        if (seenHookLoaded) return
        synchronized(seenHook) {
            if (seenHookLoaded) return
            seenHookLoaded = true
            try {
                val f = seenHookFile() ?: return
                if (f.exists()) {
                    f.readLines(StandardCharsets.UTF_8).forEach {
                        if (it.isNotBlank() && seenHook.size < SEEN_HOOK_MAX) seenHook.add(it)
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 800 ms 合并窗口后落盘一次：一次装配的几十条集中在 1 s 内产生，
     * 逐条写会把「省下的日志量」又换成等量的写盘次数。
     */
    private fun scheduleSeenHookFlush() {
        synchronized(seenHook) {
            if (seenHookFlushTask != null) return
            try {
                seenHookFlushTask = ioExec.schedule({
                    synchronized(seenHook) { seenHookFlushTask = null }
                    writeSeenHook()
                }, 800L, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                writeSeenHook()
            }
        }
    }

    private fun writeSeenHook() {
        if (!seenHookDirty) return
        val f = seenHookFile() ?: return
        val text = synchronized(seenHook) { seenHook.joinToString("\n") }
        try {
            f.writeText(text, StandardCharsets.UTF_8)
            seenHookDirty = false
        } catch (_: Throwable) {
        }
    }

    /**
     * 读本进程 `events.log` **全文原始文本**（导出用，不过滤不截断）。
     *
     * 与 [tail] 的区别：`tail` 会解析成 `LogEntry` 供日志页渲染；导出的诉求是
     * **保真留证**，所以原样给出（含被 UI 过滤掉的 DEBUG 轮询、含截断标记行）。
     */
    fun rawText(): String {
        val f = file ?: return ""
        return try {
            f.readText(StandardCharsets.UTF_8)
        } catch (_: Throwable) {
            ""
        }
    }

    /** 当前文件字节数（导出头 / 诊断用；-1 表示未知）。 */
    fun fileSizeBytes(): Long = try {
        file?.length() ?: -1L
    } catch (_: Throwable) {
        -1L
    }

    /**
     * 读本进程 events.log 尾部 n 行（设置页进程日志页数据源——模块 App 自己的
     * 授权流事件；宿主侧判定事件经 `18` §7.4 导出，两进程私有目录互不可读）。
     */
    fun tail(n: Int): List<LogEntry> {
        val f = file ?: return emptyList()
        return try {
            readTailLines(f, n).mapNotNull { line ->
                val m = LINE_RE.find(line) ?: return@mapNotNull null
                val dateStr = m.groupValues[1]
                val timeStr = m.groupValues[2]
                val ts = parseTs(dateStr, timeStr) ?: System.currentTimeMillis()
                LogEntry(ts, m.groupValues[3], m.groupValues[4], m.groupValues[5])
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * 只读文件**尾部**若干非空行（R-02，2026-11-16）。
     *
     * 原实现 `f.readText()` —— 把整份日志（上限 256 KB）读进内存再 `takeLast(n)`，
     * 而设置页默认每 3 s 就跑一轮，属于纯浪费。
     *
     * 现在从尾部 8 KB 窗口开始，行数不够就 ×4 扩窗（上限 [MAX_TAIL_WINDOW_BYTES]）：
     *  - 窗口起点在文件中间时，**第一条可能是被截断的半行**（也可能切在 UTF-8 多字节
     *    字符中间），所以丢弃 `drop(1)`；
     *  - 只有读到的行数足够、或已经扩到文件开头、或到达上限才返回，
     *    因此不会因为「刚好切在行中间」而少给一行。
     */
    private fun readTailLines(f: File, maxLines: Int): List<String> {
        val raf = try {
            java.io.RandomAccessFile(f, "r")
        } catch (_: Throwable) {
            return emptyList()
        }
        try {
            val len = raf.length()
            if (len <= 0L) return emptyList()
            var window = 8L * 1024L
            var out: List<String>? = null
            while (out == null) {
                val start = maxOf(0L, len - window)
                val size = (len - start).toInt()
                val buf = ByteArray(size)
                raf.seek(start)
                raf.readFully(buf)
                val all = String(buf, StandardCharsets.UTF_8)
                    .split('\n')
                    .filter { it.isNotBlank() }
                // 起点不在文件头 ⇒ 首行可能是半行（或半个 UTF-8 字符），丢掉
                val usable = if (start > 0L && all.isNotEmpty()) all.drop(1) else all
                if (usable.size > maxLines || start == 0L || window >= MAX_TAIL_WINDOW_BYTES) {
                    out = usable.takeLast(maxLines)
                } else {
                    window *= 4
                }
            }
            return out
        } catch (_: Throwable) {
            return emptyList()
        } finally {
            try {
                raf.close()
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 解析行内时间戳：新格式（`yyyy-MM-dd HH:mm:ss`）直接解析；旧格式（仅 `HH:mm:ss`）
     * 用**当天日期**补齐（避免 1970-01-01，历史上日志页日期全错的根因）。
     */
    private fun parseTs(dateStr: String, timeStr: String): Long? = try {
        if (dateStr.isNotEmpty()) {
            tsFmt().parse("$dateStr $timeStr")?.time
        } else {
            val t = TIME_ONLY_FMT.get()!!.parse(timeStr)
            if (t == null) {
                null
            } else {
                val src = java.util.Calendar.getInstance().apply { time = t }
                java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, src.get(java.util.Calendar.HOUR_OF_DAY))
                    set(java.util.Calendar.MINUTE, src.get(java.util.Calendar.MINUTE))
                    set(java.util.Calendar.SECOND, src.get(java.util.Calendar.SECOND))
                    set(java.util.Calendar.MILLISECOND, 0)
                }.timeInMillis
            }
        }
    } catch (_: Throwable) {
        null
    }

    /**
     * 导出：把当前缓冲写为带时间戳文件名的 txt，返回文件（宿主私有目录内）。
     * 分享动作由 ModuleBridgeHost 触发（宿主进程内的系统分享面板），
     * 明码内容 = 裁定 E 允许；**禁止上传 / 分享到公开仓库**（06 §1.3）。
     */
    fun export(filesDir: java.io.File): File? {
        val dir = File(filesDir, DIR_NAME).apply { mkdirs() }
        val name = EXPORT_PREFIX + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        val out = File(dir, name)
        return try {
            out.printWriter().use { w ->
                w.println("BYDAutoStart 事件日志（隐私字段已掩码）")
                snapshot().forEach { e ->
                    w.println("%s | %-5s | %-14s | %s".format(
                        tsFmt().format(Date(e.ts)), e.level, e.event, e.summary))
                }
            }
            out
        } catch (_: Throwable) {
            null
        }
    }

    private fun appendFile(entry: LogEntry) {
        val f = file ?: return
        // 与「异步 DEBUG/INFO」和「同步 WARN/ERROR」两条路径共用一把锁：
        // 触顶裁剪会重写全文，若与其间的 append 交错就会丢行。
        synchronized(ioLock) {
            try {
                val bytes = "%s | %-5s | %-14s | %s\n".format(
                    tsFmt().format(Date(entry.ts)), entry.level, entry.event, entry.summary,
                ).toByteArray(StandardCharsets.UTF_8)

                // 按本进程上限裁剪：先看写入后是否会越界，越界则先把文件裁到尾部约一半。
                // 计数字段失准（-1）时以真实 length 重建，避免一直不裁。
                if (fileBytes < 0) fileBytes = f.length()
                if (fileBytes + bytes.size > maxFileBytes) {
                    trimToTail(f)   // 须在 ioLock 内调用
                }
                f.appendBytes(bytes)
                fileBytes += bytes.size
            } catch (_: Throwable) {
                // 失败后让计数失效，下次重新用 length() 校准（否则可能一直卡在触顶分支）。
                fileBytes = -1
            }
        }
    }

    /**
     * 把文件裁到尾部约 [trimKeepBytes]（本进程上限的一半），并在头部留下 [trimMark]。
     *
     * **调用约定：必须在 [ioLock] 内调用**（[appendFile] 已持锁）。这里是全类最重的
     * 同步 I/O（`readText` + `split` + `writeText`，256 KB 量级单次 30–80 ms），
     * 靠调用方全部落在 IO 单线程上，才不会压到蓝牙扫描回调。
     *
     * 按**行**从尾部向前累加字节数，因此不会把一行/一个多字节字符切成半个
     * （直接按字节 seek 截断在 UTF-8 中文上会产生乱码尾巴）。
     */
    private fun trimToTail(f: File) {
        try {
            val lines = f.readText(StandardCharsets.UTF_8).split('\n')
            var total = 0
            var start = lines.size
            for (i in lines.indices.reversed()) {
                val size = lines[i].toByteArray(StandardCharsets.UTF_8).size + 1
                if (total + size > trimKeepBytes && total > 0) break
                total += size
                start = i
            }
            val kept = StringBuilder()
            kept.append(trimMark()).append('\n')
            for (i in start until lines.size) {
                kept.append(lines[i])
                if (i != lines.size - 1) kept.append('\n')
            }
            f.writeText(kept.toString(), StandardCharsets.UTF_8)
            fileBytes = f.length()
        } catch (_: Throwable) {
            fileBytes = -1
        }
    }

    /**
     * 掩码（`15` §6.3 十三类字段 + `05` §10.4；裁定 E：明码授权后本函数仍保留，
     * 作为「白盒状态 / 诊断摘要」等场景的兜底；事件链路按裁定 E 走明码）。
     * 命中字段名（`k=...` / `k: ...` / JSON 形态）时值替换为 `***`。
     */
    private val SENSITIVE = Regex(
        "(?i)(token|signToken|encryToken|passWord|password|vin|autoPlate|watchImei|" +
            "requestSerial|uuid|X-Request-id|encryData|sign|objective|identifier|" +
            "phoneNumber|blueToothPassword|bluetoothMacAddress|commandPwd|dk)" +
        "(\\s*[=:]\\s*)(\"?)(?!\\*\\*)([^\"&\\s,}]{1,})(\"?)"
    )

    fun mask(s: String): String = SENSITIVE.replace(s) { m ->
        m.groupValues[1] + m.groupValues[2] + "***"
    }
}
