package com.bydhooker.autostart.hook.ble;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;

import com.bydhooker.autostart.core.BleConfig;
import com.bydhooker.autostart.core.EventLog;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 扫描策略的三个 hook（`docs/46` §6.3 / §6.4 / `docs/47` §4.7）。
 *
 * ┌── 「优化解锁体验」= 66/660（3.5.1 起：只在三个瞬间写，不轮询）─────────┐
 * │ 本机实测（docs/47 §4.7）：亮屏一律 `200/3000`（6.7%）、息屏一律        │
 * │ `66/660`（10%），随屏幕状态**成对切换**。所以提档只对「亮屏」有意义 —— │
 * │ 息屏本来就已经是 66/660。                                              │
 * │                                                                        │
 * │ 写入时机（用户 2026-11-27 拍板）：                                     │
 * │  ① 在模块 App 里打开开关的瞬间 → App 侧 root 直写（`BleScanTune`）      │
 * │  ② 模块 App 进程启动的瞬间     → 同上                                  │
 * │  ③ **屏幕切换之后**            → 本类 `enforce()`                      │
 * │                                                                        │
 * │ ③ 必需：点亮屏幕那一刻系统会把参数写回 `200/3000`，只在 ② 写等于每次  │
 * │ 亮屏就把提档丢掉，而亮屏解锁正是提档唯一的收益场景。所以这里把对账挪到 │
 * │ `chain.proceed()` **之后**（3.5.0 是写在之前，被系统那一笔直接覆盖）。  │
 * │ 被别的 App 改写后**不再自动纠回**（用户明确接受）：最多保持到下次亮灭屏 │
 * │ 或下次启动模块 App。定时器/帧回调里的全量对账已删除。                  │
 * └────────────────────────────────────────────────────────────────────────┘
 *
 * 【为什么还要留着 isMiCarScan / isAllowScan 的 hook】
 * ① 它是本进程**唯一能稳定拿到真实 Context 与 MiuiScanManagerV2 实例**的入口
 *    （写 Settings.Global 与 restartThirdPartAppScan 都要用到）；
 * ② `isAllowScan()` 仍然是「夜间可用」的实现点（夜间恒 true，避免停扫）。
 * 3.5.1 起这两处**不再**顺带对账扫描参数（用户要求去掉实时检测）。
 *
 * 【恢复】Settings 是持久化的：若进程被杀，66/660 会跨重启残留。
 * 所以首次写参数前把原值存到本进程 `files/bydhooker/ble_orig.txt`；
 * 优化关闭 / 装配时发现"开关关着但值是 66/660" → 写回原值（`D46-5` 三重恢复），
 * **但只在亮屏时恢复** —— 息屏的系统默认值本来就是 66/660，盲目恢复等于把息屏
 * 从 10% 降到 6.7%（3.5.1 修）。
 * 只碰 window/interval，**不动** `fast_connect_ble_scan_mode`（语义未验证）。
 */
public final class BleScanPolicyHook {

    private static final String CLS_MGR = "com.android.bluetooth.ble.app.MiuiScanManagerV2";
    private static final String CLS_RCV = "com.android.bluetooth.ble.app.MiuiScanManagerV2$d";

    /**
     * 「优化解锁体验」的目标扫描参数：窗口 66 ms / 周期 660 ms = **10% 占空比**。
     *
     * 【为什么是这一组，而不是系统豁免分支的 100/1000】
     * 3.5.0 前靠 `isMiCarScan()` 让系统走数字车钥匙分支（100/1000/2），只在息屏那一刻生效。
     * 本机实测（docs/47 §4.7）：亮屏 `200/3000`、息屏 `66/660`，屏幕切换时**成对改写**，
     * 所以提档的净效果是"把亮屏也抬到息屏那一档"。
     *
     * 注意：只写 window/interval，**不动 `fast_connect_ble_scan_mode`** ——
     * 那个键的 0/1/2 语义至今没验证过，动它风险大于收益。
     */
    private static final int BOOST_WINDOW = 66;
    private static final int BOOST_INTERVAL = 660;

