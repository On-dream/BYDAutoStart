package com.bydhooker.autostart.core

import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import com.bydhooker.autostart.bridge.ConfigStore

/**
 * 「优化解锁体验」的扫描参数写入（3.5.1，`docs/47` §4.11）。
 *
 * 【为什么由模块 App 写，而不是蓝牙进程】用户 2026-11-27 的要求是「打开的瞬间 + 启动
 * 模块 App 的瞬间各写一次」——只有本进程能感知这两个瞬间。蓝牙进程那边
 * `OnSharedPreferenceChangeListener` 实测从不回调（docs/47 §4.8），要等下一帧或下一次
 * 亮灭屏，做不到"瞬间"。
 *
 * 【为什么能写】`Settings.Global.putInt` 需要 `WRITE_SECURE_SETTINGS`，普通 App 拿不到；
 * 本机有 KernelSU root，走 `su -c settings put global …`（与「三击电源键」同一套通道，
 * 见 [TripleSwitch]）。**不动** `fast_connect_ble_scan_mode`（语义未验证）。
 *
 * 【和 hook 侧的分工】
 * - 本类：① 开/关开关的瞬间 ② App 进程启动的瞬间；
 * - `BleScanPolicyHook.enforce()`：**屏幕切换之后**那一次（唯一能让提档对亮屏解锁生效的点，
 *   因为点亮屏幕时系统会把参数写回 200/3000）。
 * 两者写的是同一个目标值（66/660），幂等，不会互相打架。
 *
 * 【原值快照】沿用 hook 侧那份 `ble_orig.txt`（格式 `w,i,0`，位于蓝牙进程私有目录）。
 * 文件已存在就**绝不覆盖** —— 它记的是"系统原值"，被我们自己的 66/660 覆盖掉就再也
 * 恢复不回去了。
 *
 * 【为什么关闭时只在亮屏恢复】息屏的系统默认值本来就是 66/660（docs/47 §4.7），
 * 息屏时"恢复原值（200/3000）"等于把息屏占空比从 10% 降到 6.7%，比不动更差。
 */
object BleScanTune {

    const val BOOST_WINDOW = 66
    const val BOOST_INTERVAL = 660

    private const val K_WINDOW = "ble_scan_low_power_window_ms"
    private const val K_INTERVAL = "ble_scan_low_power_interval_ms"

    /** 蓝牙进程（uid 1002）的私有目录；`su` 可读写（root）。 */
    private const val BT_FILES = "/data/user_de/0/com.xiaomi.bluetooth/files/bydhooker"
    private const val ORIG_FILE = "$BT_FILES/ble_orig.txt"

    /** 「App 启动瞬间写一次」的幂等标记：每个进程只做一次。 */
    @Volatile
    private var launchApplied = false

    /** 开关状态的本地镜像（`bydhooker_ble_local`）。启动时用它判断，比 remote prefs 可靠。 */
    private const val LOCAL_SP = "bydhooker_ble_local"
    private const val K_BOOST_ON = "boostOn"

    /** 记录开关状态到本地 SP（`writeBleBoost` 里调；remote prefs 在本机会僵死，见 docs/47 §4.8）。 */
    fun rememberBoostOn(ctx: Context?, on: Boolean) {
        if (ctx == null) return
        try {
            ctx.getSharedPreferences(LOCAL_SP, Context.MODE_PRIVATE)
                .edit().putBoolean(K_BOOST_ON, on).apply()
        } catch (_: Throwable) {
        }
    }

    private fun boostOnFromLocal(ctx: Context): Boolean = try {
        ctx.getSharedPreferences(LOCAL_SP, Context.MODE_PRIVATE).getBoolean(K_BOOST_ON, false)
    } catch (_: Throwable) {
        false
    }

    /**
     * 打开/关闭「优化解锁体验」时调用（**阻塞**，务必在子线程）。
     *
     * @return true = 参数已是期望状态（或本来就不需要动）
     */
    fun applyBoost(ctx: Context?, on: Boolean): Boolean {
        if (ctx == null) return false
        val cur = readPair(ctx) ?: return false
        return if (on) applyOn(ctx, cur.first, cur.second) else restore(ctx, cur.first, cur.second)
    }

    /**
     * 模块 App 进程启动时调用一次（**内部起线程，不阻塞调用方**）。
     *
     * 只在「优化」开着时才写：关着的时候没有要施加的东西，不必白白跑一次 `su`。
     */
    fun applyBoostOnLaunch(ctx: Context?) {
        if (ctx == null || launchApplied) return
        launchApplied = true
        // 本地镜像优先：remote prefs 在本机实测会僵死（docs/47 §4.8），
        // 用它判断"开没开"可能出现"明明开着却没写"。
        if (!boostOnFromLocal(ctx) && !ConfigStore.bleBoost) return
        Thread({
            try {
                applyBoost(ctx, true)
            } catch (_: Throwable) {
            }
        }, "bydhooker-ble-boost-launch").apply { isDaemon = true }.start()
    }

