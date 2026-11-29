package com.bydhooker.autostart.hook.ble;

import android.content.Context;
import android.os.PowerManager;

import com.bydhooker.autostart.bridge.ConfigStore;
import com.bydhooker.autostart.core.BleConfig;
import com.bydhooker.autostart.core.EventLog;

import java.io.File;
import java.lang.reflect.Method;

/**
 * BLE 执行源的**进程级环境**（跑在 `com.xiaomi.bluetooth` 内）。
 *
 * 【为什么单独一个类】
 * 6 个 hook 类都要「拿 Context / 问屏幕状态 / 取目标 MAC / 限流写日志」，
 * 集中一处后各 hook 只剩业务判断，也方便统一改口径（例如以后换缓存策略）。
 *
 * 【Context 怎么来】
 * `com.xiaomi.bluetooth` 是普通应用进程（persistent），有 Application，
 * 但项目既有坑是「装配期 currentApplication() 可能为 null」——所以懒加载 + 失败返回 null。
 * 拿不到 Context 时：日志降级为 logcat、屏幕状态保守按「亮屏」处理（宁可多判不可漏判）。
 */
public final class BleEnv {

    private static final String TAG = "BYDHK_BLE";

    private static volatile Context sCtx;
    private static volatile Boolean sScreenOn;
    private static volatile File sFilesDir;

    /** 目标 MAC 缓存：避免每帧解析字符串（配置变更时由 {@link #invalidateMac()} 失效）。 */
    private static volatile byte[] sMac;
    private static volatile String sMacSrc = "";

    private BleEnv() {
    }

