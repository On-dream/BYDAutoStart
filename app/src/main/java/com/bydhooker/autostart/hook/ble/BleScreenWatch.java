package com.bydhooker.autostart.hook.ble;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.PowerManager;

/**
 * 自持的亮灭屏广播（4.1.1，`docs/48` §6）。
 *
 * 【为什么不用宿主的接收器了】OS4 的接收器是 `MiuiScanManagerV2$d`、OS3 是独立类 `O4`
 * ——**每换一版编译产物就换一个名字**，候选表永远追不完。用户机 `25019PNF3C`（OS3）
 * 上两个候选都不存在，于是 `screenOn()` 只能靠首次 `isInteractive()` 猜，
 * 亮/息屏阈值不切换、「优化解锁体验」也永远对不上账。
 *
 * 【做法】拿到本包 Context 后，**自己** `registerReceiver` 一份 `ACTION_SCREEN_ON/OFF`。
 * 这是普通应用就能注册的非保护广播，与宿主的实现、混淆名完全无关。
 * 同一个进程里与宿主接收器并存是安全的：`BleEnv.setScreenOn` 对同值调用是空操作，
 * 只有值真正翻转时才走状态机那套逻辑。
 *
 * 【失败降级】注册抛异常（理论上不会）只记一条 WARN，不影响收帧与判定。
 */
public final class BleScreenWatch {

    private static volatile boolean sRegistered;

    private BleScreenWatch() {
    }

    public static boolean registered() {
        return sRegistered;
    }

    /** 幂等；由 {@link BleEnv#attach} 在第一次拿到 Context 时调用。 */
    public static void ensure(Context c) {
        if (c == null || sRegistered) return;
        sRegistered = true;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_SCREEN_OFF);
            c.registerReceiver(new Rx(), f);
            BleEnv.log("BLE_SCREEN", "自持屏幕广播已注册（宿主接收器缺失时的兜底路径）");
            // 注册那一刻先把真实状态落一次：此前 `screenOn()` 可能一直按「亮」猜。
            // old == null 时 setScreenOn 只赋值、不触发状态机迁移，安全。
            try {
                PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
                if (pm != null) BleEnv.setScreenOn(pm.isInteractive());
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            sRegistered = false;
            BleEnv.warn("BLE_SCREEN_ERR", "自持屏幕广播注册失败："
                    + t.getClass().getSimpleName() + "|" + t.getMessage());
        }
    }

    static final class Rx extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            try {
                // 这个入参同样是本包真实 Context（和宿主接收器 hook 的来源一致）
                if (context != null && !BleEnv.hasCtx()) BleEnv.attach(context, null);
                String a = intent == null ? null : intent.getAction();
                if (Intent.ACTION_SCREEN_ON.equals(a) || Intent.ACTION_SCREEN_OFF.equals(a)) {
                    BleLocalExec.refreshNow();   // 提档判定要用最新配置
                    BleEnv.setScreenOn(Intent.ACTION_SCREEN_ON.equals(a));
                    // 宿主接收器挂上了就由它负责对账，这里再跑一遍只会把 BLE_BOOST_* 刷两遍
                    String rcv = BleScanPolicyHook.rcvHitClass();
                    if (rcv == null || rcv.isEmpty()) {
                        try {
                            BleScanPolicyHook.enforce();
                        } catch (Throwable t) {
                            BleEnv.warn("BLE_BOOST_ERR", t.getClass().getSimpleName());
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
    }
}
