package com.bydhooker.autostart.island;

import android.os.Bundle;

import com.bydhooker.autostart.bridge.ConfigStore;

/**
 * 超级岛事件协议（架构 C · 乙-B）。
 *
 * 【通道】执行进程 → SystemUI：{@code content://miui.statusbar.notification.public}
 * 的自定义 method {@link #METHOD}；SystemUI 侧 {@code IslandBusHook} 前置短路接收。
 * 之所以走 Provider：项目实证「Greezer 冻结后台应用后广播直接丢弃，Provider 在
 * 冻结/强停下都能穿透」；且 SystemUI 是常驻系统进程，不存在被冻结的接收方。
 *
 * 【只有展示链】本类不参与任何判据/下发，事件丢失最多是没岛，绝不影响上电。
 */
public final class IslandEvent {

    /** SystemUI 的公开通知 Provider（本机 dumpsys package 实测）。 */
    public static final String URI = "content://miui.statusbar.notification.public";
    /** 自定义 method；非本 method 一律原样放行，不改系统行为。 */
    public static final String METHOD = "bydhk_island";

    // ---- 事件类型（对应 docs/37 §8.3 四态状态机）----
    /** S0 开窗（仅 M1）。 */
    public static final String TYPE_OPEN = "OPEN";
    /** S0 窗口顺延，只更新 deadline。 */
    public static final String TYPE_REFRESH = "REFRESH";
    /** S1 起点：上电指令已被受理（CommandSender.sendStart 成功）。 */
    public static final String TYPE_SEND = "SEND";
    /** S3：上电指令下发失败。 */
    public static final String TYPE_FAIL = "FAIL";
    /** S2：复核确认车已上电。 */
    public static final String TYPE_VERIFY_OK = "VERIFY_OK";
    /** S3：复核到上限仍未确认（不是失败、不重试）。 */
    public static final String TYPE_VERIFY_PENDING = "VERIFY_PENDING";
    /** 窗口关闭/未命中，立即收岛。 */
    public static final String TYPE_CLOSE = "CLOSE";

    // ---- 仅解锁（3.4.11）：bleAutoPower 关闭时，BLE 解锁自身的岛反馈 ----
    // 自动上电开启时仍走 OPEN→SEND→VERIFY_OK 序列，这 4 个类型不会被发出。
    /** 下发解锁指令前（car_loading 循环）。 */
    public static final String TYPE_UNLOCK_SEND = "UNLOCK_SEND";
    /** 车端真实执行确认（回执 code=0 或门锁 doorLock 2→1，判据与 M2 上电前等待相同）。 */
    public static final String TYPE_UNLOCK_OK = "UNLOCK_OK";
    /** 已受理但上限内未确认车端执行（冷车"受理≠执行"的已知场景，不谎报成功）。 */
    public static final String TYPE_UNLOCK_PENDING = "UNLOCK_PENDING";
    /** 云端未受理。 */
    public static final String TYPE_UNLOCK_FAIL = "UNLOCK_FAIL";

    /**
     * 【非岛事件】解锁了但车没上电、车还锁着没锁上 —— 要留一条**常驻通知**提醒。
     *
     * 与其它 TYPE_* 的区别：它不是「过程态」，不建岛、不进岛管线，SystemUI 侧
     * 另用独立 channel / 独立 id（4243）发普通通知，能留存到用户手动清除。
     * 复用同一条 Provider 通道，避免再开一个 Hook 面（docs/45）。
     */
    public static final String TYPE_UNLOCKED_WARN = "UNLOCKED_WARN";

    // ---- 离车落锁（4.9.0，docs/53）----
    //
    // 岛三段 + 一条非岛通知，与解锁那组同构（UNLOCK_SEND / UNLOCK_OK / UNLOCK_FAIL + WARN）。
    // 判据全部来自落锁后的车况复核（`BleLocalExec.verifyLockOutcome`），
    // **不看云端 code==0** —— 受理≠执行是项目铁律（docs/45 §3 / docs/50 §5ter）。

    /** 岛 S1：通过车速闸门、即将下发上锁（mode 决定文案是"落锁"还是"落锁下电"）。 */
    public static final String TYPE_LOCK_SEND = "LOCK_SEND";
    /** 岛 S2：复核确认已锁（且请求了下电时，下电也确认了）。 */
    public static final String TYPE_LOCK_OK = "LOCK_OK";
    /** 岛 S3：锁车失败 / 下电失败 / 两者都失败 / 下电未执行（看 {@link #K_FAIL_KIND}）。 */
    public static final String TYPE_LOCK_FAIL = "LOCK_FAIL";
    /**
     * 【非岛事件】落锁结果留存通知。成功也发（"已锁车"），失败发对应的失败文案。
     *
     * 与其它 TYPE_* 的区别同 [TYPE_UNLOCKED_WARN]：不进岛管线、不碰岛计时器，
     * SystemUI 侧用独立 channel / 独立 id 发普通通知，能留存到用户手动清除。
     */
    public static final String TYPE_LOCK_REPORT = "LOCK_REPORT";

