package com.bydhooker.autostart.wake;

import android.content.Context;
import android.os.Bundle;

import com.bydhooker.autostart.core.EventLog;
import com.bydhooker.autostart.core.Whitebox;
import com.bydhooker.autostart.crypto.WatchRequest;
import com.bydhooker.autostart.data.XposedServiceGate;
import com.bydhooker.autostart.model.Credential;
import com.bydhooker.autostart.model.FetchOutcome;
import com.bydhooker.autostart.model.StatusFrame;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 车况取帧的 **adb 采样器**（5.0.10，2026-12-05）。
 *
 * 【为什么要有它】12-05 的结论是「M1 只有 20% 捕获率，因为 60 s 窗口里只有 4 份快照，
 * 3 s 的开门窗口大概率落在两份之间」。下一步要回答的是**观测粒度能不能压到 3 s**，
 * 这需要按 3/5/8/10 s 各跑 60 s 的对照实验 —— 而 `RT_SERIAL_TTL_MS` 是编译期常量，
 * 靠「改常量 → 重打包 → 装机」每档都要来一遍，且做不了连续多档。
 *
 * 【做法】只调 `WatchRequest.pollStatus`（内部仅发 `vehicleRealTimeRequest` +
 * `vehicleRealTimeResult` 两个**只读 GET**），不碰任何车控指令、不改判据、不改 TTL。
 * 节奏与模式由 adb 传入，一次装机即可跑完全部档位：
 *
 * <pre>
 *   adb shell content call --uri content://com.bydhooker.autostart.wake \
 *       --method sample --arg "5000:60:fresh"
 * </pre>
 *
 * plan 格式 `间隔ms:时长s[:fresh|reuse]`：
 *   · `fresh`（默认）每次读之前 `resetRtSession()` —— 每次都换新 serial，等于「请求驱动」；
 *   · `reuse` 不换号，走的正是现网 5.0.8 的 10 s TTL 复用路径（对照组）。
 *   · `stop` 提前收手。
 *
 * 【为什么 maxTries=1】一次 tick 就是**一个样本**。`pollStatus` 的多试是给「取帧成功优先」
 * 的场景用的，用在采样里会把 tick 耗时从 300 ms 拖到 2 s+，节奏就不可控了 —— 而节奏
 * 恰恰是这次实验的自变量。
 *
 * ⚠️ 触发地板仍是 `BridgeContract.RT_TRIGGER_MIN_GAP_MS = 3000`（`resetRtSession` **不**
 * 清 `rtLastTriggerTryAt`）。所以 `fresh` 模式下间隔 < 3 s 时会出现 `fail stage=trigger`，
 * 这是**预期结果**（5.0.7 的 2 s 实验就是这么失败的），不是采样器的 bug。
 *
 * ⚠️ **`sample` 长跑会被系统冻结打断**（2026-12-05 22:28 实测）：模块 App 是后台进程，
 * HyperOS Greezer 会在 ~1 s 内把它冻上（`cmd greezer dump` 的 `Frozen processes` 里有它），
 * 后台线程随之挂起，直到下一次 binder 调用把它 thaw 一下 —— 表现为「只记了第 1 条，
 * 隔几分钟突然补一条 `SAMPLE_DONE`」。所以：
 *   · **长跑要么让模块 App 停在前台**（用户打开设置页即可），
 *   · 要么用**逐次 `fetch` 循环**（每次 `content call` 都会 thaw 一次，实测 8/8 稳定，
 *     代价是间隔只能到 ~3 s，见 docs/62）；
 *   · 不要用 `cmd greezer thpid` 解冻：实测解冻后再调用会拿到
 *     `DeadObjectException: Transaction failed on small parcel`，要 `am force-stop` 才能恢复。
 */
public final class StatusSampler {

    private StatusSampler() {
    }

    /** 当前采样线程；null 表示空闲。 */
    private static volatile Thread sThread;
    private static volatile boolean sStop;
    private static volatile String sPlan = "";