    private static final String K_WINDOW = "ble_scan_low_power_window_ms";
    private static final String K_INTERVAL = "ble_scan_low_power_interval_ms";

    /** 累计写入次数，仅用于诊断（第 1 次 = 首次施加，之后 = 屏幕切换后重新施加）。 */
    private static volatile int sRewriteCount;

    /** 捕获到的 MiuiScanManagerV2 实例（恢复/重启扫描要用）。 */
    private static volatile Object sMgr;
    private static volatile boolean sOrigLoaded;
    private static volatile int sOrigWindow = -1;
    private static volatile int sOrigInterval = -1;
    private static volatile int sOrigMode = -1;

    private BleScanPolicyHook() {
    }

    public static void install(XposedInterface xi, ClassLoader cl) {
        hookIsMiCarScan(xi, cl);
        hookIsAllowScan(xi, cl);
        hookScreenReceiver(xi, cl);
        // 装配即对账：① 优化开着 → 立刻锁 66/660；② 优化已关但残留着 66/660 → 恢复原值。
        // 3.5.1 起这是"蓝牙进程启动"这一瞬间的唯一一次对账，不再有定时器。
        try {
            enforce();
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 息屏提档 ----------------

    private static void hookIsMiCarScan(XposedInterface xi, ClassLoader cl) {
        try {
            Class<?> cls = cl.loadClass(CLS_MGR);
            Method target = null;
            for (Method m : cls.getDeclaredMethods()) {
                if ("isMiCarScan".equals(m.getName()) && m.getParameterTypes().length == 0
                        && m.getReturnType() == boolean.class) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                BleEnv.warn("BLE_HOOK_MISS", "isMiCarScan() 未找到（息屏提档不可用）");
                return;
            }
            target.setAccessible(true);
            xi.hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    sMgr = chain.getThisObject();
                    attachFromMgr(sMgr);
                    // 3.5.1：这里**不再**顺带对账扫描参数（用户要求去掉实时检测/改写），
                    // 保留 hook 只为拿到 MiuiScanManagerV2 实例（restartThirdPartAppScan 要用）。
                    return chain.proceed();
                }
            });
            BleEnv.log("BLE_HOOK_OK", "息屏提档已挂：isMiCarScan()");
        } catch (Throwable t) {
            BleEnv.warn("BLE_HOOK_MISS", "isMiCarScan 失败：" + t.getClass().getSimpleName());
        }
    }

    // ---------------- 夜间续扫 ----------------

    private static void hookIsAllowScan(XposedInterface xi, ClassLoader cl) {
        try {
            Class<?> cls = cl.loadClass(CLS_MGR);
            Method target = null;
            for (Method m : cls.getDeclaredMethods()) {
                if ("isAllowScan".equals(m.getName()) && m.getParameterTypes().length == 0
                        && m.getReturnType() == boolean.class) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                BleEnv.warn("BLE_HOOK_MISS", "isAllowScan() 未找到（夜间可用不可用）");
                return;
            }
            target.setAccessible(true);
            xi.hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    sMgr = chain.getThisObject();
                    attachFromMgr(sMgr);
                    try {
                        if (BleConfig.INSTANCE.wantNightScan()) return Boolean.TRUE;
                    } catch (Throwable ignored) {
                    }
                    Object r = chain.proceed();
                    // 3.5.1：不再在这里对账扫描参数（夜间判定是系统周期性调用的，
                    // 拿它当对账时机等于"实时检测"，用户明确不要）。只剩夜间续扫语义。
                    return r;
                }
            });
            BleEnv.log("BLE_HOOK_OK", "夜间续扫已挂：isAllowScan()");
        } catch (Throwable t) {
            BleEnv.warn("BLE_HOOK_MISS", "isAllowScan 失败：" + t.getClass().getSimpleName());
        }
    }

    // ---------------- 屏幕状态 ----------------

    private static void hookScreenReceiver(XposedInterface xi, ClassLoader cl) {
        try {
            Class<?> cls = cl.loadClass(CLS_RCV);
            Method target = null;
            for (Method m : cls.getDeclaredMethods()) {
                if ("onReceive".equals(m.getName())) {
                    Class<?>[] ps = m.getParameterTypes();
                    if (ps.length == 2 && Context.class.isAssignableFrom(ps[0])
                            && Intent.class.isAssignableFrom(ps[1])) {
                        target = m;
                        break;
                    }
                }
            }
            if (target == null) {
                BleEnv.warn("BLE_HOOK_MISS", "屏幕广播接收器未找到（退化为 isInteractive 轮询口径）");
                return;
            }
            target.setAccessible(true);
            xi.hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    boolean screenToggled = false;
                    try {
                        // 这个入参是**真实 Context**，也是本进程最可靠的 Context 来源之一
                        // （装配期 currentApplication() 常为 null）。attach 内部会顺手补写就绪标记。
                        Object a0 = chain.getArg(0);
                        if (a0 instanceof Context) {
                            BleEnv.attach((Context) a0, null);
                        }
                        Object a1 = chain.getArg(1);
                        if (a1 instanceof Intent) {
                            String action = ((Intent) a1).getAction();
                            if (Intent.ACTION_SCREEN_OFF.equals(action) || Intent.ACTION_SCREEN_ON.equals(action)) {
                                screenToggled = true;
                                // 提档判定要用最新配置：本进程收不到 prefs 推送，这里强制拉一次
                                // （一次 binder，只在亮灭屏时发生）。
                                BleLocalExec.refreshNow();
                                // 屏幕状态先落定：下面 enforce() 的"只在亮屏恢复原值"依赖它。
                                BleEnv.setScreenOn(Intent.ACTION_SCREEN_ON.equals(action));
                            }
                        }
                        Object self = chain.getThisObject();
                        if (self != null && sMgr == null) sMgr = readField(self, "a");
                    } catch (Throwable t) {
                        BleEnv.warn("BLE_SCREEN_ERR", t.getClass().getSimpleName());
                    }
                    Object r = chain.proceed();
                    // 3.5.1：对账必须放在 proceed() **之后**。
                    // 系统处理屏幕广播时会把参数成对改写（亮屏 → 200/3000），
                    // 写在之前等于刚写就被它覆盖（就是 3.5.0 必须靠 60 s 定时器兜底的原因）。
                    if (screenToggled) {
                        try {
                            enforce();
                        } catch (Throwable t) {
                            BleEnv.warn("BLE_BOOST_ERR", t.getClass().getSimpleName());
                        }
                    }
                    return r;
                }
            });
            BleEnv.log("BLE_HOOK_OK", "屏幕状态已挂：" + CLS_RCV + "#onReceive");
        } catch (Throwable t) {
            BleEnv.warn("BLE_HOOK_MISS", "屏幕广播失败：" + t.getClass().getSimpleName());
        }
    }

    private static Object readField(Object o, String name) {
        try {
            Field f = o.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 从 `MiuiScanManagerV2.mContext` 取**本包真实 Context** 交给 BleEnv。
     *
     * 【为什么不用 ActivityThread.currentApplication()】注入早期它返回 null；
     * 而 `getSystemContext()` 的包名是 "android"，与 uid 1002 不匹配，
     * 写 `Settings.Global` 会被 SettingsProvider 直接拒绝（真机实测的 SecurityException）。
     * `mContext` 是构造 MiuiScanManagerV2 时传进来的应用 Context，包名与 uid 都对得上。
     */
    private static void attachFromMgr(Object mgr) {
        if (mgr == null || BleEnv.ctx() != null) return;
        try {
            Object ctx = readField(mgr, "mContext");
            if (ctx instanceof Context) {
                BleEnv.attach((Context) ctx, null);
            }
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 优化解锁体验：66/660 的施加与恢复 ----------------

    private static File origFile() {
        File dir = BleEnv.filesDir();
        if (dir == null) return null;
        return new File(new File(dir, "bydhooker"), "ble_orig.txt");
    }

    /**
     * 对账：让实际扫描参数与「优化解锁体验」开关一致。**幂等**，可以随便调。
     *
     * | 开关 | 动作 |
     * |---|---|
     * | 开 | 当前不是 66/660 → 存原值、写成 66/660、重启扫描、留痕 |
     * | 关 | **亮屏**且当前正好是 66/660（我们留下的）→ 写回原值、重启扫描 |
     *
     * 【为什么关掉时不无条件恢复】息屏的系统默认值本来就是 66/660
     * （docs/47 §4.7），若在息屏时"恢复原值"（200/3000），等于把息屏占空比
     * 从 10% 降到 6.7% —— 比不动更差。所以恢复只在亮屏时做；息屏那份不用管，
     * 下次亮屏系统自己会写回 200/3000。3.5.1 修。
     *
     * 【调用点只剩两处】装配（蓝牙进程启动）与屏幕切换之后。3.5.0 的 60 s 定时器、
     * 帧回调 / isMiCarScan / isAllowScan 里的对账都已删除（用户要求不实时检测）。
     */
    public static void enforce() {
        try {
            ContentResolver cr = cr(BleEnv.ctx());
            if (cr == null) {
                EventLog.INSTANCE.debug("BLE_BOOST", "无 Context，跳过对账（等下一次亮灭屏）");
                return;
            }
            int w = Settings.Global.getInt(cr, K_WINDOW, -1);
            int i = Settings.Global.getInt(cr, K_INTERVAL, -1);

            if (BleConfig.INSTANCE.wantBoost()) {
                if (w == BOOST_WINDOW && i == BOOST_INTERVAL) return;   // 已达标，什么都不做
                saveOrigIfNeeded(w, i);
                Settings.Global.putInt(cr, K_WINDOW, BOOST_WINDOW);
                Settings.Global.putInt(cr, K_INTERVAL, BOOST_INTERVAL);
                int n = ++sRewriteCount;
                BleEnv.log(n == 1 ? "BLE_BOOST_APPLY" : "BLE_BOOST_REWRITE",
                        (n == 1 ? "已锁定 66/660（10% 占空比）" : "屏幕切换后重新施加 66/660")
                                + "|was=" + w + "/" + i + "|第 " + n + " 次");
                restartScan("BLE_BOOST_APPLY");
                return;
            }

            // 开关关着：只有"当前正好是我们的 66/660"才恢复，绝不覆盖用户/别的模块自己设的值
            if (w != BOOST_WINDOW || i != BOOST_INTERVAL) {
                EventLog.INSTANCE.debug("BLE_BOOST_SKIP", "当前非 66/660，无需恢复|now=" + w + "/" + i);
                return;
            }
            if (!BleEnv.screenOn()) {
                // 息屏默认就是 66/660，此刻"恢复原值"反而会降档（见方法注释）
                EventLog.INSTANCE.debug("BLE_BOOST_SKIP", "息屏：66/660 是系统默认值，不恢复");
                return;
            }
            if (!sOrigLoaded) {
                File f = origFile();
                if (f != null && f.exists()) loadOrig(f);
            }
            if (!sOrigLoaded) {
                EventLog.INSTANCE.debug("BLE_BOOST_SKIP", "没有原值快照，无法恢复（保留 66/660）");
                return;
            }
            Settings.Global.putInt(cr, K_WINDOW, sOrigWindow);
            Settings.Global.putInt(cr, K_INTERVAL, sOrigInterval);
            BleEnv.log("BLE_BOOST_RESTORE", "优化关闭，已恢复扫描参数：" + sOrigWindow + "/"
                    + sOrigInterval + "|was=" + w + "/" + i);
            restartScan("BLE_BOOST_RESTORE");
        } catch (Throwable t) {
            BleEnv.warn("BLE_BOOST_ERR", "对账失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * 首次改参数前把**当时的** window/interval 存下来（只存一次；已有文件则不覆盖）。
     *
     * 【为什么要存】`Settings.Global` 是持久化的：模块崩在 66/660 状态里、或用户关掉优化，
     * 都得把系统原来的值还回去，否则这台机器就永久停在 10% 占空比（更耗电）。
     *
     * 【为什么不再存 mode】3.5.0 起只碰 window/interval。旧快照是 `w,i,mode` 三段，
     * loadOrig 仍然兼容（只取前两段），恢复时不再写 `fast_connect_ble_scan_mode`。
     */
    private static synchronized void saveOrigIfNeeded(int w, int i) {
        if (sOrigLoaded) return;
        File f = origFile();
        if (f != null && f.exists()) {
            loadOrig(f);
            return;
        }
        if (w <= 0 || i <= 0) return;
        sOrigWindow = w;
        sOrigInterval = i;
        sOrigLoaded = true;
        if (f != null) {
            try {
                File dir = f.getParentFile();
                if (dir != null) dir.mkdirs();
                FileOutputStream out = new FileOutputStream(f);
                out.write((w + "," + i + ",0").getBytes("UTF-8"));
                out.close();
            } catch (Throwable ignored) {
            }
        }
        BleEnv.log("BLE_BOOST_SAVE", "已记录扫描参数原值：" + w + "/" + i);
    }

    private static void loadOrig(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[64];
            int n = in.read(buf);
            in.close();
            if (n <= 0) return;
            String[] p = new String(buf, 0, n, "UTF-8").trim().split(",");
            if (p.length < 2) return;
            sOrigWindow = Integer.parseInt(p[0].trim());
            sOrigInterval = Integer.parseInt(p[1].trim());
            sOrigLoaded = sOrigWindow > 0 && sOrigInterval > 0;
        } catch (Throwable ignored) {
        }
    }


    private static ContentResolver cr(Context ctx) {
        if (ctx == null) return null;
        try {
            return ctx.getContentResolver();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 重启系统扫描让新参数立刻生效（默认口径）。 */
    private static void restartScan() {
        restartScan("BLE_RESCAN");
    }

    private static void restartScan(String tag) {
        Object mgr = sMgr;
        if (mgr == null) {
            EventLog.INSTANCE.debug(tag, "尚无管理实例，参数已写入、等系统下次重算");
            return;
        }
        try {
            Method m = mgr.getClass().getDeclaredMethod("restartThirdPartAppScan");
            m.setAccessible(true);
            m.invoke(mgr);
            EventLog.INSTANCE.debug(tag, "已重启系统扫描");
        } catch (Throwable t) {
            BleEnv.warn("BLE_BOOST_ERR", "重启扫描失败（值已写回，下次亮灭屏生效）："
                    + t.getClass().getSimpleName());
        }
    }

    /**
     * 请求系统**重算扫描参数**（用户刚打开总开关 / 刚绑定车辆时调）。
     *
     * 【为什么必需】BYD filter 是在 `o0.v(Z)` 重算时追加的。开关从关到开时，
     * 系统那次扫描早已启动，filter 里没有我们那条 ⇒ **一个包都收不到**，
     * 表现为"开了开关没反应，切一次屏幕才好"。这里主动重启一次即可立刻生效。
     *
     * 【为什么只在这两个时机调】重启扫描有配额代价（系统限制 30 s 内 5 次），
     * 阈值/口袋/夜间这些改动不需要重算 filter，绝不触发重启。
     */
    public static void requestRescan() {
        if (sMgr == null) {
            // 还没捕获到实例（BT 进程刚起来）：系统随后首次 startThirdPartAppScan
            // 会自己带上我们那条 filter，不需要额外做什么
            BleEnv.log("BLE_RESCAN", "尚无管理实例，等系统下次重算（最多一次亮灭屏）");
            return;
        }
        restartScan();
        BleEnv.log("BLE_RESCAN", "配置变更后主动重算扫描参数（让 BYD filter 立刻生效）");
    }
}
