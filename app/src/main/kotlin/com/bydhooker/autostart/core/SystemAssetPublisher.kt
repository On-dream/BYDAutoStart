package com.bydhooker.autostart.core

import android.content.Context
import com.bydhooker.autostart.bridge.ConfigStore
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * 把 system 侧执行层需要的**全部资产**发布到 `/data/system/bydhk/`（架构 C，`docs/34` §5 N1/N4）。
 *
 * 【为什么必须有这一环】
 * · **so**：真机实测（ArchCProbe v3，2026-11-13 14:57），system_server 里 `System.load`
 *   一个 `/data/system/` 下的 so 会报 `dlopen ... Permission denied` ——
 *   根因是 **SELinux 上下文**：该目录默认 `system_data_file`，而 `system_server` 对它没有
 *   `file:execute`。改成 `system_file`（`/system/lib64` 那些库的上下文）后**同一个文件立刻能加载**，
 *   且**重启后仍然保持**（`restorecon` 不扫这个目录）。
 *   但 `chcon` 要 root，而 **system_server 没有 root** ⇒ 只能由模块 App（KSU root）发布。
 * · **凭据**：模块侧的 `cred.bin` / `cred.salt` 在自己的 `filesDir`，system_server 读不到。
 *   复制过去后 `chown 1000:1000 && chmod 600` —— 只让 system_server 读得到，其他 App 读不到。
 * · **配置**：模块进程靠 remote prefs 推送，system 侧拿不到；改走文件 `config.txt`。
 *
 * 【权限设计】
 * | 文件 | 属主/权限 | 理由 |
 * |---|---|---|
 * | `cred.bin` / `cred.salt` | `1000:1000 0600` | 只有 system_server（uid 1000）可读 |
 * | `config.txt` | `0644` | 不含敏感信息（三击开关在 Settings.Global，不走这里） |
 * | `libwbsk_crypto_tool.so` | `0755` + `system_file` 上下文 | 要能被 `dlopen` |
 *
 * 【幂等】每次调用都重做一遍（so/凭据升级后必须重新 chcon / 复制）。
 * 耗时几百毫秒（含一次 su），**必须在后台线程调用**。
 */
object SystemAssetPublisher {

    /** system 侧工作目录（DE）。 */
    const val DEST_DIR = "/data/system/bydhk"

    const val SO_NAME = "libwbsk_crypto_tool.so"

    private const val SO_ENTRY = "lib/arm64-v8a/$SO_NAME"

    /** 自己的临时中转目录（模块 App 进程可写；su 只能读普通权限文件）。 */
    private const val TMP_DIR = "bydhooker-publish"

    @Volatile
    var lastResult: String = "未执行"

