package com.bydhooker.autostart.wake;

import android.net.Uri;

/**
 * 模块 App 与小米智能卡（tsmclient）之间**仅存的**跨进程通道常量。
 *
 * 【架构 C 第三期清理后】这个 Provider 只干两件事：
 *   ① `KIND_HOOK`  —— 把 tsmclient 侧 Hook 的 L1/L2/L3 三态送进模块私有 SP
 *   ② `KIND_CARDS` —— 把 tsmclient 侧采集到的车钥匙卡列表送进模块私有 SP
 *
 * 【5.0.10 追加】另有 `METHOD_SAMPLE` / `METHOD_FETCH` 两个**只读** method，供 adb 做
 * 车况采样实验（见 {@link StatusSampler}）；它们不下发任何车控指令，与上面两条 UI 数据链无关。
 * 两者都是**设置页 UI 的数据源**（①-N 卡是否显示、NFC 触发卡选择弹窗），
 * 与车控执行**完全无关** —— 架构 C 下三条触发链都在各自进程就地执行，
 * 不再有任何「刷卡 / 解锁 / 三击」事件经过这里。
 *
 * 【为什么还用 Provider 而不是广播】
 * HyperOS 的 Greezer 冻结后台应用后广播会被直接丢弃（`BroadcastQueue: Greezer Denial`），
 * 而 `ContentResolver.call()` 在冻结 / force-stop 两种状态都能穿透并冷启动接收方。
 * 这条结论对 UI 数据同样成立，故保留。
 *
 * 【已删除】`METHOD_WINDOW`（保活守护）、`METHOD_LAST_EVENT`（NfcEventSink 补读）、
 * `METHOD_SET_EXEC`（exec.location 双轨）、`METHOD_APP_UNLOCK` / `METHOD_MODULE_WAKE`
 * （跨进程唤醒执行层）、`METHOD_PING`、`KIND_SWIPE` / `KIND_PREWARM`（刷卡转发与预热）、
 * `MAX_EVENT_AGE_MS`（新鲜度校验，随事件转发一起失效）。
 */
public final class NfcChannel {

    public static final String AUTHORITY = "com.bydhooker.autostart.wake";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY);

    /** UI 数据 method：承载 `EXTRA_KIND` 分流。 */
    public static final String METHOD_NFC = "nfc";

    /**
     * 5.0.10（2026-12-05）新增：**取车况的 adb 入口**，只为实验服务，与车控无关。
     *
     * `sample` 按 `arg` 里的计划后台连续取帧（如 `"5000:60:fresh"`），每 tick 写一行
     * `SAMPLE` 到模块 events.log；`fetch` 同步取一帧并把字段放进返回 Bundle。
     * 两者都只发 `vehicleRealTimeRequest` / `vehicleRealTimeResult` 两个**只读 GET**。
     *
     * 动机：`RT_SERIAL_TTL_MS` 是编译期常量，靠「改常量 → 重打包 → 装机」测不了
     * 3/5/8/10 s 四档；有了这个入口，一次装机后全程 adb 控制节奏。
     * 实现见 {@link StatusSampler}。
     */
    public static final String METHOD_SAMPLE = "sample";

    /** 同步取一帧（结果在 `RESULT_TEXT` 里）。 */
    public static final String METHOD_FETCH = "fetch";

    /**
     * 唤醒探针：主动打一发 `remoteAwakeRequest`，再看休眠车的 `time` 多久变
     * （`--arg 秒数`，默认 20）。用来回答「我们的请求能不能把车叫醒」。
     */
    public static final String METHOD_WAKE = "wake";

    /**
     * 唤醒**报文形态对照**（5.0.13）：同一时刻连发两种形态——
     * A = `commandType` 全家（现网 `awake()` 用的），B = `{vin}` 单字段（`getStatusNow` 同款）。
     * 用来分清 `code=226` 是「服务端限流」还是「我们把报文写错了」。
     */
    public static final String METHOD_AWAKE_SHAPE = "awakeshape";

    /**
     * **车控命令**（5.0.15，2026-12-05）：`--arg unlock|lock|start|closeair`。
     *
     * ⚠️ 与前四个 method **性质完全不同** —— 这是**唯一会真的动车的**入口。
     * 因此 {@link CmdProbe#callerAllowed()} 里做了 uid 白名单（仅 root 0 / shell 2000），
     * 普通应用即便知道 authority 也调不动。除此之外语义与生产路径完全一致
     * （`CommandSender` 同一套报文、只看受理、不重试）。
     *
     * 存在理由：24 h 内的实车实验需要「先唤醒 → 轮询 → 中途下发解锁 → 继续轮询」的
     * 时序控制，而这条路不可能靠「人手去点官方 App」把时序卡准。
     */
    public static final String METHOD_CMD = "cmd";

    /**
     * **只发一发唤醒，立刻返回**（5.0.16，2026-12-06）：不读、不观测、不换号。
     *
     * 与 `wake` 的区别是**不阻塞** —— `wake` 内部至少要跑 5 s 观测循环
     * （`wakeOnce` 的 `Math.max(5, ...)`），在 2 s 节拍的对照实验里会吃掉好几个读点。
     * 这个入口只调一次 `WatchRequest.awake`，实测 100~400 ms 返回。
     *
     * 语义等同生产里 M1 开窗期的「续命」动作，因此它也**不是**纯只读接口：
     * 会让车醒着（耗电、可能被限流），但**绝不下发任何车控指令**。
     */
    public static final String METHOD_NUDGE = "nudge";

    /**
     * **纯读**（5.0.17，2026-12-06）：只用当前 serial 查结果，不触发、不换号、不作废串号。
     * `--arg` 是等待预算 ms（默认 2500）。用于「唤醒后不换号能读到什么」的对照组。
     */
    public static final String METHOD_READ = "read";

    public static final String RESULT_OK = "ok";
    /** 采样器/单次取帧的人类可读结果（`content call` 会把它打到 stdout）。 */
    public static final String RESULT_TEXT = "text";
    /** `sample` 的计划串，也可走 `call()` 的 `arg` 参数。 */
    public static final String EXTRA_PLAN = "plan";
    public static final String EXTRA_KIND = "kind";

    public static final String KIND_HOOK = "hook";
    public static final String KIND_CARDS = "cards";

    public static final String EXTRA_L1 = "l1";
    public static final String EXTRA_L2 = "l2";
    public static final String EXTRA_L3 = "l3";
    public static final String EXTRA_CARDS = "cards";

    private NfcChannel() {
    }
}
