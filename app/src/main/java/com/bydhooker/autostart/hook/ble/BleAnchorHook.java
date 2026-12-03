package com.bydhooker.autostart.hook.ble;

import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanSettings;

import com.bydhooker.autostart.core.BleConfig;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 方案乙：把注入点挂在**框架公有 API** 上，不再依赖任何混淆名（`docs/48` §5）。
 *
 * 【为什么要它】方案甲（候选名表）只能覆盖"手上有的那几份包"。实测已经三个互不相同的
 * 蓝牙编译产物：OS4（`o0`/`$e`）、`xuanyuan` OS3.0.314（`R5`/`h6`）、
 * 用户机 `25019PNF3C` OS3（`BP2A.250605.031.A3`，三个名字全不同）。R8 每次发版重新
 * 分配字母 ⇒ 甲永远追不完。
 *
 * 【锚点】`android.bluetooth.le.BluetoothLeScanner#startScan(List, ScanSettings, ScanCallback)`
 * —— API 21 起的公有接口，两版反编译都核对过调用点：
 * <pre>
 *   OS4 `o0.smali:443`  startScan(v0=filters, v4=settings, v5=callback)
 *   OS3 `R5.java:175`   startScan(listV, d.v(), d.r())
 * </pre>
 * 一次 hook 同时解决两件事：**filter 从入参改**（`proceed(newArgs)`）、
 * **回调从入参拿运行时类**（arg2 的 `getClass()`）。
 *
 * 【怎么认"这是我们的会话"】不能给所有 startScan 都加 BYD filter —— 本进程里有 7 处调用
 * （小爱、oobhelper、DevicePicker、PeripheralConnectionManager…），让它们的回调收到
 * 比亚迪广播可能触发它们自己的设备逻辑。判据是**类型关系**（不依赖名字）：
 * 回调类（或它的外部类、或它的字段类型）里存在一个类
 * ① 声明了 `(boolean) -> List` 方法（OS4 `o0#v` / OS3 `R5#v` 那种），或
 * ② 同时声明了「无参返回 List」+「无参返回 ScanSettings」两个方法（两版的扫描管理器）。
 * 这两条正是"谁在提供扫描三件套"的形状，实测两版都唯一。
 *
 * 【拿不到就退回甲】本类只在甲的 filter/scan 有任一项 MISS 时才装（见 `BleHookEntry`）；
 * 装不上或判不出会话都不影响甲已挂上的部分。**判不出会话时一律不加 filter**——
 * 宁可不工作，也不污染别家扫描。
 *
 * 【安全】全链 try/catch：任何异常都退回 `chain.proceed()`，绝不把异常抛进蓝牙进程。
 */
public final class BleAnchorHook implements XposedInterface.Hooker {

    private static final String CLS = "android.bluetooth.le.BluetoothLeScanner";
    private static final String M_START = "startScan";

    /** 锚点装上了没有（装配日志用）。 */
    private static volatile boolean sInstalled;
    /** 判定为"我们的会话"的次数（第一次会打一行 log）。 */
    private static volatile int sOurSessions;
    /** 因为我们是我们的会话而真正改写过 filter 的次数。 */
    private static volatile int sRewritten;
    /** 最近一次判定为我们的会话的回调类名（locator 用）。 */
    private static volatile String sOurCallback = "";

    private static volatile XposedInterface sXi;

    /** 每个回调类只记一行会话日志，避免 startScan 频繁调用把日志刷爆。 */
    private static final Set<String> sLogged = ConcurrentHashMap.newKeySet();
    /** 会话判定结果缓存：回调类名 → 是否我们的。 */
    private static final Map<String, Boolean> sVerdict = new ConcurrentHashMap<>();

    private BleAnchorHook() {
    }

    public static boolean installed() {
        return sInstalled;
    }

    public static int rewritten() {
        return sRewritten;
    }

    public static String ourCallback() {
        return sOurCallback;
    }

    /** @return 锚点是否装上（false = 框架方法形状不符，已记日志） */
    public static boolean install(XposedInterface xi) {
        try {
            Class<?> cls = Class.forName(CLS);
            Method target = null;
            for (Method m : cls.getDeclaredMethods()) {
                if (!M_START.equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 3 && List.class.isAssignableFrom(ps[0])
                        && ScanSettings.class.isAssignableFrom(ps[1])
                        && ScanCallback.class.isAssignableFrom(ps[2])) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                BleEnv.warn("BLE_HOOK_MISS", "框架锚点未找到：BluetoothLeScanner#startScan(List,ScanSettings,ScanCallback)"
                        + "|" + BleTargets.fingerprint());
                return false;
            }
            sXi = xi;
            xi.hook(target).intercept(new BleAnchorHook());
            sInstalled = true;
            BleEnv.log("BLE_HOOK_OK", "框架锚点已挂：" + CLS + "#startScan(List,ScanSettings,ScanCallback)"
                    + "|" + BleTargets.fingerprint());
            return true;
        } catch (Throwable t) {
            BleEnv.warn("BLE_HOOK_MISS", "框架锚点失败：" + t.getClass().getSimpleName()
                    + "|" + t.getMessage() + "|" + BleTargets.fingerprint());
            return false;
        }
    }