    /**
     * 发布资产（so + 凭据 + 配置）。**在后台线程调用**。
     */
    fun publish(ctx: Context) {
        try {
            val tmpDir = File(ctx.filesDir, TMP_DIR).apply { mkdirs() }
            val steps = ArrayList<String>()

            // ① 配置快照（先写临时文件，再由 root 复制）
            val cfg = File(tmpDir, "config.txt")
            cfg.writeText(buildConfigText(), Charsets.UTF_8)
            steps.add("rm -f $DEST_DIR/config.txt")
            steps.add("cp ${cfg.absolutePath} $DEST_DIR/config.txt")

            // ② 白盒 so
            val apk = moduleApkPath(ctx)
            val so = File(tmpDir, SO_NAME)
            if (apk != null && extract(apk, so)) {
                // ⚠️ **必须先 rm 再 cp**：目标文件上一次已被 chcon 成 `system_file`，
                // 而该类型对写是不可写的（SELinux 只给 system_file:read/execute）。
                // `cp -f` 打开它会被拒 → 兜底 unlink 重建 → 新 inode 继承目录默认的
                // `system_data_file` → 若随后的 chcon 再失败，so 就再也加载不了。
                // 先删后拷能绕开「打开一个不可写的旧 inode」这一步。
                steps.add("rm -f $DEST_DIR/so/$SO_NAME")
                steps.add("cp ${so.absolutePath} $DEST_DIR/so/$SO_NAME")
            } else {
                steps.add("echo SKIP_SO")
            }

            // ③ 凭据（模块自己的那一份）—— **无条件先 rm 旧文件**（v3.0.4）：
            //    旧行为在「模块侧没有凭据」时只 echo SKIP_CRED，不清 system 侧残留 ⇒
            //    用户清除凭据后 /data/system/bydhk/cred.bin 还在，system_server
            //    重启后又会把残留凭据装回来，NFC/三击照样能上电。
            steps.addAll(credentialSteps(ctx))

            // ⚠️ chcon / chmod **不能屏蔽 stderr**：上一版把错误丢了，
            // 结果 system 侧只看到「dlopen Permission denied」，而真正的原因
            // （chcon 没生效）压根没进日志（2026-11-13 15:55 踩过）。
            val cmd = buildString {
                append("mkdir -p $DEST_DIR $DEST_DIR/so; ")
                append(steps.joinToString("; "))
                append("; chmod 644 $DEST_DIR/config.txt; ")
                append("chmod 755 $DEST_DIR/so/$SO_NAME; ")
                append("chcon u:object_r:system_file:s0 $DEST_DIR/so/$SO_NAME; ")
                // 自检要看 **so 所在的那个目录**：v2.0.47 把 so 隔离到 `so/` 子目录，
                // 而这里原来只 `ls $DEST_DIR`（父目录）⇒ 输出里根本没有 so 那一行，
                // `contains(SO_NAME)` 恒 false ⇒ 每次发布都误报「未见 system_file 上下文」，
                // 把真正的问题（发布失败）淹没掉。父目录也一起列，便于看凭据/config 的权限。
                append("echo '--- ls -lZ ---'; ls -lZ $DEST_DIR; ls -lZ $DEST_DIR/so; ")
            }
            val out = execSu(cmd)
            lastResult = if (out.ok) "已发布|${out.text.trim()}" else "失败|${out.text.trim()}"
            // 自检：so 的上下文必须是 system_file，否则 system_server 一定加载不了
            val ctxOk = out.text.contains("system_file") && out.text.contains(SO_NAME)
            if (out.ok && ctxOk) {
                EventLog.info("SYS_PUBLISH", "system 侧资产已就位（so 上下文已确认 system_file）")
            } else if (out.ok) {
                EventLog.error("SYS_PUBLISH",
                    "发布命令成功但**未见 system_file 上下文**，system_server 会加载失败|${out.text.trim().takeLast(400)}")
            } else {
                EventLog.error("SYS_PUBLISH", "发布失败：${out.text.trim().takeLast(400)}")
            }
        } catch (t: Throwable) {
            lastResult = t.javaClass.simpleName + ":" + t.message
            EventLog.error("SYS_PUBLISH_ERR", lastResult)
        }
    }

    /** 配置文本：键名必须与 `BridgeContract` 一致，`ConfigStore.syncFromSnapshot` 才认。 */
    private fun buildConfigText(): String = buildString {
        append("enabled=").append(ConfigStore.enabled).append("\n")
        append("mode=").append(ConfigStore.mode).append("\n")
        append("windowSeconds=").append(ConfigStore.windowSeconds).append("\n")
        append("pollIntervalMs=").append(ConfigStore.pollIntervalMs).append("\n")
        // 6.3.0（docs/125）：三击上电独立配置（与 APP 的 enabled/mode 剥离）
        append("tripleAutoPower=").append(ConfigStore.tripleAutoPower).append("\n")
        append("triplePowerMode=").append(ConfigStore.triplePowerMode).append("\n")
    }

    // ---------------------------------------------------------------- 只同步配置（v3.3.2）

    /** 防抖后的发布任务（单线程，取消旧的再排新的）。 */
    @Volatile
    private var cfgPending: java.util.concurrent.ScheduledFuture<*>? = null

    /** 待发布的**最新**配置文本（防抖期间被覆盖，执行时取最后一份）。 */
    @Volatile
    private var cfgPendingText: String? = null
    private val cfgLock = Any()

