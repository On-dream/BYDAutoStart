package com.bydhooker.autostart.data

import android.content.Context
import android.provider.Settings

/**
 * 蓝牙扩展侧 Hook 的就绪标记（`docs/46` §8 降级显示用）。
 *
 * 【为什么需要】`com.xiaomi.bluetooth` 是**另一个进程**，模块 App 无法直接问它"hook 装上了没"。
 *
 * 【为什么不用 root 读文件（2026-11-25 真机否决）】
 * 初版实现：注入侧写 `files/bydhooker/ble.ready`，设置页用 `su -c cat` 读。
 * 实测**读不到** —— 同一条 `cat` 在 adb shell 里正常，但 App 进程 `Runtime.exec("su","-c",…)`
 * 拿回来的是空串（既非 null 也无内容），页面因此恒显示"未就绪"。
 * 假阴性比不显示更误导人（功能其实已经在跑），所以改用**零权限依赖的共享存储**：`Settings.Global`。
 *
 * 【写入方凭什么能写】`com.xiaomi.bluetooth` 是系统应用，实测持有
 * `WRITE_SECURE_SETTINGS`（granted=true，`docs/46` §3 F9），注入代码在它进程里即可写；
 * 而任何 App 都能**读** `Settings.Global` ⇒ 设置页零权限、毫秒级。
 *
 * 【防"上一轮的残留"】标记里带 `BOOT_COUNT`：手机重启后 BT 进程若没被注入，
 * 标记还停在上一轮的值 —— 与当前 BOOT_COUNT 不一致即视为未就绪，
 * 不会出现"关机前装好了、开机后没注入却显示就绪"的假阳性。
 */
object BleMarker {

    /** 标记键（值格式：`1|<bootCount>|<写入时刻毫秒>`）。 */
    private const val KEY_READY = "bydhk_ble_ready"

    /** 注入侧是否已装配完成。任意 Context 可用（模块 App 进程）。 */
    fun isHookReady(ctx: Context?): Boolean {
        if (ctx == null) return false
        return try {
            val raw = Settings.Global.getString(ctx.contentResolver, KEY_READY) ?: return false
            val parts = raw.split('|')
            if (parts.size < 2 || parts[0] != "1") return false
            val boot = parts[1].toIntOrNull() ?: return false
            val cur = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)
            boot == cur
        } catch (_: Throwable) {
            false
        }
    }

    /** 诊断用：把标记原值与当前 BOOT_COUNT 拼成一行（写日志，不上屏）。 */
    fun describe(ctx: Context?): String {
        if (ctx == null) return "ctx=null"
        return try {
            val raw = Settings.Global.getString(ctx.contentResolver, KEY_READY)
            val cur = Settings.Global.getInt(ctx.contentResolver, Settings.Global.BOOT_COUNT, -1)
            "raw=$raw|boot=$cur"
        } catch (t: Throwable) {
            "err=" + t.javaClass.simpleName
        }
    }
}
