package com.bydhooker.autostart.hook.ble;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;

import com.bydhooker.autostart.bridge.ConfigStore;
import com.bydhooker.autostart.core.EventLog;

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
 * 【权限】`BLUETOOTH_CONNECT`：本进程 uid 1002（android.uid.bluetooth）天然持有；
 * 且小米的 `bluetooth_restricte_state` 白名单对 appId 1002 无条件放行（`docs/74 §2.1`）。
 *
 * 【6.3.6 排障增强（docs/131）】
 * 12-23 01:11 行驶中触发落锁时 `state()` 没返回 CONNECTED（无 `BLE_CARBT_SKIP`），
 * 但用户确认当时手机已连车机 BT；旧实现把所有异常静默吞成 UNKNOWN/DISCONNECTED，
 * 现场无任何痕迹。本次只加**判定日志**与**两级设备级兜底**，判定语义不变：
 *  · 每次判定打一行 `BLE_CARBT state=…|reason=…|mac=…|lookup=…|profiles=…|pstate=…`；
 *  · 兜底①：`getBondedDevices()` 失败/没找到时，用 `getRemoteDevice(mac)` 直接构造设备对象；
 *  · 兜底②：所有 profile 查询都抛异常时，反射试 `BluetoothDevice.isConnected()`（设备级，
 *    不会把耳机误判成车机；全局 `getProfileConnectionState` 只写进日志供排障，不参与判定）。
 */
public final class BleCarBt {

    /** 已连接。 */
    public static final int CONNECTED = 1;
    /** 未连接（含"蓝牙关闭"——那种情况不可能是已连接）。 */
    public static final int DISCONNECTED = 0;
    /** 无法判断：没选车机 / 适配器不可用 / 查询异常。**调用方按"未连接"的既有路径走**。 */
    public static final int UNKNOWN = -1;

    private static final String TAG = "BLE_CARBT";

    /**
     * 参与判定的 profile。
     *
     * 【为什么是一组而不是单个】实测本机对 `元Pro` 只有 HFP 连得上、A2DP 两次都失败
     * （`docs/79 §1`，19:36:18/19:36:19 两次 CONNECTING→DISCONNECTED）。只看 A2DP 会
     * 永远判"未连接"；只看 HEADSET 又会漏掉"只连了媒体"的车主。所以**任一 profile 连上即算已连接**。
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
        if (mac.isEmpty()) {
            log("unknown", "macEmpty", mac, "", "");
            return UNKNOWN;                                 // 用户没选 ⇒ 判据不生效
        }

        final Context ctx = BleEnv.ctx();
        if (ctx == null) {
            log("unknown", "ctxNull", mac, "", "");
            return UNKNOWN;
        }

        try {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            if (bm == null) {
                log("unknown", "bmNull", mac, "", "");
                return UNKNOWN;
            }
            BluetoothAdapter ad = bm.getAdapter();
            if (ad == null) {
                log("disconnected", "adapterNull", mac, "", "");
                return DISCONNECTED;
            }
            if (!ad.isEnabled()) {
                // 小米半开（BLE_ON）时 isEnabled() 为 false 但 LE 还在跑；本判据只关心 BR/EDR 链路，
                // 半开态下游标也是"未连接"，与既有行为一致（那种时候走车况判据）。
                log("disconnected", "btOff", mac, "", "");
                return DISCONNECTED;
            }

            Lookup lk = findBonded(ad, mac);
            BluetoothDevice dev = lk.dev;
            String lookup = lk.note;
            if (dev == null) {
                // 兜底①：不依赖 getBondedDevices（它可能因权限/厂商实现抛异常），直接按地址构造。
                try {
                    dev = ad.getRemoteDevice(mac);
                    if (dev != null) lookup = lookup + "->remoteDevice";
                } catch (Throwable t) {
                    lookup = lookup + "|remoteErr:" + t.getClass().getSimpleName();
                }
            }
            if (dev == null) {
                log("unknown", "noDevice", mac, lookup, "");
                return UNKNOWN;                             // 没配对/已重配对 ⇒ 让调用方回落到既有判据
            }

            // 6.3.9：设备级 BluetoothDevice.isConnected() 作首选判据（6.3.8 实车正向验证通过）：
            // 12-23 21:18 车机上电且手机连车机 BT 时 isConnected=true，断开后 false。
            // 反面：API 37 上 7 个经典 profile 调 bm.getConnectedDevices() 全抛
            // "Profile not supported: N"；全局 pstate=HFP:2 在断开时也恒为 2（不可信）。
            // 因此 isConnected() 能给出布尔答案就直接返回，profile 循环只留作反射失败时的兜底。
            String d;
            try {
                Object r = BluetoothDevice.class.getMethod("isConnected").invoke(dev);
                d = "isConnected=" + r;
                if (Boolean.TRUE.equals(r)) {
                    log("connected", "device.isConnected", mac, lookup, d + "|" + pstate(ad));
                    return CONNECTED;
                }
                log("disconnected", "device.isConnected", mac, lookup, d + "|" + pstate(ad));
                return DISCONNECTED;
            } catch (Throwable t) {
                d = "isConnected!" + err(t);
            }

            StringBuilder prof = new StringBuilder(d).append(' ');
            boolean allFailed = true;
            for (int profile : PROFILES) {
                final String name = profileName(profile);
                try {
                    List<BluetoothDevice> list = bm.getConnectedDevices(profile);
                    allFailed = false;
                    final boolean hit = list != null && list.contains(dev);
                    prof.append(name).append('=').append(hit ? "Y" : (list == null ? "null" : String.valueOf(list.size()))).append(' ');
                    if (hit) {
                        log("connected", "profile:" + name, mac, lookup, prof + "|" + pstate(ad));
                        return CONNECTED;
                    }
                } catch (Throwable t) {
                    prof.append(name).append('!').append(err(t)).append(' ');
                }
            }
            log("disconnected", allFailed ? "allProfilesFailed" : "noProfile", mac, lookup,
                    prof + "|" + pstate(ad));
            return DISCONNECTED;
        } catch (Throwable t) {
            log("unknown", "err:" + t.getClass().getSimpleName(), mac, "", "");
            return UNKNOWN;
        }
    }

    /** 是否"确定已连接"（调用方最常用的形态，语义自解释）。 */
    public static boolean connected() {
        return state() == CONNECTED;
    }