    /**
     * 【非岛事件】**未落锁**通知（2026-12-07「落锁下电」关闭时新增）。
     *
     * 触发点：走完车速闸门、准备落锁之前发现 `powerGear == 3`（车还上电着）
     * ⇒ 按用户口径不锁车、也不动状态机，只留一条通知：
     * 「未落锁 · HH:MM 车辆仍是上电状态，不落锁」。
     *
     * 与 [TYPE_LOCK_REPORT] 的区别：那一条是"落锁动作跑完了的结果"，这一条是
     * **动作根本没发**（连 `LOCKDOOR` 都没下发），所以单独一个类型 / 单独一个 id，
     * 不能互相覆盖（否则"已锁车"会把"没锁"顶掉，用户就看不到真正的风险）。
     */
    public static final String TYPE_LOCK_SKIP_POWERED = "LOCK_SKIP_POWERED";

    public static final String K_TYPE = "type";
    public static final String K_TS = "ts";
    public static final String K_DEADLINE = "deadline";
    public static final String K_SOURCE = "source";
    public static final String K_MODE = "mode";
    public static final String K_SEQ = "seq";
    public static final String K_ELAPSED = "elapsed";
    public static final String K_WINDOW = "windowSeconds";
    /**
     * 落锁模式：`"lock"` = 只落锁，`"lockpower"` = 落锁 + 下电（= 用户开了「落锁下电」
     * 且本次真的下发了 CLOSEAIR）。
     */
    public static final String K_LOCK_MODE = "lockMode";
    /** 失败种类，仅 LOCK_FAIL / LOCK_REPORT 携带，取值见下方 `FK_*`。 */
    public static final String K_FAIL_KIND = "failKind";

    public static final String LM_LOCK = "lock";
    public static final String LM_LOCK_POWER = "lockpower";

    /** 锁车失败，且本次没请求下电（只锁模式）。 */
    public static final String FK_LOCK = "lock";
    /** 锁车失败 + 请求了下电但下电也没确认。 */
    public static final String FK_BOTH = "both";
    /** 锁车失败，但下电居然生效了（门没锁上、空调关了导致下电）。文案要如实说。 */
    public static final String FK_LOCK_POWER_OK = "lock_power_ok";
    /** 锁成功，下电未确认（CLOSEAIR 的延迟超出复核窗口）。 */
    public static final String FK_POWER = "power";
    /** 锁成功，但被车速闸门判为"速度未知"⇒ 下电根本没下发（用户开了却以为会下电）。 */
    public static final String FK_POWER_SKIPPED = "power_skipped";

    private IslandEvent() {
    }

    /**
     * 构造事件 Bundle。{@code mode} 与 {@code windowSeconds} 从本进程的 ConfigStore 读
     * （三源各自持有同一份配置：官方 App/tsmclient 走 remote prefs，system_server 走 config.txt），
     * 这样调用点不需要额外传配置，也不新增配置同步通道。
     */
    public static Bundle bundle(String type, long ts, long deadline, String source,
                                long seq, long elapsed) {
        return bundle(type, ts, deadline, source, seq, elapsed, null, null);
    }

    /**
     * 带落锁字段的版本（4.9.0）。后两个参数只对 LOCK_* 事件有意义，其它事件传 null。
     *
     * 【向后兼容】老版本 SystemUI 侧代码只会读它认识的键，多出来的两个键被忽略；
     * 反过来新 SystemUI 收到老蓝牙进程的事件时，{@code lockMode} 缺失按 `"lock"` 兜底，
     * {@code failKind} 缺失按 `"both"` 兜底 —— 都不抛异常。
     */
    public static Bundle bundle(String type, long ts, long deadline, String source,
                                long seq, long elapsed, String lockMode, String failKind) {
        Bundle b = new Bundle();
        b.putString(K_TYPE, type);
        b.putLong(K_TS, ts);
        b.putLong(K_DEADLINE, deadline);
        b.putString(K_SOURCE, source == null ? "" : source);
        b.putString(K_MODE, safeMode());
        b.putLong(K_SEQ, seq);
        b.putLong(K_ELAPSED, elapsed);
        b.putInt(K_WINDOW, safeWindow());
        if (lockMode != null) {
            b.putString(K_LOCK_MODE, lockMode);
        }
        if (failKind != null) {
            b.putString(K_FAIL_KIND, failKind);
        } else if (TYPE_LOCK_REPORT.equals(type)) {
            // 6.1.34：LOCK_REPORT 必须显式写 K_FAIL_KIND —— 成功=空串；不写则接收端缺省按失败读。
            b.putString(K_FAIL_KIND, "");
        }
        return b;
    }

    private static String safeMode() {
        try {
            return ConfigStore.INSTANCE.getMode();
        } catch (Throwable t) {
            return "M1";
        }
    }

    private static int safeWindow() {
        try {
            return ConfigStore.INSTANCE.getWindowSeconds();
        } catch (Throwable t) {
            return 60;
        }
    }
}