    private static final long MIN_INTERVAL_MS = 1_000L;
    private static final long MAX_INTERVAL_MS = 30_000L;
    private static final long MIN_DURATION_SEC = 5L;
    private static final long MAX_DURATION_SEC = 900L;
    /** 单 tick 预算：够覆盖一次触发 + 一次 result（实测各 200~800 ms），又不至于把节奏拖死。 */
    private static final long TICK_BUDGET_MS = 2_500L;

    // ------------------------------------------------------------------ 单次取帧

    /**
     * 同步取一帧，结果直接放进返回的 Bundle（`content call` 会把 Bundle 打到 stdout）。
     * 用于人工核对「此刻云端到底报什么」，一次一个样本。
     *
     * @param fresh  `true` = 先 `resetRtSession()`，每次都是**新触发的 serial**（默认）；
     *               `false` = 不换号，复用会话里那个 serial 直到 10 s TTL 到期
     *               （**现网生产路径**，`reuse` 模式用）。
     * @param budgetMs 本次最多等多久（`pollStatus` 的 readTimeout）。**这个参数是 5.0.11 加的**：
     *               原先写死 2500 ms，而车端「触发 → 采数 → 加密 → 上传」实测要 3~13 s，
     *               于是 3 s 档的实验里绝大多数样本都是「还没传完就被读成 code=29」——
     *               那是**我们等得不够**，不是车来不及。要判断真实上传延迟，必须能放长等待。
     */
    public static Bundle fetchOnce(Context ctx, boolean fresh, long budgetMs) {
        Bundle out = new Bundle();
        long t0 = System.currentTimeMillis();
        prepare(ctx);
        Credential cred = safeCred();
        if (cred == null) {
            out.putBoolean(NfcChannel.RESULT_OK, false);
            out.putString(NfcChannel.RESULT_TEXT, "凭据未就绪（vault 与 remote prefs 都没有）");
            return out;
        }
        if (fresh) WatchRequest.INSTANCE.resetRtSession();
        FetchOutcome o = WatchRequest.INSTANCE.pollStatus(cred, budgetMs, 1, 800L, true);
        out.putBoolean(NfcChannel.RESULT_OK, o instanceof FetchOutcome.Frame);
        out.putString(NfcChannel.RESULT_TEXT,
                "模式=" + (fresh ? "fresh" : "reuse") + " 预算=" + budgetMs + "ms "
                        + describe(o, System.currentTimeMillis() - t0));
        out.putString("raw", kind(o));
        return out;
    }

    // ------------------------------------------------------------------ 唤醒探针