    public static void attach(Context ctx, File filesDir) {
        if (ctx != null && sCtx == null) {
            try {
                Context app = ctx.getApplicationContext();
                sCtx = app != null ? app : ctx;
            } catch (Throwable t) {
                sCtx = ctx;
            }
        }
        if (filesDir != null && sFilesDir == null) sFilesDir = filesDir;
        // 拿到 Context 的第一时间补写就绪标记（装配期 often 拿不到，见 ensureReadyMarker）
        if (sCtx != null) {
            ensureReadyMarker();
            // 岛事件发射端也要 Context（ContentResolver.call 需要）：
            // 蓝牙进程里 currentApplication() 早期可能为 null，拿不到就静默丢事件
            // ⇒ 表现为"上电成功但没岛"（2026-11-26 排查的第二个原因）。
            try {
                com.bydhooker.autostart.island.IslandContext.attach(sCtx);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 写「BL E hook 已就绪」标记到 `Settings.Global`（**幂等，每进程一次**）。
     *
     * 【为什么不在装配时就写】实测 `ActivityThread.currentApplication()` 在注入早期返回 null，
     * 装配期根本没有 Context。于是改成「谁先拿到 Context 谁来写」：
     * ① 装配时试 `getSystemContext()`（多数设备可用）；
     * ② 屏幕广播 `onReceive(Context, Intent)` 的第一入参是**真实 Context**，兜底走这条。
     * 通常在开机后第一次亮灭屏之前就会完成，用户打开 BLE 页时一定已写好。
     *
     * 【为什么不写文件】设置页在另一个 UID，读不到本进程私有目录；`su -c cat` 实测拿回空串。
     * 本进程持 `WRITE_SECURE_SETTINGS`，写 Global 对设置页是零权限读取。
     */
    private static volatile boolean sMarked;

    private static void ensureReadyMarker() {
        if (sMarked) return;
        Context c = sCtx;
        if (c == null) return;
        try {
            int boot = android.provider.Settings.Global.getInt(
                    c.getContentResolver(),
                    android.provider.Settings.Global.BOOT_COUNT, -1);
            android.provider.Settings.Global.putString(
                    c.getContentResolver(), "bydhk_ble_ready",
                    "1|" + boot + "|" + System.currentTimeMillis());
            sMarked = true;
            log("BLE_READY", "就绪标记已写入 Settings.Global（boot=" + boot + "）");
        } catch (Throwable t) {
            warn("BLE_READY", "写就绪标记失败：" + t.getClass().getSimpleName()
                    + "|" + t.getMessage());
        }
    }

    public static Context ctx() {
        Context c = sCtx;
        if (c != null) return c;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getMethod("currentApplication");
            Object app = m.invoke(null);
            if (app instanceof Context) {
                sCtx = (Context) app;
                return sCtx;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    public static File filesDir() {
        File f = sFilesDir;
        if (f != null) return f;
        Context c = ctx();
        if (c != null) {
            try {
                sFilesDir = c.getFilesDir();
            } catch (Throwable ignored) {
            }
        }
        return sFilesDir;
    }

    /** 屏幕是否亮着。拿不到 PowerManager 时按「亮」处理（亮屏审慎：判定更激进，但不漏解锁）。 */
    public static boolean screenOn() {
        Boolean v = sScreenOn;
        if (v != null) return v;
        try {
            Context c = ctx();
            if (c != null) {
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    v = pm.isInteractive();
                    sScreenOn = v;
                    return v;
                }
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    /** 屏幕开关事件（来源：`MiuiScanManagerV2$d.onReceive`）。 */
    public static void setScreenOn(boolean on) {
        Boolean old = sScreenOn;
        sScreenOn = on;
        if (old != null && old != on) {
            // 选哪条路，取决于「息屏期间到底判不判」：
            //
            // ① 息屏期间**不判**（息屏可用关 / 夜间关的夜间时段）：
            //    → 息屏那一刻复位（会话结束）；**亮屏时不无条件复位**（3.4.5），
            //      先看"息屏期间最后一帧"离现在多久、信号多强：够近够强说明人一直在
            //      旁边（车内坐着 / 锁车没走），就不算新会话，本轮不触发。
            //      3.4.3/3.4.4 是亮屏无条件复位再查 powerGear，而 powerGear 的 0/1
            //      语义未知（实测"解锁后门没开"就是 1），分不清"熄火在车内"和
            //      "熄火锁车走人"，导致车内亮屏又解锁一次（2026-11-26 14:50 实车）。
            // ② 息屏期间**照判**（息屏可用开）：
            //    → 只清窗口（3.4.2 口径）。息屏有帧、能拿到离开证据，状态必须保留，
            //      否则车内亮屏立刻重复解锁（2026-11-26 11:12 实车 bug）。
            boolean screenOffJudged = BleConfig.INSTANCE.shouldJudge(false);
            if (!screenOffJudged) {
                if (on) {
                    // enter 用亮屏口径：判断"这帧算不算近"跟息屏时用哪套阈值无关
                    boolean kept = com.bydhooker.autostart.core.BleHitDetector.INSTANCE
                            .onScreenOn(BleConfig.INSTANCE.enterFor(true));
                    if (!kept) {
                        log("BLE_SCREEN", "亮屏（新会话：失联够久/信号已弱，状态机已复位）");
                    }
                } else {
                    com.bydhooker.autostart.core.BleHitDetector.INSTANCE.onScreenOff();
                    log("BLE_SCREEN", "息屏（口袋模式=" + ConfigStore.INSTANCE.getBlePocket()
                            + "，本模式不判进入）");
                }
            } else {
                com.bydhooker.autostart.core.BleHitDetector.INSTANCE.onScopeChanged();
                log("BLE_SCREEN", on ? "亮屏（用亮屏阈值）" : "息屏（口袋模式="
                        + ConfigStore.INSTANCE.getBlePocket() + "）");
            }
        }
    }

    /** 目标 MAC（6 字节）；未配置/非法返回 null。字符串变化时自动重解析。 */
    public static byte[] targetMac() {
        String src = ConfigStore.INSTANCE.getBleMac();
        if (src == null || src.isEmpty()) return null;
        if (src.equals(sMacSrc)) {
            byte[] cached = sMac;
            if (cached != null) return cached;
        }
        byte[] parsed = BlePayload.parseMac(src);
        sMacSrc = src;
        sMac = parsed;
        return parsed;
    }

    public static void invalidateMac() {
        sMacSrc = "";
        sMac = null;
    }

    // ---- 日志：统一走 EventLog（已含 512 KB 轮转 + 导出链），额外做限流 ----

    private static volatile long sLastFrameLogTs;
    private static final long FRAME_LOG_GAP_MS = 5000L;

    /** 关键事件：不限流。 */
    public static void log(String tag, String msg) {
        try {
            EventLog.INSTANCE.info(tag, msg);
        } catch (Throwable ignored) {
        }
        android.util.Log.i(TAG, tag + "|" + msg);
    }

    public static void warn(String tag, String msg) {
        try {
            EventLog.INSTANCE.warn(tag, msg);
        } catch (Throwable ignored) {
        }
        android.util.Log.w(TAG, tag + "|" + msg);
    }

    /**
     * 常规帧：**每 5 s 最多一行**。
     *
     * 探针实测的硬结论：逐帧 `Log.i` 会把扫描回调线程拖慢（`docs/44` §10.7）。
     * 状态跃迁 / 触发 / 异常一律走 {@link #log(String, String)}，不受此限。
     */
    public static void frame(String msg) {
        long now = System.currentTimeMillis();
        if (now - sLastFrameLogTs < FRAME_LOG_GAP_MS) return;
        sLastFrameLogTs = now;
        try {
            EventLog.INSTANCE.debug("BLE_FRAME", msg);
        } catch (Throwable ignored) {
        }
    }
}
