package com.bydhooker.autostart.hook.ble;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.Context;

import com.bydhooker.autostart.bridge.ConfigStore;

import java.util.Set;

/**
 * **车机蓝牙（BR/EDR）连接态判定** —— 跑在 `com.xiaomi.bluetooth` 进程内（`docs/79`）。
 *
 * 【为什么需要它】红绿灯/等灯时 `speed == 0` 放行 + 车况常取不到按 U4 放行，两重失效会
 * 误解锁/误锁（`docs/72` C2 已下结论）。车机 BT 连接态是**本地毫秒级可得**的信号，
 * 不受云端取帧成功率影响，用它给三条链各加一层门禁。
 *
 * 【语义边界，必须记牢】
 *  · `已连接` ⇒ 车机在通电（**不等于整车 READY**，也不等于人在车里）；
 *  · `未连接` ⇒ **什么都不能说明**（车主可能没配对 / 没开蓝牙 / 连着耳机）。实测反证：
 *    20:24:19 车机侧断电时 BT 断开，而当时 RSSI 还是 −42（手机贴车），之后再走远才判离
 *    （`docs/79 §1`）。所以调用方只能把"已连接"当抑制，"未连接"一律回落到既有判据。
 *
 * 【为什么现查、不 registerReceiver】
 * 项目铁律：跨进程只用 Provider、禁广播（Greezer 冻结会丢）。且本类每帧最多被调用一次
 * （扫描帧间隔中位 6 s），一次 binder 往返（~ms 级）完全可接受，比维护状态缓存更不会出错。
 *
 * 【2026-12-14 勘误：判据实现换过一版】最初实现用
 * `BluetoothManager.getConnectedDevices(profile)` 聚合 8 个 profile（HEADSET/A2DP/…/GATT）——
 * **这是错的 API**：AOSP `BluetoothManager.getDevicesMatchingConnectionStates` 对
 * 非 `GATT`/`GATT_SERVER` 的 profile 一律 `IllegalArgumentException("Profile not supported")`
 * （官方文档参数就写着 "GATT or GATT_SERVER"；android-31 到 Android 16 main 同一行为）。
 * 即 8 个 profile 里 7 个全被 `catch (Throwable)` 静默吞掉、只剩 GATT 真执行，而车机
 * （元Pro）走的是 **HFP**（docs/79 §1 实测，A2DP 都连不上）⇒ 恒 DISCONNECTED，抑制从未生效。
 * 现改为 `BluetoothDevice.isConnected()`：按车机 MAC 判 **ACL 链路**（任何 profile 连着即 true），
 * 正对本判据语义「车机有链路 ⇒ 通电」。签名两头不一致（OS3 只有 hidden 无参版、SDK 37.2 只有
 * public `isConnected(int transport)`），故 [isConnectedCompat] 反射双签名兼容。它在 API 31 起
 * 标 deprecated（替代品 `BluetoothManager.getConnectionState(dev, profile)` 同样只支持 GATT，
 * 对 HFP 无用），但 API 仍工作，且 docs/74 已核过它走 `AdapterServiceBinder` 门禁、
 * uid 1002 白名单放行。想要 profile 级细分再换
 * `BluetoothAdapter.getProfileProxy()` + `BluetoothProfile.getConnectedDevices()`（B 案）。
 *
 * 【权限】`BLUETOOTH_CONNECT`：本进程 uid 1002（android.uid.bluetooth）天然持有；
 * 且小米的 `bluetooth_restricte_state` 白名单对 appId 1002 无条件放行（`docs/74 §2.1`，
 * OS3.0.314.0 的 `Utils.isAllowToConnect` 已实证同款 0x3ea/0x3e8 豁免）。
 */
public final class BleCarBt {

    /** 已连接。 */
    public static final int CONNECTED = 1;
    /** 未连接（含"蓝牙关闭"——那种情况不可能是已连接）。 */
    public static final int DISCONNECTED = 0;
    /** 无法判断：没选车机 / 适配器不可用 / 查询异常。**调用方按"未连接"的既有路径走**。 */
    public static final int UNKNOWN = -1;

    /** 已配对集合缓存（`getBondedDevices()` 只在需要找设备时命中，60 s 足够）。 */
    private static volatile BluetoothDevice sDev;
    private static volatile String sDevMac = "";
    private static volatile long sDevTs;

    private BleCarBt() {
    }