    /**
     * **休眠车唤醒实验**（5.0.11，2026-12-05）：先记下当前（冻结的）`time`，再主动打一发
     * `remoteAwakeRequest`，然后每秒读一次、看 `time` 什么时候变。
     *
     * 【为什么需要它】用户拍板「不要人在车边做，真实场景就是车在休眠、人走近」。那么
     * 唯一能在**休眠车**上做的因果关系实验就是：**我们的请求能不能把车叫醒并逼它推一份
     * 新快照**。能 ⇒ 观测粒度由我们控制（想 3 s 就 3 s）；不能 ⇒ 粒度完全由车端心跳决定，
     * M1 的 20% 捕获率就再也压不上去。
     *
     * 【语义】只发 `remoteAwakeRequest`（唤醒）+ 只读 `rtResult`。**不发任何车控指令**，
     * 不改 `serial` 会话（不 `resetRtSession`），也不改任何阈值 —— 唤醒本身是现网
     * `StatusPoller` 已经在用的动作，这里只是把它从「被动补打」改成「主动打一发」。
     *
     * @param holdSec 观察窗口（秒）；期间每 1 s 读一次，一旦 `time` 变了立即收工
     * @return 单行摘要：`唤醒=ok 前time=… 新time=… 延迟=…s 观测times=[…]`
     */
    public static Bundle wakeOnce(Context ctx, int holdSec) {
        Bundle out = new Bundle();
        prepare(ctx);
        Credential cred = safeCred();
        if (cred == null) {
            out.putBoolean(NfcChannel.RESULT_OK, false);
            out.putString(NfcChannel.RESULT_TEXT, "凭据未就绪（vault 与 remote prefs 都没有）");
            return out;
        }

        // ① 基线：先读一次，记下唤醒前的 time（休眠车就是那份冻结快照）
        long preTime = 0L;
        FetchOutcome base = WatchRequest.INSTANCE.pollStatus(cred, TICK_BUDGET_MS, 1, 800L, false);
        if (base instanceof FetchOutcome.Frame) preTime = ((FetchOutcome.Frame) base).getFrame().getTimeSec();

        // ② 主动唤醒
        long tWake = System.currentTimeMillis();
        boolean woke = false;
        try {
            woke = WatchRequest.INSTANCE.awake(cred);
        } catch (Throwable t) {
            EventLog.INSTANCE.warn("WAKE_TEST", "唤醒抛异常：" + t.getClass().getSimpleName());
        }
        EventLog.INSTANCE.info("WAKE_TEST", "主动唤醒=" + woke + " 唤醒前 time=" + preTime);

        // ③ 每秒读一次，看 time 什么时候变、变了**几份**（这是「唤醒是否真的换来新快照」的唯一判据）
        //
        // 【为什么不在第一份新 time 就 break（5.0.11 首版这么写，实测发现不够）】单发唤醒到底
        // 换来「一份」还是「一串」，决定了产品上该怎么用：只换一份 ⇒ 必须每 3 s 唤醒一次才能
        // 拿到 3 s 粒度，还得看服务端限流；换一串 ⇒ 一次唤醒就够，粒度由车端心跳决定。
        // 所以整个窗口都要观测完，`延迟` 只记第一份的时间差。
        List<Long> seen = new ArrayList<>();
        if (preTime > 0L) seen.add(preTime);
        long firstNewAt = -1L;
        long newTime = 0L;
        long end = tWake + Math.max(5, Math.min(120, holdSec)) * 1000L;
        String last = "";
        while (System.currentTimeMillis() < end) {
            FetchOutcome o = WatchRequest.INSTANCE.pollStatus(cred, TICK_BUDGET_MS, 1, 800L, false);
            if (o instanceof FetchOutcome.Frame) {
                StatusFrame f = ((FetchOutcome.Frame) o).getFrame();
                long tv = f.getTimeSec();
                if (tv > 0L && !seen.contains(tv)) {
                    seen.add(tv);
                    if (newTime == 0L && tv != preTime) {
                        newTime = tv;
                        firstNewAt = System.currentTimeMillis();
                    }
                    last = describe(o, 0L);
                }
            }
            try {
                Thread.sleep(1_000L);
            } catch (InterruptedException e) {
                break;
            }
        }

        long latencyMs = firstNewAt > 0L ? firstNewAt - tWake : -1L;
        // 步进 = 相邻不同 time 的差值，直接就是「这次唤醒换来的观测粒度」
        StringBuilder gaps = new StringBuilder("[");
        for (int i = 1; i < seen.size(); i++) {
            if (i > 1) gaps.append(',');
            gaps.append(seen.get(i) - seen.get(i - 1));
        }
        gaps.append(']');
        String text = "唤醒=" + (woke ? "ok" : "fail")
                + " 唤醒前time=" + preTime
                + " 新time=" + (newTime == 0L ? "无（窗口内没变）" : String.valueOf(newTime))
                + " 首帧延迟=" + (latencyMs < 0L ? ">=" + holdSec + "s" : (latencyMs / 1000L) + "s")
                + " 窗口内time数=" + seen.size() + " 步进=" + gaps
                + " 观测times=" + seen
                + (last.isEmpty() ? "" : " 末帧[" + last + "]")
                + " 唤醒响应=" + WatchRequest.INSTANCE.getLastAwakeReply();
        EventLog.INSTANCE.info("WAKE_TEST", text);

        out.putBoolean(NfcChannel.RESULT_OK, newTime != 0L);
        out.putString(NfcChannel.RESULT_TEXT, text);
        out.putString("raw", newTime != 0L ? "frame" : (woke ? "woke_no_new" : "wake_failed"));
        return out;
    }