    @Override
    public Object intercept(XposedInterface.Chain chain) throws Throwable {
        try {
            Object a0 = chain.getArg(0);
            Object a2 = chain.getArg(2);
            if (a0 instanceof List && a2 != null) {
                List<?> filters = (List<?>) a0;
                // Context 兜底（4.1.1）：arg2 就是扫描回调实例，沿它的字段能找到
                // 「提供扫描三件套」的管理器，再一跳就是本包 Context。
                if (!BleEnv.hasCtx()) BleEnv.tryAttachFrom(a2);
                Class<?> cbCls = a2.getClass();
                boolean ours = verdict(cbCls);
                if (sLogged.add(cbCls.getName())) {
                    BleEnv.log("BLE_SESSION", (ours ? "判定为我们的会话" : "非我们的会话（不改 filter）")
                            + "|回调=" + cbCls.getName() + "|filters=" + filters.size()
                            + "|" + BleTargets.fingerprint());
                }
                if (ours) {
                    sOurSessions++;
                    sOurCallback = cbCls.getName();
                    // 结果回调：按运行时类挂 onScanResult（与甲共用去重表，绝不重复挂）
                    BleScanHook.installOn(sXi, cbCls, "框架锚点");
                    if (BleConfig.INSTANCE.armed()) {
                        ArrayList<Object> out = new ArrayList<>(filters.size() + 1);
                        out.addAll(filters);
                        if (!containsByd(out)) {
                            out.add(BlePayload.BYD_FILTER);
                            sRewritten++;
                            if (sRewritten == 1) {
                                BleEnv.log("BLE_SESSION", "已追加 BYD filter（首次）|原条数="
                                        + filters.size() + "|回调=" + cbCls.getName());
                            }
                        }
                        Object a1 = chain.getArg(1);
                        return chain.proceed(new Object[]{out, a1, a2});
                    }
                }
            }
        } catch (Throwable t) {
            // 改写失败不许让扫描起不来：落到下面原样 proceed
            BleEnv.warn("BLE_ANCHOR_ERR", t.getClass().getSimpleName() + "|" + t.getMessage());
        }
        return chain.proceed();
    }

    /** 判定"这个回调类属于小米的第三方应用扫描会话"。结果按类名缓存。 */
    private static boolean verdict(Class<?> cbCls) {
        String cn = cbCls.getName();
        Boolean c = sVerdict.get(cn);
        if (c != null) return c;
        boolean r = false;
        try {
            for (Class<?> k = cbCls; k != null && k != Object.class; k = k.getEnclosingClass()) {
                if (hasManagerShape(k)) {
                    r = true;
                    break;
                }
                for (Field f : k.getDeclaredFields()) {
                    if (hasManagerShape(f.getType())) {
                        r = true;
                        break;
                    }
                }
                if (r) break;
            }
        } catch (Throwable ignored) {
        }
        sVerdict.put(cn, r);
        return r;
    }

    /**
     * 「扫描三件套提供者」的形状判据（**只看签名，不看名字**）：
     * 声明 `(boolean)->List`，或同时声明「无参 `List`」+「无参 `ScanSettings`」。
     */
    private static boolean hasManagerShape(Class<?> t) {
        if (t == null || t.isPrimitive() || t.isArray() || t.isInterface()) return false;
        boolean list = false;
        boolean settings = false;
        try {
            for (Method m : t.getDeclaredMethods()) {
                Class<?>[] ps = m.getParameterTypes();
                Class<?> rt = m.getReturnType();
                if (ps.length == 1 && ps[0] == boolean.class && List.class.isAssignableFrom(rt)) {
                    return true;    // ① 就是 filter 提供者本身
                }
                if (ps.length == 0) {
                    if (List.class.isAssignableFrom(rt)) list = true;
                    else if (ScanSettings.class.isAssignableFrom(rt)) settings = true;
                }
            }
        } catch (Throwable ignored) {
            return false;
        }
        return list && settings;    // ② 扫描管理器
    }

    private static boolean containsByd(List<?> l) {
        for (Object o : l) {
            if (o == BlePayload.BYD_FILTER) return true;
            if (o instanceof ScanFilter && BlePayload.BYD_FILTER.equals(o)) return true;
        }
        return false;
    }
}
