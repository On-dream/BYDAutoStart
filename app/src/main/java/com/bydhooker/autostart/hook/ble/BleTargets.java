package com.bydhooker.autostart.hook.ble;

import android.os.Build;

/**
 * BLE 链路各注入点的**候选类名表**（docs/48）。
 *
 * 【为什么需要这张表】OS4 → OS3 不是版本迭代而是重写：`com.android.bluetooth.ble.app`
 * 被 R8 重新混淆，同样的代码换了一批字母（`o0`→`R5`、`MiuiThirdPartAppScanManager$e`→`h6`），
 * 而 `MiuiScanManagerV2` 整个类不存在（扫描编排搬进 `MiuiFastConnectService`）。
 * 写死一个类名，必然只能服务一个系统版本；OS3 用户的表现是"开关全开、权限全给、就是没反应"。
 *
 * 【表的形态】每个注入点一组候选，**按探测顺序**排列：本机 SDK 对应的那套排前面，
 * 另一个版本的排后面。类名不存在会抛 `ClassNotFoundException`，直接试下一个，
 * 所以顺序只影响"少抛几次异常"，正确性不依赖顺序。
 *
 * 【维护规则】新系统版本进来后，在对应数组**前面再加一个**类名，不要删旧的 ——
 * 老机型还在用。定位办法（按签名找、不按混淆名猜）：
 *   filter 注入点 → `grep -rl "(Z)Ljava/util/List;"` 且类里有 `BluetoothLeScanner` 字段
 *   结果回调     → `grep -rl "onScanResult(ILandroid/bluetooth/le/ScanResult;)"`
 *   策略类       → `grep -rl "isMiCarScan"`
 *   屏幕接收器   → `grep -rl "ACTION_SCREEN_OFF"`，取其 `BroadcastReceiver` 子类
 *
 * 【已知局限】本表只覆盖"已经见过"的混淆代号。同为大版本的不同机型/不同 OTA 可能又是
 * 第三套名字，那种情况只能靠日志里的 `BLE_HOOK_MISS 试过=...` 定位后补表。
 */
final class BleTargets {

    private static final String P = "com.android.bluetooth.ble.app.";

    /** filter 注入点：持有 `BluetoothLeScanner`、且有 `(Z)List` 方法的编排类。 */
    static final String FILTER_OS4 = P + "o0";          // HyperOS 4.0 / SDK 37 / vc 37
    static final String FILTER_OS3 = P + "R5";          // HyperOS 3.0 / SDK 36 / vc 36

    /** 扫描结果回调：`onScanResult(int, ScanResult)`。OS4 是内部类，OS3 是顶层类。 */
    static final String SCAN_OS4 = P + "MiuiThirdPartAppScanManager$e";
    static final String SCAN_OS3 = P + "h6";

    /** 扫描策略类：`isMiCarScan()` / `isAllowScan()` / `restartThirdPartAppScan()` 的宿主。 */
    static final String MGR_OS4 = P + "MiuiScanManagerV2";
    static final String MGR_OS3 = P + "MiuiFastConnectService";

    /** 屏幕广播接收器：`onReceive(Context, Intent)`，用来切换亮/息屏判定口径。 */
    static final String RCV_OS4 = P + "MiuiScanManagerV2$d";
    static final String RCV_OS3 = P + "O4";

    private BleTargets() {
    }

    /**
     * 本机是不是「新那一套」混淆名。
     *
     * 【为什么用 SDK 而不是 versionCode】装配发生在注入回调里，此时 `BleEnv.ctx()`
     * 常常还是 null，拿不到 PackageManager；而 `Build.VERSION.SDK_INT` 随时可读，
     * 且 OS 大版本与混淆名是一一对应的（OS3=36，OS4=37）。versionCode 只写进日志备查。
     */
    static boolean os4() {
        return Build.VERSION.SDK_INT >= 37;
    }

    static String[] filters() {
        return order(FILTER_OS4, FILTER_OS3);
    }

    static String[] scans() {
        return order(SCAN_OS4, SCAN_OS3);
    }

    static String[] managers() {
        return order(MGR_OS4, MGR_OS3);
    }

    static String[] receivers() {
        return order(RCV_OS4, RCV_OS3);
    }

    private static String[] order(String neu, String old) {
        return os4() ? new String[]{neu, old} : new String[]{old, neu};
    }

    /**
     * 日志里的版本指纹（`versionCode` 要 Context，装配早期拿不到，故用 API 级别 + 系统版本串）。
     *
     * ⚠️ 字段名**必须是 `api` 不能是 `sdk`**：`EventLog.SENSITIVE` 的关键字表里有个无边界的
     * `dk`，会把 `sdk=` 的值一路掩到行尾（`|` 不算分隔符），连带后面的 `os=` 一起消失。
     * 4.0.3/4.0.4 装机实测过两次，别改回去。
     */
    static String fingerprint() {
        return "api=" + Build.VERSION.SDK_INT + "|os=" + Build.DISPLAY;
    }

    /** 缩短成日志里好读的形式：只留包内类名。 */
    static String shortName(String cn) {
        if (cn == null || cn.isEmpty()) return "-";
        int i = cn.lastIndexOf('.');
        return i < 0 ? cn : cn.substring(i + 1);
    }
}