    // ------------------------------------------------------------------ 纯读（不触发）

    /**
     * **纯读一帧**（5.0.17，2026-12-06）：调 `WatchRequest.peek`，只用当前 serial 查结果，
     * 不触发、不换号、不作废串号。
     *
     * 【用途】回答「唤醒之后，不换号能不能读到新帧」。生产取帧路径每次都 `ensureSerial`，
     * 分不清「新帧是唤醒带来的」还是「换号带来的」，这个入口就是那个对照组。
     */
    public static Bundle readOnce(Context ctx, long budgetMs) {
        Bundle out = new Bundle();
        long t0 = System.currentTimeMillis();
        prepare(ctx);
        Credential cred = safeCred();
        if (cred == null) {
            out.putBoolean(NfcChannel.RESULT_OK, false);
            out.putString(NfcChannel.RESULT_TEXT, "凭据未就绪（vault 与 remote prefs 都没有）");
            return out;
        }
        FetchOutcome o = WatchRequest.INSTANCE.peek(cred, budgetMs);
        out.putBoolean(NfcChannel.RESULT_OK, o instanceof FetchOutcome.Frame);
        out.putString(NfcChannel.RESULT_TEXT,
                "模式=peek 预算=" + budgetMs + "ms " + describe(o, System.currentTimeMillis() - t0));
        out.putString("raw", kind(o));
        return out;
    }

    // ------------------------------------------------------------------ 唤醒续命（不阻塞）

    /**
     * **只发一发 `remoteAwakeRequest`，立刻返回**（5.0.16，2026-12-06）。
     *
     * 【为什么需要它】开窗期「补唤醒频率」对照实验（A 不补 / B 每 25 s / C 每 10 s）要求
     * 唤醒动作不侵占读节拍。而 `wakeOnce` 里有个 `Math.max(5, holdSec)` 的观测循环，
     * 一次就吃掉 2~3 个 2 s 读点，三组根本不可比。这里只发不读。
     *
     * 【与 `wakeOnce` 的共同点】都不碰 `serial`、不改 `rtNeedNewSerial`、不发车控指令。
     * 【与它的区别】不读 `rtResult`，因此**不会**因为读到陈旧帧而把 `rtNeedNewSerial` 置位，
     * 也就不会在下一发偷偷换号 —— 这正是对照实验最怕的那种污染。
     */
    public static Bundle nudge(Context ctx) {
        Bundle out = new Bundle();
        prepare(ctx);
        Credential cred = safeCred();
        if (cred == null) {
            out.putBoolean(NfcChannel.RESULT_OK, false);
            out.putString(NfcChannel.RESULT_TEXT, "凭据未就绪（vault 与 remote prefs 都没有）");
            return out;
        }
        long t0 = System.currentTimeMillis();
        boolean ok = false;
        try {
            ok = WatchRequest.INSTANCE.awake(cred);
        } catch (Throwable t) {
            EventLog.INSTANCE.warn("NUDGE", "唤醒抛异常：" + t.getClass().getSimpleName());
        }
        String text = "nudge=" + (ok ? "ok" : "fail")
                + " 耗时=" + (System.currentTimeMillis() - t0) + "ms"
                + " 响应=" + WatchRequest.INSTANCE.getLastAwakeReply();
        EventLog.INSTANCE.info("NUDGE", text);
        out.putBoolean(NfcChannel.RESULT_OK, ok);
        out.putString(NfcChannel.RESULT_TEXT, text);
        out.putString("raw", ok ? "ok" : "fail");
        return out;
    }

    // ------------------------------------------------------------------ 报文形态对照

    /**
     * **唤醒报文形态对照**（5.0.13）：同一时刻先发 A（`commandType` 全家，现网形态），
     * 1.5 s 后发 B（`{vin}` 单字段，`getStatusNow` 同款）。两次只差报文形态，环境变量相同。
     *
     * 判读：
     * - A=226 且 B=非 226 ⇒ 报文写错了（226 是参数异常），改 `awake()` 即可；
     * - A/B 同为 226 ⇒ 与报文无关，是服务端限流或车叫不醒，只能在频次上做文章。
     */
    public static Bundle awakeShape(Context ctx) {
        return awakeShape(ctx, "A,B,C");
    }

