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
            // 6.1.29：BLE 链路日志放宽到 512 KB（帧/握手明细多，排查需要更长留存）
            EventLog.INSTANCE.init(filesDir, 512);
        } catch (Throwable ignored) {
        }
        BleEnv.log("BLE_INIT", "装配开始|apk=" + moduleApkPath + "|dir=" + filesDir
                + "|sp=" + (sp != null));

        // 排障开关（docs/48 §4 R1）：`files/bydhooker/anchor.force` 存在时**跳过甲**、只走乙。
        // 用于在本机（甲的候选表本来就能命中）验证乙的定位逻辑，不改配置、不加设置项，
        // `adb shell su -c 'touch /data/user_de/0/com.xiaomi.bluetooth/files/bydhooker/anchor.force'`
        boolean forceAnchor = new File(new File(filesDir, "bydhooker"), "anchor.force").exists();

        boolean f = false;
        boolean s = false;
        if (!forceAnchor) {
            f = BleFilterHook.install(xi, cl);
            s = BleScanHook.install(xi, cl);
        }
        BleScanPolicyHook.install(xi, cl);

        // 方案乙（docs/48 §5）：甲（候选名表）有任一项 MISS 时挂框架锚点。
        // 锚点不认混淆名，靠 `BluetoothLeScanner#startScan` 入参拿 filter 与回调；
        // 甲的 scan 若已挂上，锚点会因为共用去重表而不会重复挂同一个方法。
        boolean anchor = false;
        if (forceAnchor || !f || !s) {
            try {
                anchor = BleAnchorHook.install(xi);
            } catch (Throwable t) {
                BleEnv.warn("BLE_HOOK_MISS", "框架锚点装配异常：" + t.getClass().getSimpleName());
            }
        }

        // 执行层异步装配：解密凭据 + 解 so 要几百毫秒，不能压住注入回调
        try {
            BleLocalExec.init(sp, filesDir, moduleApkPath, dataDir);
        } catch (Throwable t) {
            BleEnv.warn("BLE_INIT_ERR", "执行层装配投递失败：" + t.getClass().getSimpleName());
        }

        BleEnv.log("BLE_INIT", "装配完成|filter=" + f + "|scan=" + s
                + "|anchor=" + anchor + (anchor ? "（乙：等首个会话）" : ""));

        // 定位结果单独一行：甲靠"候选名表 + 顺序探测"、乙靠"框架锚点 + 类型形状"，
        // 所以必须留下**这台机器实际命中了哪条路 / 哪个类名**，否则现场只能靠猜。
        // 排障时先看这一行：一行就能判断跑的是哪套混淆名、哪个点没挂上。
        // anchor=1 且 filter/scan 显示 anchor ⇒ 走的是乙，真实类名在 BLE_SESSION 那行里。
        final String loc = "filter=" + (f ? BleTargets.shortName(BleFilterHook.hitClass())
                    : anchor ? "anchor" : "-")
                + "|scan=" + (s ? BleTargets.shortName(BleScanHook.hitClass())
                    : anchor ? "anchor" : "-")
                + "|mgr=" + BleTargets.shortName(BleScanPolicyHook.mgrHitClass())
                + "|rcv=" + BleTargets.shortName(BleScanPolicyHook.rcvHitClass())
                + "|isAllowScan=" + (BleScanPolicyHook.allowScanHooked() ? 1 : 0)
                + "|doze=" + (BleScanPolicyHook.dozeAnchorHooked() ? 1 : 0)
                + "|anchor=" + (anchor ? 1 : 0)
                + (forceAnchor ? "|force=1" : "");
        // loc 在前、fingerprint 在末尾：4.0.3 时 fingerprint 的字段名是 `sdk=`，被掩码
        // 关键字 `dk` 命中后会把值吃到行尾（`|` 不算分隔符），整行只剩 `命中|sdk=***`。
        // 4.0.5 已把该字段改名 `api=`（见 BleTargets.fingerprint 注释），掩码不再命中；
        // 顺序保留"定位信息优先"，行尾放版本指纹，读起来也更顺手。
        BleEnv.log("BLE_LOCATOR", "命中|" + loc + "|" + BleTargets.fingerprint());

        // 文件副本：只给排障用（adb/root 可直接看），判定依据是 BleEnv 写的 Settings.Global
        try {
            java.io.File dir = new java.io.File(filesDir, "bydhooker");
            dir.mkdirs();
            java.io.File ready = new java.io.File(dir, "ble.ready");
            java.io.FileOutputStream out = new java.io.FileOutputStream(ready);
            out.write(("1|filter=" + f + "|scan=" + s + "|anchor=" + anchor + "|" + loc
                    + "|" + BleTargets.fingerprint() + "|ts=" + System.currentTimeMillis())
                    .getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
        }
    }
}
