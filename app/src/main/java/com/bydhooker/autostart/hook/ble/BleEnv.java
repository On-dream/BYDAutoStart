package com.bydhooker.autostart.hook.ble;

import android.content.Context;
import android.os.PowerManager;

import com.bydhooker.autostart.bridge.ConfigStore;
import com.bydhooker.autostart.core.EventLog;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.IdentityHashMap;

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
    /** `sScreenOn` 是否来自「亮灭屏事件」（true = 永久可信；false = 轮询值，5 s 过期）。 */
    private static volatile boolean sScreenFromEvent;
    private static volatile long sScreenPollTs;
    private static final long SCREEN_POLL_MS = 5000L;
    private static volatile long sCtxTryTs;
    private static volatile long sAttachFromTs;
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
            // 顺手自己注册一份亮灭屏广播：宿主接收器（OS3 上名字每版都变）挂不上时，
            // 屏幕状态就永远靠猜；自己注册一份与混淆名完全无关。见 BleScreenWatch。
            try {
                BleScreenWatch.ensure(sCtx);
            } catch (Throwable ignored) {
            }
            if (!sCtxLogged) {
                sCtxLogged = true;
                String pkg = "?";
                try {
                    pkg = sCtx.getPackageName();
                } catch (Throwable ignored) {
                }
                log("BLE_CTX", "本包 Context 已就绪|pkg=" + pkg
                        + "|screenWatch=" + (BleScreenWatch.registered() ? 1 : 0));
                // 装配期没 Context ⇒ 提档那一次对账被跳过了，这里补一次（enforce 幂等）
                try {
                    BleScanPolicyHook.enforce();
                } catch (Throwable ignored) {
                }
            }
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
    private static volatile boolean sCtxLogged;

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

    /** 已经有了本包 Context（**廉价的**：一次 volatile 读，供每帧调用的路径用）。 */
    public static boolean hasCtx() {
        return sCtx != null;
    }

    public static Context ctx() {
        Context c = sCtx;
        if (c != null) return c;
        // 每帧都会问一次：`Class.forName` + 反射调用不便宜，2 s 内只试一次
        long now = System.currentTimeMillis();
        if (now - sCtxTryTs < 2000L) return null;
        sCtxTryTs = now;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getMethod("currentApplication");
            Object app = m.invoke(null);
            if (app instanceof Context) {
                attach((Context) app, null);
                return sCtx;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ---------------- Context 兜底：从任意宿主对象沿引用找（4.1.1） ----------------

    private static final Object ATTACH_LOCK = new Object();

    /**
     * 从宿主对象（扫描回调 `this`、会话的 arg2、Manager 实例…）沿引用找本包 Context。
     *
     * 【为什么需要】OS3 上「拿 Context」的两条老路都可能断：
     * ① `ActivityThread.currentApplication()` 在注入早期为 null；
     * ② 屏幕广播 / Service 生命周期的 hook 都要求**那个方法之后再被调用一次**——
     *    而我们是在进程已经跑起来之后才注入的，`onCreate` 早就过了、接收器也早就注册好了，
     *    于是这台机器上 `BLE_READY` 一直是 `hookReady=false|raw=null`（用户机实测）。
     *
     * 【为什么能用】扫描回调必然会持续被调用，而它一定通过某个字段引用着
     * 「提供扫描三件套」的管理器，管理器的构造入参就是本包 Context
     * （OS3 实测 `h6.f10722a` → `j6.f11499k` 两级）。所以沿字段走 2~3 跳就能拿到，
     * **完全不需要知道任何混淆名**。
     *
     * 【安全】只在 `sCtx == null` 时走；节点数/深度都封顶；任何异常吞掉。
     * 调用点全在 Hook 回调里，绝不能因为找 Context 把宿主搞崩。
     */
    public static void tryAttachFrom(Object root) {
        if (sCtx != null || root == null) return;
        // 每帧都会走到这里（sCtx 为 null 时），引用遍历本身要反射，节流到 3 s 一次；
        // 真正的帧流密度是几十帧/秒，节流后一次尝试就够用了。
        long now = System.currentTimeMillis();
        if (now - sAttachFromTs < 3000L) return;
        synchronized (ATTACH_LOCK) {
            if (sCtx != null) return;
            sAttachFromTs = now;
            Context c = findContext(root);
            if (c != null) attach(c, null);
        }
    }

    /** 引用遍历：BFS、深度 ≤3、节点 ≤48，跳过 JDK 内部类与明显无关的类型。 */
    private static Context findContext(Object root) {
        IdentityHashMap<Object, Integer> seen = new IdentityHashMap<>();
        ArrayDeque<Object> q = new ArrayDeque<>();
        q.add(root);
        seen.put(root, 0);
        int visited = 0;
        while (!q.isEmpty() && visited < 48) {
            Object o = q.pollFirst();
            int depth = seen.get(o) == null ? 0 : seen.get(o);
            visited++;
            try {
                Context hit = asOurContext(o);
                if (hit != null) return hit;
            } catch (Throwable ignored) {
            }
            if (depth >= 3) continue;
            for (Class<?> k = o.getClass(); k != null && k != Object.class; k = k.getSuperclass()) {
                String kn = k.getName();
                // 宿主自己的类都值得看一眼；java.*/kotlin.* 内部结构没有意义，直接停
                if (kn.startsWith("java.") || kn.startsWith("kotlin.") || kn.startsWith("android.os.")) break;
                Field[] fs;
                try {
                    fs = k.getDeclaredFields();
                } catch (Throwable t) {
                    continue;
                }
                for (Field f : fs) {
                    try {
                        if (Modifier.isStatic(f.getModifiers())) continue;
                        Class<?> t = f.getType();
                        if (t.isPrimitive() || t == String.class || t == Class.class) continue;
                        f.setAccessible(true);
                        Object v = f.get(o);
                        if (v == null || seen.containsKey(v)) continue;
                        seen.put(v, depth + 1);
                        if (asOurContext(v) != null) return (Context) v;
                        if (depth + 1 < 3 && !v.getClass().isArray()
                                && !(v instanceof java.util.Collection)
                                && !(v instanceof java.util.Map)) {
                            q.addLast(v);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return null;
    }

    /** 只认「本包」的 Context：系统上下文包名是 `android`，拿它写 Settings.Global 会被拒。 */
    private static Context asOurContext(Object o) {
        if (!(o instanceof Context)) return null;
        if (o instanceof android.app.Application) return (Context) o;
        try {
            String pn = ((Context) o).getPackageName();
            if (pn != null && !"android".equals(pn)) return (Context) o;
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

    /**
     * 屏幕是否亮着。
     *
     * 【缓存口径】只有「亮灭屏事件」给的答案才永久可信（`sScreenFromEvent`）；
     * 靠 `isInteractive()` 读到的答案会过期（用户息屏后没有任何事件喂进来时，
     * 老实现会把"亮"永久缓存下去，于是息屏也按亮屏阈值判、并且永远记得错过），
     * 所以轮询值只保留 5 s。
     *
     * 拿不到 PowerManager 时按「亮」处理（亮屏审慎：判定更激进，但不漏解锁）。
     */
    public static boolean screenOn() {
        Boolean v = sScreenOn;
        if (v != null && sScreenFromEvent) return v;
        long now = System.currentTimeMillis();
        if (v != null && now - sScreenPollTs < SCREEN_POLL_MS) return v;
        sScreenPollTs = now;
        try {
            Context c = ctx();
            if (c != null) {
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    Boolean r = pm.isInteractive();
                    sScreenOn = r;
                    return r;
                }
            }
        } catch (Throwable ignored) {
        }
        return v != null ? v : true;
    }

    /** 屏幕开关事件（来源：宿主接收器 hook 或 {@link BleScreenWatch} 自持广播）。 */
    public static void setScreenOn(boolean on) {
        Boolean old = sScreenOn;
        sScreenOn = on;
        sScreenFromEvent = true;

        if (old != null && old != on) {
            // 状态机不再按屏幕状态推断"会话"（docs/49 §3.2）：屏幕只决定两件事 ——
            // 这一帧要不要判"进入"（`BleConfig.shouldJudge`）、用哪套阈值（`enterFor`）。
            // 4.1.x 的 onScreenOff / onScreenOn / onScopeChanged 三个入口已全部删除，
            // 这里只留一行日志，便于把日志里的"屏=亮/灭"和阈值口径对上。
            log("BLE_SCREEN", on ? "亮屏（用亮屏阈值）" : "息屏（口袋模式="
                    + ConfigStore.INSTANCE.getBlePocket() + "）");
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

    // ---- 日志：统一走 EventLog（已含 256 KB 轮转 + 导出链），额外做限流 ----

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
