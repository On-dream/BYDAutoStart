package com.bydhooker.autostart.hook.ble;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;

import com.bydhooker.autostart.bridge.ConfigStore;

import java.util.List;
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
 * 正对本判据语义「车机有链路 ⇒ 通电」。
 * 【2026-12-24 再对齐 feature/ble-direct-v6 6.3.9（docs/134）】判定顺序定稿为：
 *   ① 首选**反射无参** `BluetoothDevice.isConnected()`：true 即 CONNECTED、false 即 DISCONNECTED
 *      （12-23 21:18 实车正向：车机上电且手机已连车机 BT → true；断开/断电 → false）；
 *   ② **仅反射抛异常时**才回落 8-profile 循环（老 ROM 兼容路径）；
 *   ③ **不要用全局 `getProfileConnectionState`**（pstate）：实测 HFP 在车机已断开时也恒为 2，
 *      会造成假阴性（docs/134）；7 个经典 profile 的 `bm.getConnectedDevices()` 在 API 37
 *      全抛 `Profile not supported: N`，仅 GATT 能返回且列表不含车机。
 *   （12-14 版曾用「无参失败再试带参 isConnected(int)」双签名兜底；6.3.9 实测无参反射在
 *   OS3/OS4 都可用，带参版属 dead code，按图去掉，改回落 profile 循环。）
 * 它在 API 31 起标 deprecated（替代品 `BluetoothManager.getConnectionState(dev, profile)` 同样只支持
 * GATT，对 HFP 无用），但 API 仍工作，且 docs/74 已核过它走 `AdapterServiceBinder` 门禁、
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

    /**
     * 参与判定的 profile —— **仅作首选判据（反射 isConnected）抛异常时的兜底**（老 ROM 兼容路径）。
     *
     * 【为什么是一组而不是单个】实测本机对 `元Pro` 只有 HFP 连得上、A2DP 两次都失败
     * （`docs/79 §1`，19:36:18/19:36:19 两次 CONNECTING→DISCONNECTED）。只看 A2DP 会
     * 永远判"未连接"；只看 HEADSET 又会漏掉"只连了媒体"的车主。所以**任一 profile 连上即算已连接**。
     *
     * ⚠️ API 37（OS4）实测：7 个经典 profile 的 `bm.getConnectedDevices()` 全抛
     * `IllegalArgumentException("Profile not supported: N")`，只有 GATT 返回列表且不含车机
     * （docs/134）——这条兜底在 OS4 上基本恒 DISCONNECTED，只在反射不可用的老 ROM 上有效。
     */
    private static final int[] PROFILES = {
            BluetoothProfile.HEADSET,   // 1  HFP —— 本机车机实际走这条
            BluetoothProfile.A2DP,      // 2
            11,                         // A2DP_SINK（@hide，SDK 无常量）
            12,                         // AVRCP_CONTROLLER（@hide）
            6,                          // PBAP（@hide）
            9,                          // MAP（@hide）
            4,                          // HID_HOST（@hide）
            BluetoothProfile.GATT,      // 7  BLE 链路（车机若走 GATT 也算"有链路"）
    };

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

            // ① 首选：反射无参 `BluetoothDevice.isConnected()`（docs/134 实车正向验证：
            //    12-23 21:18 车机上电且手机已连车机 BT → true；断开/断电 → false）。
            //    true 即 CONNECTED、false 即 DISCONNECTED —— 能拿到布尔答案就直接返回。
            //    注意：不要用 getProfileConnectionState（HFP pstate 断开时也恒为 2，假阴性，docs/134）。
            try {
                Object r = BluetoothDevice.class.getMethod("isConnected").invoke(dev);
                if (Boolean.TRUE.equals(r)) return CONNECTED;
                return DISCONNECTED;
            } catch (Throwable ignored) {
                // ② 反射抛异常（方法不存在/不可调用）→ 才回落 profile 循环（老 ROM 兼容）
            }

            // 兜底：遍历 profile 调 BluetoothManager.getConnectedDevices(profile)。
            // API 37 实测 7 个经典 profile 全抛 "Profile not supported: N"、仅 GATT 能返回
            // 且列表不含车机（docs/134），故这里基本走到底 return DISCONNECTED；
            // 逐 profile catch，避免单个失败拖累其它。
            for (int profile : PROFILES) {
                try {
                    List<BluetoothDevice> list = bm.getConnectedDevices(profile);
                    if (list != null && list.contains(dev)) return CONNECTED;
                } catch (Throwable ignored) {
                }
            }
            return DISCONNECTED;
        } catch (Throwable t) {
            return UNKNOWN;
        }
    }

    /** 是否"确定已连接"（调用方最常用的形态，语义自解释）。 */
    public static boolean connected() {
        return state() == CONNECTED;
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
