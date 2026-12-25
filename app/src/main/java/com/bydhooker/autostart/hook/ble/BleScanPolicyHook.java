package com.bydhooker.autostart.hook.ble;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import android.provider.Settings;

import com.bydhooker.autostart.core.BleConfig;
import com.bydhooker.autostart.core.BleHitDetector;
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
 * ② `isAllowScan()` 曾被认为是「夜间不停扫」的唯一实现点，两个条件任一成立就返回 true：
 *    · 用户开了「夜间可用」（`wantNightScan`，整夜扫）；
 *    · **我们正处在一个自己开的 BLE 会话里**（`TRIGGERED`，4.4.0 新增）——
 *      否则 22:00 系统停扫会让"帧断"被误判成"人走了"，半夜开车时误落锁。
 *    ⚠️ 6.4.4 起（docs/143~145）：真正执行夜间停扫的是被混淆的 `o0#A()`/`R5#A()`，
 *    这里命名 hook 只在 OS4 的 V2 壳上有效；跨版本不认名字的放行改由
 *    {@link #hookDozeAnchor}（PowerManager doze 框架锚点）承担。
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

    /**
     * 三个策略 hook 的实际命中类名（装配日志 / `ble.ready` 用；空串 = 没挂上）。
     *
     * 【为什么不再写死类名】OS4 的宿主是 `MiuiScanManagerV2` + 其内部类 `$d`；
     * OS3 整个类被混淆（Y5/R5，见 docs/144），扫描编排搬进 `MiuiFastConnectService`，接收器 `O4`。
     * 见 {@link BleTargets}。方法名字面量 `isAllowScan` 在 OS3 上不存在 ⇒ 这里记为 SKIP，
     * 夜间放行由 6.4.4 的 PowerManager Doze 锚点承担（不依赖混淆名）。
     */
    private static volatile String sMgrHit = "";
    private static volatile String sRcvHit = "";
    private static volatile boolean sAllowHit;
    private static volatile boolean sMiCarHit;
    /** 夜间 Doze 框架锚点已挂上的 PowerManager 方法数（0~2）。 */
    private static volatile int sDozeAnchorHits;

    public static String mgrHitClass() {
        return sMgrHit;
    }

    public static String rcvHitClass() {
        return sRcvHit;
    }

    public static boolean allowScanHooked() {
        return sAllowHit;
    }

    public static boolean miCarScanHooked() {
        return sMiCarHit;
    }

    public static boolean dozeAnchorHooked() {
        return sDozeAnchorHits > 0;
    }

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

    /** 上一次 [enforce] 看到的「优化解锁体验」开关状态（变化时重置对账闸门）。 */
    private static volatile boolean sLastWant;

    /**
     * 开关关着时本进程是否已完成那「唯一一次」残留对账（2026-12-03）。
     *
     * 目的：把「每次亮灭屏都查 settings + 落一条 SKIP 日志」（实测 216 次/天）
     * 压到「装配那次 + 开关状态变化那次」。见 [enforce] 内的说明。
     */
    private static volatile boolean sOffReconciled;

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
        hookDozeAnchor(xi);
        hookScreenReceiver(xi, cl);
        hookServiceCtx(xi, cl);
        // 装配即对账：① 优化开着 → 立刻锁 66/660；② 优化已关但残留着 66/660 → 恢复原值。
        // 3.5.1 起这是"蓝牙进程启动"这一瞬间的唯一一次对账，不再有定时器。
        try {
            enforce();
        } catch (Throwable ignored) {
        }
    }

    // ---------------- 息屏提档 ----------------

    private static void hookIsMiCarScan(XposedInterface xi, ClassLoader cl) {
        StringBuilder tried = new StringBuilder();
        for (final String cn : BleTargets.managers()) {
            if (tried.length() > 0) tried.append(',');
            tried.append(BleTargets.shortName(cn));
            try {
                Class<?> cls = cl.loadClass(cn);
                Method target = findBoolNoArg(cls, "isMiCarScan");
                if (target == null) continue;   // 类在但没这个方法 → 试下一个候选
                target.setAccessible(true);
                xi.hook(target).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object self = chain.getThisObject();
                        if (self instanceof Context) {
                            // OS3 的宿主是 Service（MiuiFastConnectService）：它本身就是真实 Context，
                            // 比反射字段更可靠 —— 正是"装配期拿不到 Context"的解法。
                            BleEnv.attach((Context) self, null);
                        } else {
                            attachFromMgr(self);
                        }
                        sMgr = self;
                        sMiCarHit = true;
                        // 3.5.1：这里**不再**顺带对账扫描参数（用户要求去掉实时检测/改写），
                        // 保留 hook 只为拿到宿主实例（restartThirdPartAppScan 要用）。
                        return chain.proceed();
                    }
                });
                sMgrHit = cn;
                BleEnv.log("BLE_HOOK_OK", "息屏提档已挂：isMiCarScan()@" + cn
                        + "|试过=" + tried + "|" + BleTargets.fingerprint());
                return;
            } catch (Throwable t) {
                // 试下一个候选
            }
        }
        BleEnv.warn("BLE_HOOK_MISS", "isMiCarScan() 全部候选失败（息屏提档不可用）|试过="
                + tried + "|" + BleTargets.fingerprint());
    }

    /** 找「无参 + 返回 boolean + 指定名字」的方法（`isMiCarScan` / `isAllowScan` 都是这个形状）。 */
    private static Method findBoolNoArg(Class<?> cls, String name) {
        for (Method m : cls.getDeclaredMethods()) {
            if (name.equals(m.getName()) && m.getParameterTypes().length == 0
                    && m.getReturnType() == boolean.class) {
                return m;
            }
        }
        return null;
    }

    // ---------------- 夜间续扫 ----------------

    private static void hookIsAllowScan(XposedInterface xi, ClassLoader cl) {
        StringBuilder tried = new StringBuilder();
        for (String cn : BleTargets.managers()) {
            if (tried.length() > 0) tried.append(',');
            tried.append(BleTargets.shortName(cn));
            try {
                Class<?> cls = cl.loadClass(cn);
                Method target = findBoolNoArg(cls, "isAllowScan");
                if (target == null) continue;
                target.setAccessible(true);
                xi.hook(target).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object self = chain.getThisObject();
                        if (self != null && sMgr == null) {
                            sMgr = self;
                            if (self instanceof Context) BleEnv.attach((Context) self, null);
                            else attachFromMgr(self);
                        }
                        try {
                            if (BleConfig.INSTANCE.wantNightScan()) return Boolean.TRUE;
                            // 【4.4.0 会话内夜间续扫】没有开「夜间可用」时，系统 22:00 会停掉
                            // 第三方扫描。如果此时我们正处在一个**自己开的 BLE 会话**里
                            // （TRIGGERED = 我们解过锁、还没落锁），停扫会让"帧断"被误判成
                            // "人走了" → 半夜开车时误落锁（开了落锁下电更糟）。
                            //
                            // 所以：只在"会话未结束"时续扫，锁完/复位后本方法立刻返回 false，
                            // 系统该停还是停 —— 不改夜间省电原则，只多扫"这趟车"。
                            //
                            // 用户 2026-12-01 明确：不加上限（在车里坐一夜就一直扫）。
                            //
                            // ★ 2026-12-14：判据从"状态机 TRIGGERED"扩成 `inSession()`
                            //   ——本轮的预热 / 门窗口 / 离开确认也是"我们的会话"，
                            //  只续扫不判解会变成"还在扫但永不解锁"的半截状态。
                            //   判定侧（BleConfig.shouldJudge）用的是同一个判据，两处不会再分叉。
                            if (com.bydhooker.autostart.core.BleHitDetector.INSTANCE
                                    .inSession()) {
                                return Boolean.TRUE;
                            }
                        } catch (Throwable ignored) {
                        }
                        Object r = chain.proceed();
                        // 3.5.1：不再在这里对账扫描参数（夜间判定是系统周期性调用的，
                        // 拿它当对账时机等于"实时检测"，用户明确不要）。只剩夜间续扫语义。
                        return r;
                    }
                });
                sAllowHit = true;
                BleEnv.log("BLE_HOOK_OK", "夜间续扫已挂：isAllowScan()@" + cn
                        + "|试过=" + tried + "|" + BleTargets.fingerprint());
                return;
            } catch (Throwable t) {
                // 试下一个候选
            }
        }
        // 6.4.4 勘误（docs/143/144）：方法名字面量不存在 ≠ 机制不存在。OS4 实际停扫在
        // o0#A()（V2 只是委托壳）、OS3 在 R5#A()/Y5#B()；R8 混淆后每版 OTA 名字都可能变，
        // 所以这里仍记 SKIP（命名 hook 未挂上），真正的夜间放行由 hookDozeAnchor() 的
        // 框架 API 锚点兜底（不认混淆名）。
        BleEnv.log("BLE_HOOK_SKIP", "isAllowScan() 无此方法名（混淆名随 OTA 变）；夜间放行改由 PowerManager Doze 锚点承担|试过="
                + tried + "|" + BleTargets.fingerprint());
    }

    // ---------------- 夜间 Doze 框架锚点（6.4.4，docs/145） ----------------

    /**
     * 夜间 Doze 框架锚点：不认混淆名，挂 `PowerManager.isDeviceIdleMode()/isLightDeviceIdleMode()`。
     *
     * 反编译证据（docs/143 OS4、docs/144 OS3）：两版蓝牙扩展里的扫描管理器都在
     * 「22:00–05:59 夜间 + deep/light idle」时停第三方扫描；白天 06:00–21:59 直接放行。
     * 真正做判断的方法被 R8 混淆成字母（OS4 `o0#A()`、OS3 `R5#A()`/`Y5#B()`），
     * 而它们判断 doze 的唯一来源是 PowerManager 这两个**框架公有 API**（名字永不混淆）。
     *
     * 规则：仅在「夜间（22:00–05:59）且（用户开了夜间可用 wantNightScan() 或处在我们自己的
     * BLE 会话 inSession()）」时返回 false → 管理器的 allow-scan 判定自然通过、不触发 stopScan。
     * 白天或未授权时原样 chain.proceed()，避免影响蓝牙进程里其它耗电判断；
     * 省电模式（POWER_SAVE_MODE_OPEN）分支不在本次范围（与 doze 无关，正常不启用）。
     */
    private static void hookDozeAnchor(XposedInterface xi) {
        String[] names = {"isDeviceIdleMode", "isLightDeviceIdleMode"};
        StringBuilder hit = new StringBuilder();
        for (final String name : names) {
            try {
                Method target = PowerManager.class.getDeclaredMethod(name);
                target.setAccessible(true);
                xi.hook(target).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            if (BleConfig.INSTANCE.isNight()
                                    && (BleConfig.INSTANCE.wantNightScan()
                                        || BleHitDetector.INSTANCE.inSession())) {
                                return Boolean.FALSE;
                            }
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    }
                });
                if (hit.length() > 0) hit.append('+');
                hit.append(name);
                sDozeAnchorHits++;
            } catch (Throwable t) {
                // 继续试另一个
            }
        }
        if (sDozeAnchorHits > 0) {
            BleEnv.log("BLE_HOOK_OK", "夜间Doze锚点已挂：PowerManager#" + hit
                    + "|" + BleTargets.fingerprint());
        } else {
            BleEnv.warn("BLE_HOOK_MISS", "夜间Doze锚点全部失败（夜间停扫仍由系统控制）"
                    + "|" + BleTargets.fingerprint());
        }
    }

    // ---------------- 屏幕状态 ----------------

    private static void hookScreenReceiver(XposedInterface xi, ClassLoader cl) {
        StringBuilder tried = new StringBuilder();
        for (final String cn : BleTargets.receivers()) {
            if (tried.length() > 0) tried.append(',');
            tried.append(BleTargets.shortName(cn));
            try {
                Class<?> cls = cl.loadClass(cn);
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
                if (target == null) continue;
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
                sRcvHit = cn;
                BleEnv.log("BLE_HOOK_OK", "屏幕状态已挂：" + cn + "#onReceive|试过=" + tried
                        + "|" + BleTargets.fingerprint());
                return;
            } catch (Throwable t) {
                // 试下一个候选
            }
        }
        // 屏幕态拿不到 = 亮/息屏阈值不会切换（`BleEnv.screenOn()` 只在首次调用时取一次
        // `isInteractive()`，之后靠本 hook 更新）。这是**功能性问题**，必须 WARN。
        BleEnv.warn("BLE_HOOK_MISS", "屏幕广播全部候选失败（亮/息屏阈值将不切换）|试过="
                + tried + "|" + BleTargets.fingerprint());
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
     * 从 `MiuiFastConnectService` 的生命周期方法取**本包真实 Context**（OS3 专用）。
     *
     * 【为什么需要】OS3 上屏幕广播接收器（独立类 `O4` 之类）在不同编译产物里名字全变，
     * 一旦它 MISS，`BleEnv.ctx()` 就永远拿不到 Context ⇒ 就绪标记写不进 `Settings.Global`
     * ⇒ BLE 页永远显示「蓝牙服务未就绪」（用户机 `25019PNF3C` 实测 `hookReady=false|raw=null`）。
     * 而 `MiuiFastConnectService` 在**两份 OS3 包里都存在**（装配日志已证实），
     * 且它本身是 `Service` ⇒ `this` 直接就是本包 Context，不用反射任何字段。
     *
     * OS4 没有这个类（扫描编排在 `MiuiScanManagerV2`），`loadClass` 失败即静默跳过。
     */
    private static void hookServiceCtx(XposedInterface xi, ClassLoader cl) {
        StringBuilder hit = new StringBuilder();
        for (String cn : BleTargets.managers()) {
            try {
                Class<?> cls = cl.loadClass(cn);
                // 只认 Service 型宿主（Service extends ContextWrapper ⇒ Context）
                if (!Context.class.isAssignableFrom(cls)) continue;
                int n = 0;
                for (String mn : new String[]{"onCreate", "onBind", "onStartCommand"}) {
                    Method target = null;
                    for (Method m : cls.getDeclaredMethods()) {
                        if (mn.equals(m.getName())) {
                            target = m;
                            break;
                        }
                    }
                    if (target == null) continue;
                    target.setAccessible(true);
                    xi.hook(target).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            try {
                                Object self = chain.getThisObject();
                                if (self instanceof Context) BleEnv.attach((Context) self, null);
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed();
                        }
                    });
                    n++;
                }
                if (n > 0 && hit.length() > 0) hit.append(',');
                if (n > 0) hit.append(BleTargets.shortName(cn)).append('x').append(n);
            } catch (Throwable t) {
                // OS4 没有 Service 型宿主 —— 正常情况，不记 MISS（屏幕广播那条已经能拿 Context）
            }
        }
        if (hit.length() > 0) {
            BleEnv.log("BLE_HOOK_OK", "服务 Context 来源已挂：" + hit + "|" + BleTargets.fingerprint());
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
            boolean want = BleConfig.INSTANCE.wantBoost();
            // 开关状态变化（含进程刚装配时的首次取值）→ 允许一次对账。
            // 从「开」变「关」时必须对账一次，否则用户上次留下的 66/660 会一直在。
            if (want != sLastWant) {
                sLastWant = want;
                sOffReconciled = false;
            }
            // 开关关着时的**稳态**：直接返回。不读 Settings.Global（两次 binder IPC）、
            // 不写日志。2026-12-03 改：原来每次亮灭屏都查一遍并落一条 BLE_BOOST_SKIP，
            // 实测 216 次/天，而这条路径在开关关闭时**永远不可能有动作**，纯浪费。
            // 关闭那一刻的恢复由 `BleScanTune.applyBoost(ctx, false)`（设置页切开关）负责，
            // 这里的首次对账只是兜底（切换失败 / 无 root 时的残留）。
            if (!want) {
                if (sOffReconciled) return;
                sOffReconciled = true;
            }
            ContentResolver cr = cr(BleEnv.ctx());
            if (cr == null) {
                EventLog.INSTANCE.debug("BLE_BOOST", "无 Context，跳过对账（等下一次亮灭屏）");
                return;
            }
            int w = Settings.Global.getInt(cr, K_WINDOW, -1);
            int i = Settings.Global.getInt(cr, K_INTERVAL, -1);

            if (want) {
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

            // 开关关着：只有"当前正好是我们的 66/660"才恢复，绝不覆盖用户/别的模块自己设的值。
            // 非 66/660 = 没有我们留下的残留，静默返回（这条路径每个进程生命周期只跑一次）。
            if (w != BOOST_WINDOW || i != BOOST_INTERVAL) {
                return;
            }
            if (!BleEnv.screenOn()) {
                // 息屏默认就是 66/660，此刻"恢复原值"反而会降档（见方法注释）。
                // 不置 sOffReconciled，留给下一次亮屏再试。
                return;
            }
            if (!sOrigLoaded) {
                File f = origFile();
                if (f != null && f.exists()) loadOrig(f);
            }
            if (!sOrigLoaded) {
                EventLog.INSTANCE.warn("BLE_BOOST", "有 66/660 残留但无原值快照，无法恢复（保留 66/660）");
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

    /**
     * 重启系统扫描让新参数立刻生效。
     *
     * 【OS3 无此能力】OS3 把扫描编排搬进 `MiuiFastConnectService`，没有
     * `restartThirdPartAppScan`（全 APK 找不到该方法名）。所以这里按名字**降级探测**：
     * `restartThirdPartAppScan` → `startThirdPartAppScan` → 都没有就记一次 SKIP，
     * 参数已经写进 `Settings.Global`，等系统下次重算（亮灭屏 / 扫描周期）自然生效。
     * 只提示一次，避免刷日志。
     */
    private static volatile boolean sRestartDegraded;

    private static void restartScan(String tag) {
        Object mgr = sMgr;
        if (mgr == null) {
            EventLog.INSTANCE.debug(tag, "尚无管理实例，参数已写入、等系统下次重算");
            return;
        }
        try {
            Method m = null;
            for (String n : new String[]{"restartThirdPartAppScan", "startThirdPartAppScan"}) {
                try {
                    m = mgr.getClass().getDeclaredMethod(n);
                    break;
                } catch (NoSuchMethodException ignored) {
                }
            }
            if (m == null) {
                if (!sRestartDegraded) {
                    sRestartDegraded = true;
                    BleEnv.log("BLE_RESCAN_SKIP", "本机型无 restartThirdPartAppScan（OS3 起改为服务内编排）："
                            + "扫描参数已写入，等系统下次重算生效|cls=" + mgr.getClass().getName());
                }
                return;
            }
            m.setAccessible(true);
            m.invoke(mgr);
            EventLog.INSTANCE.debug(tag, "已重启系统扫描（" + m.getName() + "）");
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
        restartScan("BLE_RESCAN");
        BleEnv.log("BLE_RESCAN", "配置变更后主动重算扫描参数（让 BYD filter 立刻生效）");
    }
}
