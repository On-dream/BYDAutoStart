package com.bydhooker.autostart.hook.ble;

import android.bluetooth.le.ScanResult;

import com.bydhooker.autostart.bridge.ConfigStore;
import com.bydhooker.autostart.core.BleConfig;
import com.bydhooker.autostart.core.BleHitDetector;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * 收扫描结果 → 判身份 → 判阈值（`docs/46` §5、§6.1）。
 *
 * 【目标】`ble.app.<回调类>#onScanResult(ILandroid/bluetooth/le/ScanResult;)V`
 * OS4 是 `MiuiThirdPartAppScanManager$e`（内部类），OS3 是 `h6`（**顶层类**，
 * `class h6 extends ScanCallback`，由 `j6.r()` 返回）。两者的名字没有任何关系，
 * 靠 {@link BleTargets#scans()} 的顺序探测拿到，命中后把真实类名写进日志。
 *
 * 【必须在方法入口取】
 * 方法内部还会走 `checkNotifyApp()`、地址黑白名单、按包分发等逻辑，命中不了就 `return`。
 * 我们在 `before` 阶段读入参（`chain.getArg(1)`），与它内部的丢弃逻辑无关。
 * 这也是"夜间 `checkNotifyApp` 不投递、但我们仍能收到"的原因（`docs/46` §6.3）。
 *
 * 【线程】这里是**扫描回调线程**。本类只做整数/字节比较 + 一次状态机调用；
 * 网络与状态机一律交给 {@link BleLocalExec} 的独立线程池 —— 本方法里绝不做 IO。
 */
public final class BleScanHook implements XposedInterface.Hooker {

    public static final String TARGET_METHOD = "onScanResult";

    /** 实际命中的类名（装配日志 / ble.ready 用）。空串 = 没挂上。 */
    private static volatile String sHitClass = "";

    /** 已挂过 onScanResult 的类名 —— 甲（候选名表）与乙（框架锚点）共用，**绝不重复挂**。 */
    private static final java.util.Set<String> sHooked =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private BleScanHook() {
    }

    public static String hitClass() {
        return sHitClass;
    }

    /**
     * 在**指定的类**上挂 `onScanResult(int, ScanResult)`（乙路径用：类从框架锚点的
     * arg2 运行时类型拿到，不查候选表）。同一个类只会挂一次。
     *
     * @return 是否可用（已挂过也算 true）
     */
    public static boolean installOn(XposedInterface xi, Class<?> cls, String src) {
        String cn = cls.getName();
        if (!sHooked.add(cn)) return true;
        try {
            Method target = null;
            for (Method m : cls.getDeclaredMethods()) {
                if (!TARGET_METHOD.equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 2 && ps[0] == int.class
                        && ScanResult.class.isAssignableFrom(ps[1])) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                sHooked.remove(cn);
                return false;
            }
            target.setAccessible(true);
            xi.hook(target).intercept(new BleScanHook());
            sHitClass = cn;
            BleEnv.log("BLE_HOOK_OK", "扫描回调已挂：" + cn + "#" + TARGET_METHOD
                    + "|来源=" + src + "|" + BleTargets.fingerprint());
            return true;
        } catch (Throwable t) {
            sHooked.remove(cn);
            BleEnv.warn("BLE_HOOK_MISS", "扫描回调挂载失败（" + src + "）：" + cn + "|"
                    + t.getClass().getSimpleName() + "|" + BleTargets.fingerprint());
            return false;
        }
    }

    public static boolean install(XposedInterface xi, ClassLoader cl) {
        StringBuilder tried = new StringBuilder();
        for (String cn : BleTargets.scans()) {
            if (tried.length() > 0) tried.append(',');
            tried.append(BleTargets.shortName(cn));
            try {
                Class<?> cls = cl.loadClass(cn);
                if (installOn(xi, cls, "候选表")) return true;
            } catch (Throwable t) {
                // 本版本没有这个类名 → 静默试下一个
            }
        }
        BleEnv.warn("BLE_HOOK_MISS", "扫描回调全部候选失败|试过=" + tried
                + "|" + BleTargets.fingerprint());
        return false;
    }

    @Override
    public Object intercept(XposedInterface.Chain chain) throws Throwable {
        try {
            // Context 兜底（4.1.1）：扫描回调实例 → 管理器 → 本包 Context。
            // hasCtx() 是一次 volatile 读；没拿到时才进引用遍历（内部 3 s 节流）。
            if (!BleEnv.hasCtx()) BleEnv.tryAttachFrom(chain.getThisObject());
            Object a1 = chain.getArg(1);
            if (a1 instanceof ScanResult) onResult((ScanResult) a1);
        } catch (Throwable t) {
            // 判定链的任何问题都不许影响蓝牙自己的回调
            BleEnv.warn("BLE_FRAME_ERR", t.getClass().getSimpleName());
        }
        return chain.proceed();
    }

    /** 判定主体（包内可见，便于探针/自检复用）。 */
    static void onResult(ScanResult r) {
        if (r == null) return;
        // 配置可能刚被用户在设置页改过（本进程收不到 remote prefs 推送，见 BleLocalExec.refreshNow）。
        // 这里只做一次时间戳比较，绝大多数帧直接返回，开销可忽略。
        BleLocalExec.refreshIfStale();
        if (!BleConfig.INSTANCE.armed()) return;

        // 先做身份判定：**"车还在不在"这件事与"要不要判进入"无关**。
        // 2026-11-26 实车 bug 的一半原因就是这里顺序反了 —— 息屏时 `shouldJudge`
        // 返回 false 直接 return，状态机因此对"车还在播"一无所知，30 s 后被判失联。
        if (!BlePayload.isByd(r)) return;
        byte[] target = BleEnv.targetMac();
        if (target == null) return;
        if (!BlePayload.matchesMac(r, target)) return;

        final boolean screenOn = BleEnv.screenOn();
        final boolean judge = BleConfig.INSTANCE.shouldJudge(screenOn);
        final int rssi = r.getRssi();
        final int enter = BleConfig.INSTANCE.enterFor(screenOn);
        final long now = System.currentTimeMillis();
        BleHitDetector.Verdict v =
                BleHitDetector.INSTANCE.onFrame(now, rssi, enter, judge);

        if (v.getHit()) {
            BleEnv.log("BLE_HIT", "命中|rssi=" + rssi + "|enter=" + enter
                    + "|exit=" + BleConfig.INSTANCE.exitFor(enter)
                    + "|屏=" + (screenOn ? "亮" : "灭")
                    + "|口袋=" + ConfigStore.INSTANCE.getBlePocket());
            // 是否下发交给执行层（BleLocalExec.runFlow）：那里会做**车速校验**
            // （4.6.0 起默认常开，speed > 2 km/h 不解锁）。
            final boolean accepted = BleLocalExec.onHit(now);
            // 离车落锁（4.3.0）：命中这一刻就开一个新会话并起 18 s 计时 ——
            // 不能等"下一帧"，因为解锁后立刻走开就再也不会有帧来了。
            //
            // 【4.9.4 修】只有**真正投递成功**才重置落锁会话。原来这里无条件调用，
            // 于是"解锁被 IN_FLIGHT 丢掉"和"落锁会话被重置"会同时发生 ——
            // 没解成锁，18 s 后却可能照样落锁（docs/54 §2）。
            if (accepted) {
                BleAutoLock.onUnlocked();
            } else {
                BleEnv.log("BLE_SKIP", "命中未投递（上一次下发还在跑）→ 不重置落锁会话");
            }
            return;
        }

        // 只在"还没解锁（IDLE）且人还在走近（rssi < enter）"时预热车况基线（docs/49 §9.3）：
        //   · 已解锁/在车里（TRIGGERED）⇒ 一次都不查；
        //   · 人已经在阈值以上（马上要命中）⇒ 也没必要查，查完也来不及用；
        //   · 只有"感受到车、但还没到门口"这一段是预热的窗口 —— 走到门边时基线已就绪。
        // 命中那一帧不预热：runFlow 会自己走段二（有基线直接用，没有就唤醒等帧）。
        // 5.0.9：`judge=false`（夜间未开夜间可用）时预热同样没意义 —— 这一帧不可能命中，
        // 不该为了一个不会发生的解锁去发云端请求。
        //
        // 2026-12-06（docs/67 段一）：`startPrewarm()` **拿到第一帧可用即停**，
        // 不再按数据龄反复刷新；已有未消费的基线时它是空操作（只读几个 volatile）。
        if (judge && v.getState() == BleHitDetector.State.IDLE && rssi < enter) {
            BleStatusCache.startPrewarm();
        }

        // 复位（gap 断帧 / 单帧 < exit）已由状态机自己记日志（BLE_GAP_RESET / BLE_DISARM），
        // 这里不再重复打一行；但它是"人已离开"最直接的证据，立刻触发落锁（不等 18 s 计时）。
        // 5.0.23（docs/79）：两条"人已离开"入口 ——
        //   · left  = 跌破 exit（**不复位**，可重复发生；落锁被挡后仍能续判）
        //   · reset = gap 30 s（唯一的状态复位）
        // 二者都立刻触发落锁判定，不等 18 s 计时。
        if (v.getLeft() || v.getReset()) {
            BleAutoLock.onLeftConfirmed(v.getReset()
                    ? "状态机判定已离开（断帧复位）"
                    : "状态机判定已离开");
            return;
        }

        // 仍在已解锁态 ⇒ 人还在附近，把 18 s 空闲计时间往后推。
        if (v.getState() == BleHitDetector.State.TRIGGERED) BleAutoLock.onFrameSeen();

        if (v.getSuppressed()) {
            BleEnv.log("BLE_SUPPRESS", "命中被 30 s 最小间隔挡下|rssi=" + rssi);
            return;
        }
        // 常规帧：限流（5 s 一行），格式固定便于肉眼扫
        BleEnv.frame("rssi=" + rssi + "|enter=" + enter + "|state=" + v.getState()
                + "|屏=" + (screenOn ? "亮" : "灭"));
    }
}
