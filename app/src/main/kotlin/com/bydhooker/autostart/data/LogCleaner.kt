package com.bydhooker.autostart.data

import com.bydhooker.autostart.core.EventLog

/**
 * 日志清空（2026-12-09 用户要求）：
 * 「日志页的清空按钮改为清空所有日志（包括宿主侧的），需要有二次确认 dialog」。
 *
 * ## 为什么不能只清本进程
 *
 * 事件日志是**五个进程各写一份**（架构 C 的分布式就地执行）：
 *
 * | # | 进程 | 文件 | 读法 |
 * |---|---|---|---|
 * | ① | 模块 App（本进程） | `files/bydhooker/events.log` | 直接写（[EventLog]） |
 * | ② | 官方 App `com.byd.aeri.caranywhere` | `/data/user/0/<pkg>/files/bydhooker/events.log` | root |
 * | ③ | 小米智能卡 `com.miui.tsmclient` | `/data/user/0/<pkg>/files/bydhooker/events.log` | root |
 * | ④ | 蓝牙扩展 `com.xiaomi.bluetooth` | `/data/user_de/0/<pkg>/files/bydhooker/events.log` | root |
 * | ⑤ | system_server | `/data/system/bydhk-exec/bydhooker/events.log`、`/data/system/bydhk-triple.log` | root |
 * | ⑥ | SystemUI（超级岛） | `/data/user_de/0/com.android.systemui/files/bydhooker/sysui.log` | root |
 *
 * 旧实现只调 [EventLog.clear]（本进程）—— 用户点完「清空」，导出里宿主侧、蓝牙侧的
 * 旧记录**一条不少**，看起来像没生效。
 *
 * ## 为什么「截断」而不是「删除」
 *
 * 这些文件由**别的进程**持有并持续 append。删除后对方不会重新创建（进程里可能还留着
 * 已打开的 fd），日志会静默丢失到下次冷启动；且目录权限/属主可能被改坏。
 * `: > file` 原地截断为 0 字节：inode、属主、SELinux 标签全部不变，写入方下一行照常落盘。
 *
 * ## `hook.sig` 也一并删
 *
 * `EventLog` 的「装配探针去重」把签名落在同目录 `hook.sig`：命中即静默。
 * 只截断 events.log 而不清签名，重启后装配明细**不会重新打出来**（`EventLog.clear`
 * 里已经处理了本进程这一份），其余进程同理 —— 否则用户看到的是一份「重启了但什么都没有」的日志。
 *
 * ## 需要 root
 *
 * ②~⑥ 都在别的 UID 私有目录或 `/data/system`，只能靠 su。无 root 时**只清本进程**，
 * 并把失败如实返回给界面（不假装"已全部清空"）。
 */
object LogCleaner {

    /** 一条待清目标（`label` 只用于提示文案，`eventLog` 表示是 events.log 还是 sign）。 */
    private class Target(val label: String, val path: String, val isSign: Boolean)

    /**
     * 清空结果（界面据此决定提示语，不把「只清了一半」说成「已清空」）。
     *
     * @param moduleCleared 本进程 `events.log` 是否清成功
     * @param rootOk `su` 是否可用（false ⇒ ②~⑥ 一律没动）
     * @param cleared 真的清掉了的（label）
     * @param missed 本来就不存在（不是失败）
     * @param failed 存在但没清掉（权限/被占）
     */
    class Result(
        val moduleCleared: Boolean,
        val rootOk: Boolean,
        val cleared: List<String>,
        val missed: List<String>,
        val failed: List<String>,
    ) {
        /** 全部清干净了（含"本来就不存在"）。 */
        val allOk: Boolean get() = rootOk && failed.isEmpty() && moduleCleared

        /** 提示语（toast 只显示两行，按长度压）。 */
        fun toastText(): String = when {
            !moduleCleared -> "清空失败：模块日志写不进去"
            !rootOk -> "已清空模块日志\n未授予 ROOT，其余进程日志未清"
            failed.isNotEmpty() -> "部分日志未清掉：" + failed.joinToString("、")
            else -> "已清空全部日志（${cleared.size} 份）"
        }
    }

    // ②③ 在 /data/user/0（= /data/data 符号链接，清一处即可）；④⑥ 在 DE 存储（锁屏也可读）。
    private val HOST = "/data/user/0/com.byd.aeri.caranywhere/files/bydhooker"
    private val TSM = "/data/user/0/com.miui.tsmclient/files/bydhooker"
    private val BT = "/data/user_de/0/com.xiaomi.bluetooth/files/bydhooker"
    private val SYS_EXEC = "/data/system/bydhk-exec/bydhooker"
    private val SYS_ISLAND = "/data/user_de/0/com.android.systemui/files/bydhooker"

    private val TARGETS: List<Target> = listOf(
        Target("宿主端", "$HOST/events.log", isSign = false),
        Target("宿主端签名", "$HOST/hook.sig", isSign = true),
        Target("小米智能卡", "$TSM/events.log", isSign = false),
        Target("小米智能卡签名", "$TSM/hook.sig", isSign = true),
        Target("蓝牙扩展", "$BT/events.log", isSign = false),
        Target("蓝牙扩展签名", "$BT/hook.sig", isSign = true),
        Target("system 侧", "$SYS_EXEC/events.log", isSign = false),
        Target("system 侧签名", "$SYS_EXEC/hook.sig", isSign = true),
        Target("三击 Hook", "/data/system/bydhk-triple.log", isSign = false),
        Target("超级岛", "$SYS_ISLAND/sysui.log", isSign = false),
        Target("超级岛签名", "$SYS_ISLAND/hook.sig", isSign = true),
    )

    /**
     * 清空**全部**日志。**阻塞**（含 su，最坏 8 s），必须在 IO 线程调用。
     */
    fun clearAll(): Result {
        // ① 本进程：走 EventLog（它还要清内存缓冲、fileBytes、探针签名，不能只截文件）
        val moduleCleared = try {
            EventLog.clear()
            true
        } catch (_: Throwable) {
            false
        }

        // ②~⑥ 一次性交给 su：逐条打印 OK/MISS/FAIL，避免 10 次 su 往返（每次都要等授权/建进程）
        val cmd = buildString {
            append("for f in")
            for (t in TARGETS) append(" '").append(t.path).append("'")
            append("; do ")
            append("if [ -e \"\$f\" ]; then ")
            append(": > \"\$f\" 2>/dev/null && echo \"OK|\$f\" || echo \"FAIL|\$f\"; ")
            append("else echo \"MISS|\$f\"; fi; done")
        }
        val out = RootShell.exec(cmd, timeoutSec = 12)
            ?: return Result(moduleCleared, rootOk = false, cleared = emptyList(), missed = emptyList(), failed = emptyList())

        val byPath = TARGETS.associateBy { it.path }
        val cleared = ArrayList<String>()
        val missed = ArrayList<String>()
        val failed = ArrayList<String>()
        for (line in out.lineSequence()) {
            val s = line.trim()
            if (s.isEmpty()) continue
            val i = s.indexOf('|')
            if (i <= 0) continue
            val tag = s.substring(0, i)
            val path = s.substring(i + 1)
            // 友好名：签名文件不单独计数，只把 events.log 的标签报给用户看
            val t = byPath[path] ?: continue
            when (tag) {
                "OK" -> if (!t.isSign) cleared.add(t.label)
                "MISS" -> if (!t.isSign) missed.add(t.label)
                else -> if (!t.isSign) failed.add(t.label)
            }
        }
        return Result(moduleCleared, rootOk = true, cleared = cleared, missed = missed, failed = failed)
    }
}
