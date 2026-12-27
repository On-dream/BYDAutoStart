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
        // 目标集合 = 用户手选 ∪ 材料自带（见 BleEnv.targetMacs）。
        // 材料里有车机 MAC 时用户根本不用去"选择车辆BLE"手动挑 —— 授权即认车。
        byte[][] targets = BleEnv.targetMacs();
        if (targets == null || targets.length == 0) return;
        boolean matched = false;
        for (byte[] t : targets) {
            if (BlePayload.matchesMac(r, t)) {
                matched = true;
                break;
            }
        }
        if (!matched) return;

        final boolean screenOn = BleEnv.screenOn();
        final boolean judge = BleConfig.INSTANCE.shouldJudge(screenOn);
        final int rssi = r.getRssi();
        final int enter = BleConfig.INSTANCE.enterFor(screenOn);
        final int exit = BleConfig.INSTANCE.exitFor(enter);
        final long now = System.currentTimeMillis();
        final String addr = r.getDevice() == null ? null : r.getDevice().getAddress();
        BleHitDetector.Verdict v =
                BleHitDetector.INSTANCE.onFrame(now, rssi, enter, judge);

        // ★ 6.4.9（docs/150）：断帧 30 s 复位（gap）行为不变 —— 仍直接判离车落锁。
        if (v.getReset()) {
            LeaveExitFallback.cancel("断帧复位");
            BleStatusCache.resetOnce(BleStatusCache.ONCE_UNLOCK, "离开/复位");
            BleAutoLock.onLeftConfirmed("状态机判定已离开（断帧复位）");
            return;
        }

        // ★ 6.4.9（docs/150）：单帧广播跌破 exit 不再直接落锁 —— 先建连拿连接态 RSSI 走 LEAVE_CHECK；
        //   拿不到连接态 RSSI 时由 LeaveExitFallback 回退广播态判定（连续 2 帧 < exit）。
        //   注意不能走「认出车就预热」：那样会建一条 WARM 会话，离开确认反而换不进去。
        if (v.getLeft()) {
            BleStatusCache.beginOnceNoWake(BleStatusCache.ONCE_LOCK, "首帧直接达标落锁阈值");
            BleStatusCache.resetOnce(BleStatusCache.ONCE_UNLOCK, "离开/复位");
            if (ConfigStore.INSTANCE.getBleAutoLock()) {
                LeaveExitFallback.onExitFrame(now);
                boolean started = false;
                try {
                    started = BleLocalExec.onLeaving(now, addr);
                } catch (Throwable t) {
                    BleEnv.warn("BLE_LEAVE_FALLBACK",
                            "离开确认建连入口异常：" + t.getClass().getSimpleName());
                }
                if (!started) LeaveExitFallback.onLeaveUnavailable("离开确认建连未发起");
            }
            return;
        }

        // 6.4.9：非触发帧喂广播回退计数（连续 < exit 的帧数；≥ exit 清零）
        LeaveExitFallback.onBroadcastFrame(now, rssi, exit);

        // ★ P2（docs/110 §4.1 / §15.4）：**认出车就通知一次预热**，不等阈值。
        //
        // 放在 `if (v.hit)` **之前**、且对每一帧都调：预热建连不看 RSSI（2026-12-13 用户
        // 取消预热阈值），"什么时候建连"由 BleDirect 判 —— 已有会话 / 冷却期内都是空操作。
        // 这条分支不改变任何既有判定结果，只是多给上层一次"我看到车了"的通知。
        //
        // 【为什么这里用 `nightBlocked()` 而不是 `judge`】`judge` 含"会话内夜豁免"，
        // 拿它来放行预热会变成自我续命：会话内 judge=true ⇒ 冷却一过就再建连 ⇒ 整夜
        // "连 60s、断 60s"，正好是豁免想避免的那件事。预热是**开启新会话**，夜间就该停；
        // 豁免只覆盖"已经开始的会话"（判定侧见 `BleConfig.shouldJudge`）。
        if (!BleConfig.INSTANCE.nightBlocked()) BleLocalExec.onSighting(now, addr, rssi);

        // ★ 6.1.27：解锁门禁基线（不唤醒、单次）。预热时机 = 状态机 IDLE 且 rssi < enter 的第一帧
        //   （每轮靠近只取一次；取到/失败后本轮不再取，跌破 exit / 断帧复位时清槽）。
        if (!v.getHit() && v.getState() == BleHitDetector.State.IDLE
                && judge && rssi < enter && rssi >= BleConfig.INSTANCE.exitFor(enter)
                && !BleConfig.INSTANCE.nightBlocked()) {
            BleStatusCache.beginOnceNoWake(BleStatusCache.ONCE_UNLOCK, "预热（rssi<enter）");
        }

        if (v.getHit()) {
            LeaveExitFallback.cancel("靠近命中");
            // 新一次靠近：清落锁基线槽；若本轮之前没预热过（首帧直接达标）此刻取一次解锁基线。
            BleStatusCache.resetOnce(BleStatusCache.ONCE_LOCK, "新命中");
            BleStatusCache.beginOnceNoWake(BleStatusCache.ONCE_UNLOCK, "首帧直接达标");
            BleEnv.log("BLE_HIT", "命中|rssi=" + rssi + "|enter=" + enter
                    + "|exit=" + BleConfig.INSTANCE.exitFor(enter)
                    + "|屏=" + (screenOn ? "亮" : "灭")
                    + "|口袋=" + ConfigStore.INSTANCE.getBlePocket());
            // 是否下发交给执行层：**6.1.0 起只有本地直连一条路**
            // （云端解锁链 `runFlow` 已整段删除，docs/110 §12）。本地没接管就不下发，
            // 判据由本地会话负责（车机 BT / 档位 == P，读本地状态帧，不联网）。
            final boolean accepted = BleLocalExec.onHit(now, addr);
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
                // 6.1.9：指令没出网卡 ⇒ 回滚 TRIGGERED（否则本趟再也不判解锁）。
                // 闸门拦下（档位/车机 BT）不算这里 —— 那条路 accepted=true，按设计留在 TRIGGERED。
                try {
                    com.bydhooker.autostart.core.BleHitDetector.INSTANCE.onUnlockNotSent();
                } catch (Throwable ignored) {
                }
            }
            return;
        }

        // ★ P4（docs/110 §5.1 / §15.4）：**广播口径**跌破 A 时，建连去确认"是不是真的在走开"。
        //
        // 只在「本次会话由我们解锁（TRIGGERED）」且「开了离车落锁」时才做 ——
        // 用户自己开的车、自己锁的车不归我们管（docs/50 第一道闸门同款）。
        // 判据本身不在这一层：A 只是"值得建连"的阈值，真正的离开证据是连接态的
        // 3 帧递减趋势（LEAVE_CHECK）；所以这里不产生任何下发动作。
        if (v.getState() == BleHitDetector.State.TRIGGERED
                && rssi < BleConfig.INSTANCE.leaveAFor(enter)) {
            // ★ 6.1.27：落锁门禁基线 —— 强度低于离开阈值（A）时取一次（不唤醒）。
            BleStatusCache.beginOnceNoWake(BleStatusCache.ONCE_LOCK, "离开阈值（rssi<A）");
            BleLocalExec.onLeaving(now, addr);
        }

        // ★ 2026-12-14：云端车况基线预热（`BleStatusCache.startPrewarm()`）**已删除**。
        //
        // 它唯一的下游是云端解锁链（`BleLocalExec.runFlow`）—— 那条链在本分支已整段移除
        // （`docs/110` §12：解锁不回落云端）。留着它等于每次走近都白花一次云端请求。
        // 云端只保留**落锁兜底**，那条链自己会 `wakeAndAwait` 取车况，不需要预热。

        // 6.4.9（docs/150）：单帧 < exit 与断帧 30 s 复位已在上方处理（left → LEAVE_CHECK 确认；
        // reset → 直接落锁不变），这里不再重复触发。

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