    private fun applyOn(ctx: Context, w: Int, i: Int): Boolean {
        if (w == BOOST_WINDOW && i == BOOST_INTERVAL) {
            EventLog.debug("BLE_BOOST", "已是 66/660，无需改写")
            return true
        }
        // 快照：只在文件不存在时写（`test -f … ||`），绝不覆盖 hook 记下的系统原值
        execSuOk(
            "test -f $ORIG_FILE || { mkdir -p $BT_FILES && echo '$w,$i,0' > $ORIG_FILE; }",
        )
        val ok = execSuOk(
            "settings put global $K_WINDOW $BOOST_WINDOW; " +
                "settings put global $K_INTERVAL $BOOST_INTERVAL",
        )
        EventLog.info(
            "BLE_BOOST_APPLY",
            (if (ok) "App 侧已写入 66/660（10% 占空比）" else "App 侧写入失败（无 root？）") +
                "|was=$w/$i",
        )
        return ok
    }

    private fun restore(ctx: Context, w: Int, i: Int): Boolean {
        // 只有"当前正好是我们的 66/660"才恢复，绝不覆盖用户/别的模块自己设的值
        if (w != BOOST_WINDOW || i != BOOST_INTERVAL) {
            EventLog.debug("BLE_BOOST_SKIP", "当前非 66/660，无需恢复|now=$w/$i")
            return true
        }
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) {
            // 息屏默认就是 66/660，此刻恢复反而降档（见类注释）
            EventLog.debug("BLE_BOOST_SKIP", "息屏：66/660 是系统默认值，不恢复")
            return true
        }
        val orig = execSuOut("cat $ORIG_FILE 2>/dev/null")?.trim()
        val pair = parsePair(orig)
        if (pair == null) {
            EventLog.debug("BLE_BOOST_SKIP", "没有原值快照，无法恢复（保留 66/660）|raw=$orig")
            return true
        }
        val ok = execSuOk(
            "settings put global $K_WINDOW ${pair.first}; " +
                "settings put global $K_INTERVAL ${pair.second}",
        )
        EventLog.info(
            "BLE_BOOST_RESTORE",
            (if (ok) "优化关闭，已恢复扫描参数" else "恢复失败（无 root？）") +
                "：${pair.first}/${pair.second}|was=$w/$i",
        )
        return ok
    }

    /** 读当前生效的 window/interval（`Settings.Global` 读零权限）。 */
    private fun readPair(ctx: Context): Pair<Int, Int>? = try {
        val cr = ctx.contentResolver
        val w = Settings.Global.getInt(cr, K_WINDOW, -1)
        val i = Settings.Global.getInt(cr, K_INTERVAL, -1)
        if (w > 0 && i > 0) w to i else null
    } catch (_: Throwable) {
        null
    }

    /** 解析 `w,i,0`（hook 侧同一格式；只取前两段，第三段是旧版 mode，不再使用）。 */
    private fun parsePair(raw: String?): Pair<Int, Int>? {
        if (raw.isNullOrBlank()) return null
        val p = raw.split(",")
        if (p.size < 2) return null
        val w = p[0].trim().toIntOrNull() ?: return null
        val i = p[1].trim().toIntOrNull() ?: return null
        return if (w > 0 && i > 0) w to i else null
    }

    /** 执行一条 root 命令，只关心成败。 */
    private fun execSuOk(cmd: String): Boolean = runSu(cmd).first

    /** 执行一条 root 命令，取 stdout（失败返回 null）。 */
    private fun execSuOut(cmd: String): String? = runSu(cmd).let { if (it.first) it.second else null }

    /**
     * `@param` 用 **(exitCode == 0, stdout)** 表示结果。
     *
     * 【必须带 `-M`（全局挂载命名空间）】真机踩过：App 里的 `su` 默认在**调用者自己的**
     * 挂载命名空间里执行，读 `/data/user_de/0/com.xiaomi.bluetooth/...` 拿到的是**影子副本**。
     * 表现就是"快照明明是 `80,1200`，关闭优化后却恢复成 `200,3000`"（影子文件里是另一次
     * 施加前写的值）。这与 3.4.12 `SystemAssetPublisher` 落盘必须 `su -M` 是同一个坑。
     */
    private fun runSu(cmd: String): Pair<Boolean, String> {
        var p: Process? = null
        return try {
            p = Runtime.getRuntime().exec(arrayOf("su", "-M", "-c", cmd))
            try {
                p.outputStream.close()
            } catch (_: Throwable) {
            }
            val out = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            (p.exitValue() == 0) to out
        } catch (_: Throwable) {
            false to ""
        } finally {
            try {
                p?.destroy()
            } catch (_: Throwable) {
            }
        }
    }
}