    private val cfgExec: java.util.concurrent.ScheduledExecutorService =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "bydhooker-cfg-publish").apply { isDaemon = true }
        }

    /**
     * 设置项变更后，把 **`config.txt` 重新发布一次**（v3.3.2 修「改模式三击不跟着变」）。
     *
     * 【为什么必须有这一步】三击/刷卡的执行层跑在 `system_server` / `tsmclient` 里，
     * 它们**没有 remote prefs 通道**，只能读 `/data/system/bydhk/config.txt`
     * （`ExecConfig.reloadIfChanged()` 按 mtime 重载）。而这个文件原先**只在模块 App
     * 启动时**发布一次（[publish]），所以设置页改完 `mode` / `enabled` / 窗口参数后，
     * 三击仍旧按旧值执行 —— 2026-11-25 两份用户日志实证（改 M2 后三击仍 `mode=M1`）。
     *
     * 【为什么必须显式传 [text]（v3.3.3 修正）】v3.3.2 初版在这里读 `ConfigStore`，
     * 结果更糟：`ConfigStore` 在**模块 App 进程**里只是「启动时 `syncFromSnapshot` 的快照」，
     * UI 改值不走它（它只由宿主进程的 remote prefs 监听更新）。
     * 实测 12:13:58 prefs 已是 `mode=M1`，12:13:59 发布出去的仍是 `mode=M2` ——
     * 等于把旧值「固化」进文件。⇒ 文本必须由**调用方**用当前 UI 状态生成。
     *
     * 【防抖】滑块（窗口/轮询）拖动会连续写，600 ms 内只发最后一版，
     * 避免几十次 su 和日志刷屏。
     */
    fun requestConfigPublish(ctx: Context?, text: String, delayMs: Long = 600L) {
        if (ctx == null) {
            return
        }
        val app = ctx.applicationContext ?: ctx
        cfgPendingText = text
        synchronized(cfgLock) {
            cfgPending?.cancel(false)
            cfgPending = cfgExec.schedule({
                val latest = cfgPendingText ?: text
                try {
                    publishConfigOnly(app, latest)
                } catch (_: Throwable) {
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * 只发布 `config.txt`（不碰 so / 凭据）。**阻塞**，只能在后台线程。
     *
     * 失败必须留证：否则表现与「改了不生效」完全一样，下次还得从头查。
     */
    fun publishConfigOnly(ctx: Context, text: String) {
        try {
            val tmpDir = File(ctx.filesDir, TMP_DIR).apply { mkdirs() }
            val cfg = File(tmpDir, "config.txt")
            cfg.writeText(text, Charsets.UTF_8)
            val cmd = "mkdir -p $DEST_DIR; " +
                    "rm -f $DEST_DIR/config.txt; " +
                    "cp ${cfg.absolutePath} $DEST_DIR/config.txt; " +
                    "chmod 644 $DEST_DIR/config.txt"
            val out = execSu(cmd)
            val flat = text.trim().replace("\n", "|")
            if (out.ok) {
                EventLog.info("CFG_PUBLISH", "配置已同步到 system 侧|$flat")
            } else {
                EventLog.error("CFG_PUBLISH",
                    "配置同步失败（三击仍按旧配置执行）|$flat|${out.text.trim().takeLast(200)}")
            }
        } catch (t: Throwable) {
            EventLog.error("CFG_PUBLISH_ERR", t.javaClass.simpleName + ":" + t.message)
        }
    }

    // ---------------------------------------------------------------- BLE 配置（v3.4.12）

    /**
     * 蓝牙侧配置目录（BT 进程自己的 files 目录，它读得到；模块 App 靠 su 写）。
     *
     * 【为什么要落到这里，而不是继续只靠 remote prefs】
     * 2026-11-27 实测：`com.xiaomi.bluetooth` 进程里的 remote prefs 是「只读镜像 + 增量 diff」，
     * 11-26 23:43 之后**一次推送都没收到**，`getAll()` 也一直返回旧值
     * ⇒ 用户在设置页把阈值改成 -80、口袋阈值 -85、打开口袋模式，蓝牙侧全是旧值，
     * 表现为「走到车边等几秒才解锁」「改了没反应」，只能重启蓝牙才能救。
     *
     * 而 `/data/system/bydhk/config.txt` 那条「root 写文件 → 执行层读文件」的通道
     * **从来没有出过这个问题**（三击改窗口即时生效）—— 因为它每次都是全量、无 diff。
     * 所以 BLE 配置照抄这一套：设置页写文件，BT 侧在每次 refresh 时读。
     */
    const val BT_CFG_DIR = "/data/user_de/0/com.xiaomi.bluetooth/files/bydhooker"

    /** 蓝牙进程（uid 1002）的属主，读自己目录里的文件。 */
    private const val BT_UID = "1002"

    @Volatile
    private var blePending: java.util.concurrent.ScheduledFuture<*>? = null

    @Volatile
    private var blePendingText: String? = null
    private val bleLock = Any()

    /** 独立的单线程：BLE 配置发布不能和 system 侧发布会互相阻塞。 */
    private val bleExec: java.util.concurrent.ScheduledExecutorService =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "bydhooker-ble-cfg-publish").apply { isDaemon = true }
        }

    /**
     * 防抖发布 BLE 配置（滑块拖动会连续写，600 ms 内只发最后一版）。
     * 文本必须由调用方用当前 UI 状态生成（同 [requestConfigPublish] 的教训）。
     */
    fun requestBleConfigPublish(ctx: Context?, text: String, delayMs: Long = 600L) {
        if (ctx == null) return
        val app = ctx.applicationContext ?: ctx
        blePendingText = text
        synchronized(bleLock) {
            blePending?.cancel(false)
            blePending = bleExec.schedule({
                val latest = blePendingText ?: text
                try {
                    publishBleConfigOnly(app, latest)
                } catch (_: Throwable) {
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * 只发布 `ble_cfg.txt`。**阻塞**，只能在后台线程。
     *
     * 失败必须留证（`BLE_CFG_PUBLISH` 带 error）：否则表现和「改了不生效」完全一样。
     */
    fun publishBleConfigOnly(ctx: Context, text: String) {
        try {
            val tmpDir = File(ctx.filesDir, TMP_DIR).apply { mkdirs() }
            val cfg = File(tmpDir, "ble_cfg.txt")
            cfg.writeText(text, Charsets.UTF_8)
            val expect = text.toByteArray(Charsets.UTF_8).size

            // 【必须 su -M（2026-11-27 实测）】KernelSU 的 `su` **默认进入调用者的挂载命名空间**，
            // 而 App 进程里 `/data/user_de/0/com.xiaomi.bluetooth` 并不是蓝牙进程看到的那份。
            // 于是 `mkdir -p` + `cp` 全都"成功"（退出码 0），文件却落在影子目录里：
            // 模块日志写"已落盘"，蓝牙侧 `src=prefs` 始终读不到 —— 排查了两小时。
            // `-M` 强制全局命名空间；`--mount-master` 是同一选项的长名。
            //
            // 用 `cat >` 而不是 `cp`：跨 uid/跨 SELinux 域时 cp 会连带权限位，
            // 重定向则只写内容，后面的 chown/chmod 再统一收拾。
            val inner = "mkdir -p $BT_CFG_DIR && " +
                    "cat '${cfg.absolutePath}' > $BT_CFG_DIR/ble_cfg.txt && " +
                    "chown $BT_UID:$BT_UID $BT_CFG_DIR && chmod 775 $BT_CFG_DIR && " +
                    "chown $BT_UID:$BT_UID $BT_CFG_DIR/ble_cfg.txt && " +
                    "chmod 644 $BT_CFG_DIR/ble_cfg.txt && " +
                    "restorecon -R $BT_CFG_DIR 2>/dev/null; " +
                    "stat -c %s $BT_CFG_DIR/ble_cfg.txt 2>/dev/null"

            val out = execSu(inner, mountMaster = true)
            // 校验字节数：退出码 0 不代表内容对（截断/写进影子目录都会是 0）
            val size = out.text.trim().lines().lastOrNull()?.trim()?.toIntOrNull() ?: -1
            val flat = text.trim().replace('\n', '|')
            if (out.ok && size == expect) {
                EventLog.info("BLE_CFG_PUBLISH", "BLE 配置已落到蓝牙侧（$size B）|$flat")
            } else {
                EventLog.error("BLE_CFG_PUBLISH",
                    "BLE 配置发布失败（蓝牙侧仍用旧值，重启蓝牙可强制重读）|"
                        + "expect=$expect,got=$size,ok=${out.ok}|$flat|"
                        + out.text.trim().takeLast(200))
            }
        } catch (t: Throwable) {
            EventLog.error("BLE_CFG_PUBLISH_ERR", t.javaClass.simpleName + ":" + t.message)
        }
    }

    /**
     * 凭据发布步骤：**无条件先 rm system 侧旧文件**（v3.0.4）。
     *
     * 【为什么 rm 不能放在 if 里】模块侧没有凭据时（用户已清除）也必须清掉
     * `/data/system/bydhk/cred.bin` 残留，否则 system_server 重启后会把残留
     * 凭据装回来 —— 「清除凭据」就只清了一半（与 2026-11-09 宿主那次同型）。
     */
    private fun credentialSteps(ctx: Context): List<String> {
        val credBin = File(ctx.filesDir, "cred.bin")
        val credSalt = File(ctx.filesDir, "cred.salt")
        val steps = ArrayList<String>()
        steps.add("rm -f $DEST_DIR/cred.bin $DEST_DIR/cred.salt")
        if (credBin.exists() && credSalt.exists()) {
            steps.add("cp ${credBin.absolutePath} $DEST_DIR/cred.bin")
            steps.add("cp ${credSalt.absolutePath} $DEST_DIR/cred.salt")
            steps.add("chown 1000:1000 $DEST_DIR/cred.bin $DEST_DIR/cred.salt")
            steps.add("chmod 600 $DEST_DIR/cred.bin $DEST_DIR/cred.salt")
        } else {
            steps.add("echo SKIP_CRED")
        }
        return steps
    }

    /**
     * 只同步凭据两份文件到 system 侧（v3.0.4；**后台线程调用**）。
     *
     * 调用点：授权流程 `persistCredentials` 末尾（新 token 立即下发，不再等
     * 「下次模块 App 启动 + 重启手机」）、`clearCredentials` 末尾（残留立即清掉）。
     * 失败只记日志 —— 还有「下次 publish」和 system 侧 `reloadIfFileChanged` 兜底。
     */
    fun publishCredentialsOnly(ctx: Context) {
        try {
            val cmd = "mkdir -p $DEST_DIR; " + credentialSteps(ctx).joinToString("; ")
            val out = execSu(cmd)
            if (out.ok) {
                EventLog.info("SYS_PUBLISH_CRED", "system 侧凭据已同步（rm+cp+chown）")
            } else {
                EventLog.error("SYS_PUBLISH_CRED", "同步失败：${out.text.trim().takeLast(200)}")
            }
        } catch (t: Throwable) {
            EventLog.error("SYS_PUBLISH_CRED_ERR", t.javaClass.simpleName)
        }
    }

    /** 本模块 APK 的绝对路径。 */
    private fun moduleApkPath(ctx: Context): String? = try {
        ctx.packageManager.getApplicationInfo(ctx.packageName, 0).sourceDir
    } catch (t: Throwable) {
        null
    }

    /** 从 APK 解出 so，返回是否成功。 */
    private fun extract(apkPath: String, out: File): Boolean = try {
        java.util.zip.ZipFile(apkPath).use { zf ->
            val e = zf.getEntry(SO_ENTRY)
            if (e == null) {
                false
            } else {
                zf.getInputStream(e).use { ins ->
                    FileOutputStream(out).use { fos -> ins.copyTo(fos) }
                }
                true
            }
        }
    } catch (t: Throwable) {
        false
    }

    private class SuResult(val ok: Boolean, val text: String)

    /** 执行一条 root 命令，最多等 8 秒。 */
    /**
     * @param mountMaster true = `su -M`（KernelSU 的全局挂载命名空间）。
     *        写蓝牙自己目录**必须**为 true，否则写进 App 的挂载视图（静默成功、对方看不到）。
     */
    private fun execSu(cmd: String, mountMaster: Boolean = false): SuResult {
        var p: Process? = null
        return try {
            val argv = if (mountMaster) arrayOf("su", "-M", "-c", cmd) else arrayOf("su", "-c", cmd)
            p = Runtime.getRuntime().exec(argv)
            val done = p.waitFor(8, TimeUnit.SECONDS)
            if (!done) {
                SuResult(false, "su 超时")
            } else {
                val out = try {
                    p.inputStream.bufferedReader().readText()
                } catch (t: Throwable) {
                    ""
                }
                SuResult(p.exitValue() == 0, out)
            }
        } catch (t: Throwable) {
            SuResult(false, t.javaClass.simpleName + ":" + t.message)
        } finally {
            try {
                p?.inputStream?.close()
                p?.errorStream?.close()
                p?.outputStream?.close()
            } catch (_: Throwable) {
            }
            p?.destroy()
        }
    }
}