    /** 按 MAC 取已配对设备；60 s 内复用同一个对象（`BluetoothDevice` 本身不可变，安全）。 */
    private static Lookup findBonded(BluetoothAdapter ad, String mac) {
        final Lookup r = new Lookup();
        final long now = System.currentTimeMillis();
        if (mac.equals(sDevMac) && sDev != null && now - sDevTs < 60_000L) {
            r.dev = sDev;
            r.note = "cache";
            return r;
        }
        try {
            Set<BluetoothDevice> bonded = ad.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    String a = d.getAddress();
                    if (a != null && a.equalsIgnoreCase(mac)) {
                        sDev = d;
                        sDevMac = mac;
                        sDevTs = now;
                        r.dev = d;
                        r.note = "bonded";
                        return r;
                    }
                }
                r.note = "notBonded(" + bonded.size() + ")";
            } else {
                r.note = "bondedNull";
            }
        } catch (Throwable t) {
            r.note = "bondedErr:" + t.getClass().getSimpleName();
        }
        sDev = null;
        sDevMac = mac;
        sDevTs = now;      // 未找到也记时间，避免每帧都打一次 getBondedDevices
        return r;
    }

    private static final class Lookup {
        BluetoothDevice dev;
        String note = "";
    }

    /** 异常摘要：类名:message，截断避免日志过长（message 为空时只给类名）。 */
    private static String err(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isEmpty()) return t.getClass().getSimpleName();
        m = m.replace('\n', ' ').trim();
        if (m.length() > 48) m = m.substring(0, 48) + "…";
        return t.getClass().getSimpleName() + ":" + m;
    }

    private static String profileName(int profile) {
        switch (profile) {
            case BluetoothProfile.HEADSET: return "HFP";
            case BluetoothProfile.A2DP: return "A2DP";
            case BluetoothProfile.GATT: return "GATT";
            case 11: return "A2DP_SINK";
            case 12: return "AVRCP";
            case 6: return "PBAP";
            case 9: return "MAP";
            case 4: return "HID";
            default: return String.valueOf(profile);
        }
    }

    /** 诊断用：全局 profile 连接态（2=已连接）。只写日志，**不参与判定**（会把耳机误算成车机）。 */
    private static String pstate(BluetoothAdapter ad) {
        StringBuilder sb = new StringBuilder("pstate=");
        int[] ps = {BluetoothProfile.HEADSET, BluetoothProfile.A2DP};
        for (int p : ps) {
            if (sb.length() > 7) sb.append(',');
            sb.append(profileName(p)).append(':');
            try {
                sb.append(ad.getProfileConnectionState(p));
            } catch (Throwable t) {
                sb.append('!').append(t.getClass().getSimpleName());
            }
        }
        return sb.toString();
    }

    /** 判定留痕：任何分支都打一行（排障「到底走了哪条路」全靠它）。 */
    private static void log(String state, String reason, String mac, String lookup, String detail) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("state=").append(state).append("|reason=").append(reason);
            if (mac != null && !mac.isEmpty()) sb.append("|mac=").append(mac);
            if (lookup != null && !lookup.isEmpty()) sb.append("|lookup=").append(lookup);
            if (detail != null && !detail.isEmpty()) sb.append('|').append(detail);
            EventLog.INSTANCE.debug(TAG, sb.toString());
        } catch (Throwable ignored) {
            // 日志失败绝不影响判定
        }
    }
}