    /** 当前配置的车机 MAC（大写冒号）；空 = 未选。 */
    public static String configuredMac() {
        try {
            String m = ConfigStore.INSTANCE.getBleCarBtMac();
            return m == null ? "" : m.trim().toUpperCase();
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 查询车机 BT 当前连接态。**每次判定都现查**，不做状态缓存（缓存会让"刚好断开"迟到）。
     *
     * @return {@link #CONNECTED} / {@link #DISCONNECTED} / {@link #UNKNOWN}
     */
    public static int state() {
        final String mac = configuredMac();
        if (mac.isEmpty()) return UNKNOWN;                 // 用户没选 ⇒ 判据不生效

        final Context ctx = BleEnv.ctx();
        if (ctx == null) return UNKNOWN;

        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            if (bm == null) return UNKNOWN;
            BluetoothAdapter ad = bm.getAdapter();
            if (ad == null || !ad.isEnabled()) return DISCONNECTED;   // 蓝牙关 ⇒ 不可能已连接
            // 小米半开（BLE_ON）时 isEnabled() 为 false 但 LE 还在跑；本判据只关心 BR/EDR 链路，
            // 半开态下游标也是"未连接"，与既有行为一致（那种时候走车况判据）。

            BluetoothDevice dev = device(ad, mac);
            if (dev == null) return UNKNOWN;               // 没配对/已重配对 ⇒ 让调用方回落到既有判据

            // 2026-12-14（勘误后的实现，A 案）：按 ACL 链路判「有链路 = 车机通电」。
            // 不再用 BluetoothManager.getConnectedDevices(profile) —— 那个 API 只收
            // GATT/GATT_SERVER，HFP/A2DP 等一律抛 IllegalArgumentException（见类头勘误）。
            Boolean conn = isConnectedCompat(dev);
            if (conn == null) return UNKNOWN;
            return conn ? CONNECTED : DISCONNECTED;
        } catch (Throwable t) {
            return UNKNOWN;
        }
    }

    /** 是否"确定已连接"（调用方最常用的形态，语义自解释）。 */
    public static boolean connected() {
        return state() == CONNECTED;
    }

    /**
     * `BluetoothDevice.isConnected` 双签名兼容（2026-12-14）。
     *
     * 【为什么要反射】两个系统的签名对不上：
     * · OS3（API 36）framework：只有 hidden **无参** `isConnected()Z` —— OS3.0.314.0 实包里
     *   系统代码 12 处全调无参版，带参版零调用；
     * · compileSdk 37.2 public：只有 **`isConnected(int transport)`**（TRANSPORT_BREDR/LE，
     *   API 37 起 public），无参版不在 public SDK（javap 实证）。
     * 直接调任何一个都会在另一头炸（编译不过 / 运行时 NoSuchMethodError）。反射两头都吃，
     * 且本进程 uid 1002 是平台签名共享 uid，不受 hidden API 限制。
     *
     * @return true/false = 查到了；null = 两个签名都不可用（调用方转 UNKNOWN）
     */
    private static Boolean isConnectedCompat(BluetoothDevice dev) {
        // ① 无参版（OS3 + 大概率 OS4 也保留）：语义 = 不分 transport，任何链路连着即 true
        try {
            return (Boolean) dev.getClass().getMethod("isConnected").invoke(dev);
        } catch (NoSuchMethodException ignored) {
            // 继续走 ②
        } catch (Throwable t) {
            return null;
        }
        // ② 带参版（API 37+）：BREDR / LE 两个 transport 都查，任一连着即 true
        try {
            java.lang.reflect.Method m = dev.getClass().getMethod("isConnected", int.class);
            boolean r = Boolean.TRUE.equals(m.invoke(dev, 2 /* TRANSPORT_BREDR */));
            if (!r) r = Boolean.TRUE.equals(m.invoke(dev, 1 /* TRANSPORT_LE */));
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 按 MAC 取已配对设备；60 s 内复用同一个对象（`BluetoothDevice` 本身不可变，安全）。 */
    private static BluetoothDevice device(BluetoothAdapter ad, String mac) {
        final long now = System.currentTimeMillis();
        if (mac.equals(sDevMac) && sDev != null && now - sDevTs < 60_000L) return sDev;
        try {
            Set<BluetoothDevice> bonded = ad.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    String a = d.getAddress();
                    if (a != null && a.equalsIgnoreCase(mac)) {
                        sDev = d;
                        sDevMac = mac;
                        sDevTs = now;
                        return d;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        sDev = null;
        sDevMac = mac;
        sDevTs = now;      // 未找到也记时间，避免每帧都打一次 getBondedDevices
        return null;
    }
}
