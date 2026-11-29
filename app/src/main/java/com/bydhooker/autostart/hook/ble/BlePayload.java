package com.bydhooker.autostart.hook.ble;

import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.os.ParcelUuid;
import android.util.SparseArray;

import com.bydhooker.autostart.bridge.BridgeContract;

import java.util.UUID;

/**
 * 广播解析：**是不是 BYD / 是不是我这台**（`docs/46` §3 F1、F2）。
 *
 * 【为什么身份判定放在软件层】
 * `manufacturerId` 不是公司 ID，而是 **MAC 派生**（`0xF2CC = (MAC[1]<<8)|MAC[0]`，
 * 实测 5 台车逐台吻合）。所以
 * · filter 只能用全系共用的 128-bit Service UUID（一条覆盖所有 BYD）；
 * · "哪台是我的车"必须在广播里把 MAC 还原出来再比 —— 这也是同场 5 台 BYD 时唯一的区分手段。
 *
 * 【为什么不建字符串比较】
 * 每帧都会走一遍（同场多台 BYD 时可达 20 帧/s）。这里全程用 `byte[6]` 逐字节比，
 * 不拼 `String`、不 `String.split`、不分配除返回值外的对象。目标 MAC 只解析一次并缓存。
 */
public final class BlePayload {

    private static final String TAG = "BYDHK_BLE";

    /** 全系比亚迪共用：`42 59 44 20 41 55 54 4F` = "BYD AUTO" + 固定后缀。 */
    public static final UUID BYD_SERVICE_UUID =
            UUID.fromString(BridgeContract.BLE_BYD_SERVICE_UUID);

    /** 追加进系统扫描的那一条 filter（全局唯一实例，避免每次重建）。 */
    public static final ScanFilter BYD_FILTER = new ScanFilter.Builder()
            .setServiceUuid(new ParcelUuid(BYD_SERVICE_UUID))
            .build();

    private BlePayload() {
    }

    /**
     * MAC 字符串 → 6 字节。支持 `AA:BB:CC:DD:EE:FF` / `aa-bb-...`；非法返回 null。
     * 调用方负责缓存（不要每帧解析）。
     */
    public static byte[] parseMac(String mac) {
        if (mac == null) return null;
        String s = mac.trim().replace('-', ':');
        if (s.length() != 17) return null;
        byte[] out = new byte[6];
        int oi = 0;
        for (int i = 0; i < 17; ) {
            int hi = hex(s.charAt(i));
            int lo = hex(s.charAt(i + 1));
            if (hi < 0 || lo < 0) return null;
            out[oi++] = (byte) ((hi << 4) | lo);
            i += 3;
        }
        return out;
    }

    private static int hex(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    /**
     * 是不是 BYD 的广播。
     *
     * 主判据 = 128-bit Service UUID（全系共用，`BYD BLE3` 实测带）；
     * 兜底 = 名称以 `BYD` 开头（`BYD6` 那类广播结构不同，见 docs/46 §3 F1 备注）。
     * 兜底只在 UUID 读不到时启用，避免误判。
     */
    public static boolean isByd(ScanResult result) {
        if (result == null) return false;
        ScanRecord rec = result.getScanRecord();
        if (rec == null) return false;
        try {
            java.util.List<ParcelUuid> uuids = rec.getServiceUuids();
            if (uuids != null) {
                for (int i = 0; i < uuids.size(); i++) {
                    ParcelUuid p = uuids.get(i);
                    if (p != null && BYD_SERVICE_UUID.equals(p.getUuid())) return true;
                }
            }
            String name = rec.getDeviceName();
            if (name != null && name.startsWith("BYD")) return true;
        } catch (Throwable ignored) {
            // 解析异常按"不是"处理：宁可漏一帧，不可误判
        }
        return false;
    }

    /**
     * 广播里的 MAC 是否等于目标 MAC。
     *
     * 还原规则（`docs/46` §3 F2）：`mfgId = (MAC[1]<<8)|MAC[0]`，`data[0..3] = MAC[2..5]`。
     *
     * @param target 由 {@link #parseMac(String)} 解析并缓存的 6 字节；null → 恒 false
     */
    public static boolean matchesMac(ScanResult result, byte[] target) {
        if (result == null || target == null) return false;
        ScanRecord rec = result.getScanRecord();
        if (rec == null) return false;
        try {
            SparseArray<byte[]> arr = rec.getManufacturerSpecificData();
            if (arr == null || arr.size() == 0) return false;
            for (int i = 0; i < arr.size(); i++) {
                int id = arr.keyAt(i);
                byte[] d = arr.valueAt(i);
                if (d == null || d.length < 4) continue;
                if ((id & 0xFF) != (target[0] & 0xFF)) continue;
                if (((id >> 8) & 0xFF) != (target[1] & 0xFF)) continue;
                if (d[0] == target[2] && d[1] == target[3]
                        && d[2] == target[4] && d[3] == target[5]) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
