package com.bydhooker.autostart.hook.ble;

import android.content.SharedPreferences;

import com.bydhooker.autostart.core.EventLog;

import java.io.File;

import io.github.libxposed.api.XposedInterface;

/**
 * BLE 执行源的**总装配**（`docs/46` §5 / §13），由 {@code XposedModuleEntry} 在
 * `com.xiaomi.bluetooth` 的 `onPackageLoaded` 里调用。
 *
 * 装 4 个 hook + 1 套执行层：
 * | 组件 | 作用 | 失败后果 |
 * |---|---|---|
 * | {@link BleFilterHook} | 追加 BYD UUID filter | 收不到车的广播（功能静默失效，T1 会暴露） |
 * | {@link BleScanHook} | 收结果 + 判定 | 同上 |
 * | {@link BleScanPolicyHook} | 息屏提档 / 夜间续扫 / 屏幕状态 | 只用系统当前档位（延迟变长） |
 * | {@link BleLocalExec} | 就地下发 | 只记日志不下发 |
 *
 * 【顺序】先装 hook（尽早能收到帧）→ 再异步装配执行层（解密/解 so 要几百毫秒）。
 * 【幂等】`XposedModuleEntry` 侧用 AtomicBoolean 挡重复；这里再挡一次也无害。
 * 【安全】本方法整体被调用方 try/catch 包住；内部每一步也各自兜异常 ——
 * 任何失败都只降级，**绝不让蓝牙扩展进程崩**。
 */
public final class BleHookEntry {

    private static volatile boolean sInstalled;

    private BleHookEntry() {
    }

    public static void install(XposedInterface xi, ClassLoader cl,
                               SharedPreferences sp, File filesDir,
                               String moduleApkPath, String dataDir) {
        if (sInstalled) return;
        sInstalled = true;

        BleEnv.attach(BleEnv.ctx(), filesDir);
        // ⚠️ 不要在这里用 `getSystemContext()` 兜底：它的包名是 "android"，
        // 而本进程 uid=1002（bluetooth），写 Settings.Global 会被 SettingsProvider 拒
        //（实测 "Given calling package android does not match caller's uid 1002"）。
        // 可靠 Context 来自：① `MiuiScanManagerV2.mContext`（isMiCarScan/isAllowScan 的 this）
        // ② 屏幕广播的入参 —— 两者都是**本包真实 Context**，见 BleScanPolicyHook / BleEnv.attach。
        try {
            EventLog.INSTANCE.init(filesDir);
        } catch (Throwable ignored) {
        }
        BleEnv.log("BLE_INIT", "装配开始|apk=" + moduleApkPath + "|dir=" + filesDir
                + "|sp=" + (sp != null));

        boolean f = BleFilterHook.install(xi, cl);
        boolean s = BleScanHook.install(xi, cl);
        BleScanPolicyHook.install(xi, cl);

        // 执行层异步装配：解密凭据 + 解 so 要几百毫秒，不能压住注入回调
        try {
            BleLocalExec.init(sp, filesDir, moduleApkPath, dataDir);
        } catch (Throwable t) {
            BleEnv.warn("BLE_INIT_ERR", "执行层装配投递失败：" + t.getClass().getSimpleName());
        }

        BleEnv.log("BLE_INIT", "装配完成|filter=" + f + "|scan=" + s);

        // 文件副本：只给排障用（adb/root 可直接看），判定依据是 BleEnv 写的 Settings.Global
        try {
            java.io.File dir = new java.io.File(filesDir, "bydhooker");
            dir.mkdirs();
            java.io.File ready = new java.io.File(dir, "ble.ready");
            java.io.FileOutputStream out = new java.io.FileOutputStream(ready);
            out.write(("1|filter=" + f + "|scan=" + s + "|ts=" + System.currentTimeMillis())
                    .getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
        }
    }
}