    /**
     * @param shapes 逗号分隔的形态代号：
     *   A = `commandType` 全家（现网 `awake()` 用的、带 appChannel）
     *   B = `vin` 单字段 + **不带** appChannel（首测形状，实测 9003）
     *   C = `vin` 单字段 + **带** appChannel（第三方 SDK `loginBody` 的真实形状）
     */
    public static Bundle awakeShape(Context ctx, String shapes) {
        Bundle out = new Bundle();
        prepare(ctx);
        Credential cred = safeCred();
        if (cred == null) {
            out.putBoolean(NfcChannel.RESULT_OK, false);
            out.putString(NfcChannel.RESULT_TEXT, "凭据未就绪");
            return out;
        }
        StringBuilder sb = new StringBuilder();
        String plan = shapes == null || shapes.trim().isEmpty() ? "A,B,C" : shapes.trim().toUpperCase();
        boolean first = true;
        for (String s : plan.split(",")) {
            String code = s.trim();
            if (code.isEmpty()) continue;
            boolean vinOnly;
            boolean appChannel;
            if ("A".equals(code)) {
                vinOnly = false;
                appChannel = true;
            } else if ("B".equals(code)) {
                vinOnly = true;
                appChannel = false;
            } else if ("C".equals(code)) {
                vinOnly = true;
                appChannel = true;
            } else {
                continue;
            }
            if (!first) {
                sb.append("  ||  ");
                try {
                    Thread.sleep(1_500L);
                } catch (InterruptedException ignored) {
                }
            }
            first = false;
            String label = code;
            String r;
            try {
                r = WatchRequest.INSTANCE.awakeProbe(cred, vinOnly, appChannel);
            } catch (Throwable t) {
                r = "fail:" + t.getClass().getSimpleName();
            }
            sb.append(label).append('(').append(vinOnly ? "vin" : "cmdType")
                    .append(appChannel ? "+appChannel" : "-appChannel").append(")=").append(r);
        }
        String text = sb.toString();
        EventLog.INSTANCE.info("AWAKE_SHAPE", text);
        out.putBoolean(NfcChannel.RESULT_OK, true);
        out.putString(NfcChannel.RESULT_TEXT, text);
        return out;
    }

    // ------------------------------------------------------------------ 连续采样

