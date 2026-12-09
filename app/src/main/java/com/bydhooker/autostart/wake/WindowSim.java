package com.bydhooker.autostart.wake;

import android.content.Context;

import com.bydhooker.autostart.bridge.BridgeContract;
import com.bydhooker.autostart.core.EventLog;
import com.bydhooker.autostart.core.WakeGate;
import com.bydhooker.autostart.core.Whitebox;
import com.bydhooker.autostart.crypto.WatchRequest;
import com.bydhooker.autostart.data.XposedServiceGate;
import com.bydhooker.autostart.model.Credential;
import com.bydhooker.autostart.model.FetchOutcome;
import com.bydhooker.autostart.model.StatusFrame;

/**
 * **只读的「开窗 60 s」模拟器**（2026-12-08，5.1.7；验证 5.1.6 的周期制）。
 *
 * 【为什么要单独做一个】真实的窗口只能由解锁事件开出来，而设备侧现成的触发入口
 * （`triple_click` / 官方 App 解锁）都会**真的向车辆下发解锁**，为了量一次时序去动车不划算。
 * 这里按 {@code StatusPoller.tick()} 的周期规则**原样跑一遍**，但：
 *
 *   · 不调用 `Gate`、不调用 `CommandSender` ⇒ **绝不发任何车控指令**（不发解锁、不上电）；
 *   · 只走 `WatchRequest`（换号 / 唤醒 / 取帧）—— 这三条都是只读或"请车端上报"，
 *     与窗口里做的事完全一样。
 *
 * 【与 StatusPoller 的一致性】周期参数直接从 [BridgeContract] 读同一组常量
 * （`POLL_CYCLE_MAX_MS` / `POLL_CYCLE_MIN_MS`），判定「有效车况」也沿用同一口径
 * （`time>0` 且门值、锁值都非 null）。改那边常量这边自动跟着变，不会各自漂移。
 *
 * 【只允许 root / shell 调用】见 {@link CmdProbe#callerAllowed()}，避免任意应用拉我们
 * 连发云端请求。
 */
public final class WindowSim {

    /** 取帧轮询间隔（对应 `ConfigStore.pollIntervalMs` 默认值；模拟器不读配置，固定 1 s）。 */
    private static final long TICK_INTERVAL_MS = 1_000L;

    /** 单帧预算上限（同 `StatusPoller` 的 `min(剩余, 12 s)`）。 */
    private static final long FRAME_BUDGET_MS = 12_000L;

    private static volatile Thread sThread;
    private static volatile boolean sStop;

    private WindowSim() {
    }

    public static boolean running() {
        Thread t = sThread;
        return t != null && t.isAlive();
    }

