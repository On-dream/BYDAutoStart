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
 * 【目标】`com.android.bluetooth.ble.app.MiuiThirdPartAppScanManager$e#onScanResult(ILandroid/bluetooth/le/ScanResult;)V`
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

    public static final String TARGET_CLASS =
            "com.android.bluetooth.ble.app.MiuiThirdPartAppScanManager$e";
    public static final String TARGET_METHOD = "onScanResult";

    private BleScanHook() {
    }

    public static boolean install(XposedInterface xi, ClassLoader cl) {
        try {
            Class<?> cls = cl.loadClass(TARGET_CLASS);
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
                BleEnv.warn("BLE_HOOK_MISS", TARGET_CLASS + "#" + TARGET_METHOD + " 未找到");
                return false;
            }
            target.setAccessible(true);
            xi.hook(target).intercept(new BleScanHook());
            BleEnv.log("BLE_HOOK_OK", "扫描回调已挂：" + TARGET_CLASS + "#" + TARGET_METHOD);
            return true;
        } catch (Throwable t) {
            BleEnv.warn("BLE_HOOK_MISS", "扫描回调失败：" + t.getClass().getSimpleName()
                    + "|" + t.getMessage());
            return false;
        }
    }

    @Override
    public Object intercept(XposedInterface.Chain chain) throws Throwable {
        try {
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
        // 帧粒度（3.5.0）：用户在设置页选「单帧 / 双帧」，**与屏幕状态无关**。
        // 单帧路径不查车况、零额外延迟（原因见 BleHitDetector.onFrame）。
        final boolean singleFrame = BleConfig.INSTANCE.singleFrame();
        final int rssi = r.getRssi();
        final int enter = BleConfig.INSTANCE.enterFor(screenOn);
        final long now = System.currentTimeMillis();
        BleHitDetector.Verdict v =
                BleHitDetector.INSTANCE.onFrame(now, rssi, enter, judge, singleFrame);

        if (v.getHit()) {
            int exit = BleConfig.INSTANCE.exitFor(enter);
            BleEnv.log("BLE_HIT", "命中|rssi=" + rssi + "|enter=" + enter + "|exit=" + exit
                    + "|hits=" + v.getHits() + "|屏=" + (screenOn ? "亮" : "灭")
                    + "|口袋=" + ConfigStore.INSTANCE.getBlePocket()
                    + (singleFrame ? "|单帧" : "|双帧")
                    + (v.getNeedPowerCheck() ? "|无接近证据" : ""));
            // 车已经上电了还去解锁：物理上多余，也是状态机推断失手时的最后一道闸。
            // 状态机此时已进入 TRIGGERED（"我们来过"这件事记住了），不会因为跳过下发而反复命中。
            long hold = BleHitDetector.INSTANCE.powerHoldRemainMs(now);
            if (hold > 0) {
                BleEnv.log("BLE_SKIP", "车已上电（抑制剩余 " + (hold / 1000)
                        + " s），本次命中不下发解锁");
                return;
            }
            // 没有接近证据的命中：先让执行层查一次车况再决定（见 BleLocalExec.runFlow）。
            // 亮屏时状态机已复位，「息屏可用」关着时离车全程零帧 —— RSSI 无法区分
            // "人从外面走过来"和"人本来就在车里"，只能靠"车熄火没有"裁一次。
            BleLocalExec.onHit(now, v.getNeedPowerCheck());
            return;
        }
        if (v.getReset()) {
            BleEnv.log("BLE_RESET", "离开已确认，复位待机（可再次解锁）|rssi=" + rssi
                    + "|exit=" + BleConfig.INSTANCE.exitFor(enter));
            return;
        }
        if (v.getSuppressed()) {
            BleEnv.log("BLE_SUPPRESS", "命中被 30 s 最小间隔挡下|rssi=" + rssi);
            return;
        }
        // 常规帧：限流（5 s 一行），格式固定便于肉眼扫
        BleEnv.frame("rssi=" + rssi + "|enter=" + enter + "|state=" + v.getState()
                + "|hits=" + v.getHits() + "|屏=" + (screenOn ? "亮" : "灭")
                + (v.getLost() ? "|lost" : ""));
    }
}