    /**
     * 启动采样（**立即返回**，不在 binder 线程里跑）。
     *
     * @return 一行人类可读的状态；`ERR` 开头表示参数不合法或已在运行。
     */
    public static String start(Context ctx, String plan) {
        String p = plan == null ? "" : plan.trim();
        if ("stop".equalsIgnoreCase(p)) {
            boolean was = stop();
            return was ? "stopped（已请求停止）" : "idle（本来就没在跑）";
        }
        if (sThread != null && sThread.isAlive()) {
            return "ERR 已在运行：plan=" + sPlan + "（先 --arg stop）";
        }

        long intervalMs;
        long durationSec;
        boolean fresh;
        String[] parts = p.split(":");
        if (parts.length < 2 || parts.length > 3) {
            return "ERR plan 格式应为 间隔ms:时长s[:fresh|reuse]，如 5000:60:fresh";
        }
        try {
            intervalMs = Long.parseLong(parts[0].trim());
            durationSec = Long.parseLong(parts[1].trim());
        } catch (NumberFormatException e) {
            return "ERR 间隔/时长必须是整数：" + p;
        }
        String mode = parts.length == 3 ? parts[2].trim().toLowerCase() : "fresh";
        if (!"fresh".equals(mode) && !"reuse".equals(mode)) {
            return "ERR 模式只能是 fresh 或 reuse：" + mode;
        }
        fresh = "fresh".equals(mode);
        if (intervalMs < MIN_INTERVAL_MS || intervalMs > MAX_INTERVAL_MS) {
            return "ERR 间隔须在 " + MIN_INTERVAL_MS + "~" + MAX_INTERVAL_MS + " ms";
        }
        if (durationSec < MIN_DURATION_SEC || durationSec > MAX_DURATION_SEC) {
            return "ERR 时长须在 " + MIN_DURATION_SEC + "~" + MAX_DURATION_SEC + " s";
        }

        Context app = ctx.getApplicationContext();
        final Context fctx = app != null ? app : ctx;
        final long fi = intervalMs;
        final long fd = durationSec;
        final boolean ff = fresh;
        sPlan = intervalMs + ":" + durationSec + ":" + mode;
        sStop = false;

        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                loop(fctx, fi, fd, ff);
            }
        }, "bydhk-sampler");
        t.setDaemon(true);
        sThread = t;
        t.start();

        String tip = (ff && intervalMs < 3000L)
                ? "（注意：fresh 模式下触发地板 3 s，小于它会出现 fail stage=trigger，属预期）"
                : "";
        return "started plan=" + sPlan + " pid=" + android.os.Process.myPid() + tip;
    }

    /** @return 之前是否真的在跑。 */
    public static boolean stop() {
        sStop = true;
        Thread t = sThread;
        if (t != null) t.interrupt();
        return t != null && t.isAlive();
    }

    public static boolean isRunning() {
        Thread t = sThread;
        return t != null && t.isAlive();
    }

    private static void loop(Context ctx, long intervalMs, long durationSec, boolean fresh) {
        long t0 = System.currentTimeMillis();
        long end = t0 + durationSec * 1000L;
        EventLog.INSTANCE.info("SAMPLE_START", "间隔=" + intervalMs + "ms 时长=" + durationSec
                + "s 模式=" + (fresh ? "fresh(每tick新号)" : "reuse(不换号，同现网TTL)")
                + " 触发地板=" + com.bydhooker.autostart.bridge.BridgeContract.RT_TRIGGER_MIN_GAP_MS + "ms");

        prepare(ctx);

        int n = 0;
        int frames = 0;
        int nodata = 0;
        int rejected = 0;
        int failed = 0;
        int doorOpen = 0;
        long tickMax = 0L;
        Set<Long> times = new LinkedHashSet<>();

        while (!sStop && System.currentTimeMillis() < end) {
            long tickStart = System.currentTimeMillis();
            n++;

            Credential cred = safeCred();
            if (cred == null) {
                EventLog.INSTANCE.warn("SAMPLE", "#" + n + " 凭据未就绪，采样中止");
                break;
            }
            if (fresh) WatchRequest.INSTANCE.resetRtSession();
            FetchOutcome o = WatchRequest.INSTANCE.pollStatus(cred, TICK_BUDGET_MS, 1, 800L, true);
            long tickMs = System.currentTimeMillis() - tickStart;
            if (tickMs > tickMax) tickMax = tickMs;

            if (o instanceof FetchOutcome.Frame) {
                frames++;
                StatusFrame f = ((FetchOutcome.Frame) o).getFrame();
                if (f.getTimeSec() > 0L) times.add(f.getTimeSec());
                if (f.getLeftFrontDoor() != null && f.getLeftFrontDoor() == 1) doorOpen++;
            } else if (o instanceof FetchOutcome.NoData) {
                nodata++;
            } else if (o instanceof FetchOutcome.Rejected) {
                rejected++;
            } else {
                failed++;
            }

            EventLog.INSTANCE.info("SAMPLE", "#" + n + " dt=+" + (tickStart - t0) + "ms tick=" + tickMs
                    + "ms 模式=" + (fresh ? "fresh" : "reuse") + " " + describe(o, tickMs));

            long wait = intervalMs - (System.currentTimeMillis() - tickStart);
            if (wait > 0L) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }

        EventLog.INSTANCE.info("SAMPLE_DONE", "计划=" + intervalMs + "ms×" + durationSec + "s"
                + " 模式=" + (fresh ? "fresh" : "reuse")
                + " 次数=" + n + " 帧=" + frames + " 空=" + nodata
                + " 拒=" + rejected + " 失败=" + failed
                + " 不同time=" + times.size() + " 步进=" + steps(times)
                + " 门=1次数=" + doorOpen + " 单tick最长=" + tickMax + "ms"
                + " 帧时间=" + times);
        sStop = true;
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 进程冷启动时的装配。`BydApp.onCreate` 已经做了 `EventLog` / `CredentialVault` /
     * `XposedServiceGate.register`，**但没有 `Whitebox`** —— 那一步只在
     * `SettingsActivity.onCreate` 里（L128）。Provider 拉起的进程没有 Activity，
     * 不补这一步 `rtRequest` 会因 so 未加载直接失败（`WHITEBOX_FAIL`）。
     */
    private static void prepare(Context ctx) {
        try {
            EventLog.INSTANCE.ensureInit(ctx.getFilesDir());
        } catch (Throwable ignored) {
        }
        try {
            Whitebox.INSTANCE.ensureLoaded(ctx.getPackageCodePath(), ctx.getFilesDir().getParent());
        } catch (Throwable ignored) {
        }
        try {
            XposedServiceGate.INSTANCE.register();
        } catch (Throwable ignored) {
        }
        try {
            // Provider 拉起的进程没有 Activity，绑定是异步的；不 waiting 会读到 null 凭据
            XposedServiceGate.INSTANCE.awaitPrefs(5_000L);
        } catch (Throwable ignored) {
        }
    }

    private static Credential safeCred() {
        try {
            return XposedServiceGate.INSTANCE.readCredential();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 一条样本的可读摘要（与 `StatusPoller` 的 `STATUS` 行同口径，便于对读）。 */
    private static String describe(FetchOutcome o, long costMs) {
        if (o == null) return "结果=null";
        if (o instanceof FetchOutcome.Frame) {
            StatusFrame f = ((FetchOutcome.Frame) o).getFrame();
            long age = f.getTimeSec() > 0L ? (System.currentTimeMillis() / 1000L - f.getTimeSec()) : -1L;
            return "结果=frame time=" + f.getTimeSec() + " age=" + age + "s"
                    + " 门=" + nz(f.getLeftFrontDoor()) + " 锁=" + nz(f.getDoorLockFL())
                    + " 电=" + nz(f.getPowerGear()) + " 速=" + (f.getSpeedKmh() == null ? "null" : f.getSpeedKmh())
                    + " 连接=" + nz(f.getConnectState()) + " 耗时=" + costMs + "ms";
        }
        if (o instanceof FetchOutcome.NoData) {
            FetchOutcome.NoData d = (FetchOutcome.NoData) o;
            return "结果=nodata code=" + d.getCode() + " msg=" + d.getMessage()
                    + " sessionAge=" + d.getSessionAgeMs() + "ms 耗时=" + costMs + "ms";
        }
        if (o instanceof FetchOutcome.Rejected) {
            return "结果=rejected code=" + ((FetchOutcome.Rejected) o).getCode() + " 耗时=" + costMs + "ms";
        }
        return "结果=fail stage=" + ((FetchOutcome.Failed) o).getStage() + " 耗时=" + costMs + "ms";
    }

    private static String kind(FetchOutcome o) {
        if (o instanceof FetchOutcome.Frame) return "frame";
        if (o instanceof FetchOutcome.NoData) return "nodata";
        if (o instanceof FetchOutcome.Rejected) return "rejected";
        return "failed";
    }

    private static String nz(Integer v) {
        return v == null ? "null" : String.valueOf(v);
    }

    /** 不同 `time` 的步进（秒），形如 `5,5,12` —— 直接就是「观测粒度」的答案。 */
    private static String steps(Set<Long> times) {
        if (times.size() < 2) return "[]";
        List<Long> list = new ArrayList<>(times);
        StringBuilder sb = new StringBuilder("[");
        for (int i = 1; i < list.size(); i++) {
            if (i > 1) sb.append(',');
            sb.append(list.get(i) - list.get(i - 1));
        }
        return sb.append(']').toString();
    }
}