    /**
     * 启动一次模拟（后台线程，立即返回）。
     *
     * @param arg 时长毫秒，缺省 60 000；上限 300 000
     */
    public static String start(Context ctx, String arg) {
        if (running()) return "ERR 已在运行（先 --arg stop）";
        long dur = 60_000L;
        String a = arg == null ? "" : arg.trim();
        if (!a.isEmpty()) {
            if ("stop".equalsIgnoreCase(a)) return stop();
            try {
                dur = Long.parseLong(a);
            } catch (NumberFormatException e) {
                return "ERR 参数应为毫秒数，如 60000";
            }
        }
        if (dur < 5_000L) dur = 5_000L;
        if (dur > 300_000L) dur = 300_000L;

        sStop = false;
        final long durationMs = dur;
        final Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    loop(app, durationMs);
                } catch (Throwable e) {
                    log("SIM_ABORT", "异常 " + e.getClass().getSimpleName() + " " + e.getMessage());
                } finally {
                    sStop = true;
                }
            }
        }, "bydhk-window-sim");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        sThread = t;
        t.start();
        return "started " + (durationMs / 1000) + "s pid=" + android.os.Process.myPid()
                + "（只读：不发任何车控指令）";
    }

    public static String stop() {
        sStop = true;
        Thread t = sThread;
        if (t != null) t.interrupt();
        return "stopping";
    }

    // ------------------------------------------------------------------ 主循环

    private static void loop(Context ctx, long durationMs) {
        long t0 = System.currentTimeMillis();
        long end = t0 + durationMs;
        prepare(ctx);
        Credential cred = cred();
        if (cred == null) {
            log("SIM_ABORT", "凭据未就绪（先在模块 App 里保存一次凭据）");
            return;
        }

        int cycles = 0;
        int wakes = 0;
        int reads = 0;
        int usableN = 0;
        long cycleStartAt = 0L;
        long sumCycleMs = 0L;
        long maxCycleMs = 0L;
        int readsThisCycle = 0;

        // 先把设置页的最新值灌进本进程的 ConfigStore，否则模拟器会用绑定瞬间的旧配置
        // （模块 App 进程没有注册 remote prefs 变更监听，见 XposedServiceGate.refreshConfigStore）
        com.bydhooker.autostart.data.XposedServiceGate.INSTANCE.refreshConfigStore();

        log("SIM_START", "模拟开窗 " + durationMs + "ms｜规则：一轮 = 换号 + 唤醒 → 只读不催 → "
                + "有效帧（不早于本窗）或 " + BridgeContract.POLL_CYCLE_MAX_MS + "ms｜轮间地板 "
                + com.bydhooker.autostart.bridge.ConfigStore.INSTANCE.getPollCycleMinMs() + "ms"
                + "（设置页「轮询间隔」）｜读间隔 " + TICK_INTERVAL_MS + "ms"
                + "（只读，不发车控）");

        while (!sStop && System.currentTimeMillis() < end) {
            long tickStart = System.currentTimeMillis();

            // ---- 是否开新一轮（与 StatusPoller.tick 同一条判定） ----
            boolean needNew = cycleStartAt <= 0L ||
                    (tickStart - cycleStartAt >= BridgeContract.POLL_CYCLE_MAX_MS);
            // ★ 5.1.11 / F3：地板从「上一次成功触发」算，不从本轮起点算（同 StatusPoller）
            long lastTriggerAt = WatchRequest.INSTANCE.lastTriggerAtMs();
            long sinceLastStart = lastTriggerAt <= 0L ? Long.MAX_VALUE : tickStart - lastTriggerAt;
            // 门槛取运行时配置（= 设置页「轮询间隔」滑块 3/4/5 s），与 StatusPoller 同源
            boolean roundStartedNow = false;
            if (needNew
                    && sinceLastStart
                    >= com.bydhooker.autostart.bridge.ConfigStore.INSTANCE.getPollCycleMinMs()) {
                // 换号在唤醒之前：新号必须绑「唤醒之后」的采样（docs/87）
                WatchRequest.INSTANCE.resetRtSession();
                cycleStartAt = tickStart;
                readsThisCycle = 0;
                cycles++;
                roundStartedNow = true;
                boolean woke = WakeGate.INSTANCE.awake(
                        cred, "SIM 第 " + cycles + " 轮（换新号后）", true);
                if (woke) wakes++;
                log("SIM_CYCLE", "第 " + cycles + " 轮开始 dt=+" + (tickStart - t0) + "ms｜已换号 + "
                        + (woke ? "已唤醒" : "唤醒未发出"));
            }

            // ---- 取帧（每 tick 一次，不唤醒；F2：只有开轮那次允许换号） ----
            long remain = end - System.currentTimeMillis();
            if (remain < 700L) break;
            long budget = Math.min(remain, FRAME_BUDGET_MS);
            FetchOutcome o = WatchRequest.INSTANCE.pollStatus(
                    cred, budget, 2, 800L, false, roundStartedNow);
            long cost = System.currentTimeMillis() - tickStart;
            reads++;
            readsThisCycle++;

            if (o instanceof FetchOutcome.Frame) {
                StatusFrame f = ((FetchOutcome.Frame) o).getFrame();
                long age = f.getTimeSec() > 0L
                        ? (System.currentTimeMillis() / 1000L - f.getTimeSec()) : -1L;
                // 与生产侧 isUsableFrame 同口径（5.1.11 / F1）：字段齐全 **且不早于本窗**
                long floorSec = t0 / 1000L - BridgeContract.ROUND_FRAME_SKEW_SEC;
                boolean fieldsOk = f.getTimeSec() > 0L
                        && f.getLeftFrontDoor() != null && f.getDoorLockFL() != null;
                boolean inWindow = f.getTimeSec() >= floorSec;
                boolean ok = fieldsOk && inWindow;
                log("SIM_READ", "第 " + cycles + " 轮 读#" + readsThisCycle
                        + " dt=+" + (tickStart - t0) + "ms tick=" + cost + "ms"
                        + " time=" + f.getTimeSec() + " age=" + age + "s"
                        + " 门=" + nz(f.getLeftFrontDoor()) + " 锁=" + nz(f.getDoorLockFL())
                        + " 电=" + nz(f.getPowerGear())
                        + (ok ? " ⇒ 有效"
                            : (fieldsOk ? " ⇒ 无效（早于本窗）" : " ⇒ 无效（空壳）")));
                if (ok && cycleStartAt > 0L) {
                    long len = System.currentTimeMillis() - cycleStartAt;
                    sumCycleMs += len;
                    if (len > maxCycleMs) maxCycleMs = len;
                    cycleStartAt = 0L;
                    usableN++;
                    log("SIM_END", "第 " + cycles + " 轮结束 用时=" + len + "ms"
                            + "（本轮读了 " + readsThisCycle + " 次）");
                }
            } else {
                log("SIM_READ", "第 " + cycles + " 轮 读#" + readsThisCycle
                        + " dt=+" + (tickStart - t0) + "ms tick=" + cost + "ms " + describe(o));
            }

            long wait = TICK_INTERVAL_MS - (System.currentTimeMillis() - tickStart);
            if (wait > 0L) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }

        log("SIM_DONE", "共 " + cycles + " 轮｜唤醒 " + wakes + " 发｜读 " + reads + " 次｜有效帧 "
                + usableN + " 个｜平均轮长 " + (usableN > 0 ? (sumCycleMs / usableN) : 0L) + "ms｜最长轮 "
                + maxCycleMs + "ms｜窗口 " + (durationMs / 1000) + "s");
    }

    // ------------------------------------------------------------------ 工具

    private static void prepare(Context ctx) {
        try {
            EventLog.INSTANCE.ensureInit(ctx.getFilesDir());
        } catch (Throwable ignored) {
        }
        try {
            Whitebox.INSTANCE.ensureLoaded(
                    ctx.getPackageCodePath(), ctx.getFilesDir().getParent());
        } catch (Throwable ignored) {
        }
        try {
            XposedServiceGate.INSTANCE.register();
        } catch (Throwable ignored) {
        }
        try {
            XposedServiceGate.INSTANCE.awaitPrefs(5_000L);
        } catch (Throwable ignored) {
        }
    }

    private static Credential cred() {
        try {
            return XposedServiceGate.INSTANCE.readCredential();
        } catch (Throwable t) {
            return null;
        }
    }

    private static String describe(FetchOutcome o) {
        if (o == null) return "结果=null";
        if (o instanceof FetchOutcome.NoData) {
            return "结果=空 code=" + ((FetchOutcome.NoData) o).getCode();
        }
        if (o instanceof FetchOutcome.Rejected) {
            return "结果=被拒 code=" + ((FetchOutcome.Rejected) o).getCode();
        }
        if (o instanceof FetchOutcome.Failed) {
            return "结果=失败 stage=" + ((FetchOutcome.Failed) o).getStage();
        }
        return String.valueOf(o);
    }

    private static String nz(Integer v) {
        return v == null ? "null" : String.valueOf(v);
    }

    private static void log(String tag, String msg) {
        try {
            EventLog.INSTANCE.info(tag, msg);
        } catch (Throwable ignored) {
        }
    }
}
