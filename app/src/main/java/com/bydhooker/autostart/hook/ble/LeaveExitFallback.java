package com.bydhooker.autostart.hook.ble;

import com.bydhooker.autostart.core.EventLog;

/**
 * 6.4.9（docs/150）：广播单帧跌破 exit 的「先建连确认」与「广播回退」状态机。
 *
 * 【为什么需要】12-27 14:33:47 实车（6.4.8）：广播 RSSI 从 -76 一帧跌到 -92（< exit -90）
 * 直接 `BLE_DISARM` → `BleAutoLock.onLeftConfirmed` → 云端兜底落锁 + CLOSEAIR 整车下电；
 * 紧接着建连后连接态 RSSI 是 -67 → -53（手机实际仍在近处），-92 只是瞬时衰减/遮挡。
 *
 * 【用户拍板（12-27 16:50/16:55）】
 *  ① 首帧跌破 exit 也走 LEAVE_CHECK：马上建连取连接态 RSSI（不要求握手成功）；
 *  ② 拿不到连接态 RSSI → 回退广播态判定，且**连续 2 帧 < exit** 才判离车；
 *  ③ 断帧 30 s 复位行为不变（仍在 BleScanHook 直接落锁）。
 *
 * 状态：
 *  - CONFIRMING：已收到单帧 < exit（该帧记为连续第 1 帧），正在建连取连接态 RSSI；
 *  - BROADCAST ：没拿到连接态 RSSI，回退广播计数，连续 2 帧 < exit 触发落锁；
 *  - NONE      ：无待确认（正常）。
 */
public final class LeaveExitFallback {

    private static final int MODE_NONE = 0;
    private static final int MODE_CONFIRMING = 1;
    private static final int MODE_BROADCAST = 2;

    /** 建连取连接态 RSSI 的等待上限：超过还没拿到连接态就回退广播判定。 */
    private static final long CONFIRM_TIMEOUT_MS = 10_000L;

    /** 广播回退判离车要求：连续这么多帧 < exit。 */
    private static final int FALLBACK_FRAMES = 2;

    private static final Object LOCK = new Object();
    private static int sMode = MODE_NONE;
    private static int sBelowExitFrames = 0;
    private static long sConfirmStartWall = 0L;

    private LeaveExitFallback() {
    }

    /** 广播单帧跌破 exit（BleScanHook 的 left 事件）：进入建连确认，当前帧记为连续第 1 帧。 */
    public static void onExitFrame(long wallNow) {
        synchronized (LOCK) {
            sMode = MODE_CONFIRMING;
            sBelowExitFrames = 1;
            sConfirmStartWall = wallNow;
        }
        EventLog.INSTANCE.info("BLE_LEAVE_FALLBACK",
                "单帧跌破 exit → 建连取连接态 RSSI（LEAVE_CHECK 判定，不直接落锁）");
    }

    /**
     * LEAVE_CHECK 已取得连接态 RSSI：交给连接态三帧递减判据，不再走广播回退。
     * 若已超时转广播回退，此时拿到连接态 RSSI 也取消回退（继续由 LEAVE_CHECK 判定）。
     */
    public static void onLinkRssi() {
        boolean changed = false;
        synchronized (LOCK) {
            if (sMode != MODE_NONE) {
                sMode = MODE_NONE;
                sBelowExitFrames = 0;
                changed = true;
            }
        }
        if (changed) {
            EventLog.INSTANCE.info("BLE_LEAVE_FALLBACK", "已取得连接态 RSSI → 交由 LEAVE_CHECK 判定");
        }
    }

    /**
     * 拿不到连接态 RSSI（没建起连 / 会话在拿到连接态前结束）→ 回退广播态判定：
     * 已连续 FALLBACK_FRAMES 帧 < exit 则立刻判离车，否则继续数后续广播帧。
     */
    public static void onLeaveUnavailable(String why) {
        boolean fire = false;
        int count = 0;
        synchronized (LOCK) {
            if (sMode != MODE_CONFIRMING) return;
            sMode = MODE_BROADCAST;
            count = sBelowExitFrames;
            if (count >= FALLBACK_FRAMES) {
                sMode = MODE_NONE;
                sBelowExitFrames = 0;
                fire = true;
            }
        }
        EventLog.INSTANCE.info("BLE_LEAVE_FALLBACK",
                "未取得连接态 RSSI（" + why + "）→ 回退广播态判定（需连续 "
                        + FALLBACK_FRAMES + " 帧 < exit）");
        if (fire) fireFallbackLock(count);
    }

    /**
     * 每个非触发广播帧调用（BleScanHook）：维护连续 < exit 计数；CONFIRMING 超时自动回退广播判定；
     * 广播回退模式下连续 FALLBACK_FRAMES 帧 < exit → 判离车落锁。
     */
    public static void onBroadcastFrame(long wallNow, int rssi, int exit) {
        boolean fire = false;
        boolean timedOut = false;
        int count = 0;
        synchronized (LOCK) {
            if (sMode == MODE_NONE) return;
            if (rssi < exit) {
                sBelowExitFrames++;
            } else {
                sBelowExitFrames = 0;
            }
            if (sMode == MODE_CONFIRMING && wallNow - sConfirmStartWall >= CONFIRM_TIMEOUT_MS) {
                sMode = MODE_BROADCAST;
                timedOut = true;
            }
            if (sMode == MODE_BROADCAST && sBelowExitFrames >= FALLBACK_FRAMES) {
                count = sBelowExitFrames;
                sMode = MODE_NONE;
                sBelowExitFrames = 0;
                fire = true;
            }
        }
        if (timedOut) {
            EventLog.INSTANCE.info("BLE_LEAVE_FALLBACK",
                    "建连 " + (CONFIRM_TIMEOUT_MS / 1000)
                            + "s 未取得连接态 RSSI → 回退广播态判定（需连续 " + FALLBACK_FRAMES
                            + " 帧 < exit）");
        }
        if (fire) fireFallbackLock(count);
    }

    /** 取消待确认状态（靠近命中 / 断帧复位 / 落锁流程已自行处理）。 */
    public static void cancel(String why) {
        boolean had;
        synchronized (LOCK) {
            had = sMode != MODE_NONE;
            sMode = MODE_NONE;
            sBelowExitFrames = 0;
        }
        if (had) {
            EventLog.INSTANCE.debug("BLE_LEAVE_FALLBACK", "取消（" + why + "）");
        }
    }

    private static void fireFallbackLock(int count) {
        EventLog.INSTANCE.info("BLE_LEAVE_FALLBACK",
                "广播回退：连续 " + count + " 帧 < exit → 判离车落锁");
        try {
            BleAutoLock.onLeftConfirmed("广播回退：连续 " + count + " 帧 < exit");
        } catch (Throwable t) {
            EventLog.INSTANCE.warn("BLE_LEAVE_FALLBACK",
                    "广播回退落锁异常：" + t.getClass().getSimpleName());
        }
    }
}
