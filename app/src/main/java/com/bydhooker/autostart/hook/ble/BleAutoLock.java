package com.bydhooker.autostart.hook.ble;

import com.bydhooker.autostart.bridge.BridgeContract;
import com.bydhooker.autostart.bridge.ConfigStore;
import com.bydhooker.autostart.core.BleHitDetector;
import com.bydhooker.autostart.core.EventLog;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 离车落锁的触发判定（`docs/50`）。
 *
 * 【两条判据，与应用层的分工】
 *  ① **状态机复位**：跌破 exit（4.7.2 起单帧即算，`BLE_DISARM`）或断帧 > 30 s（`BLE_GAP_RESET`）
 *     ⇒ `BleScanHook` 立刻调 [onLeftConfirmed]，**不等计时器**。这是"人正在走远"的直接证据。
 *  ② **断帧 18 s**：一帧都收不到时没有任何回调可用，只能靠一个**一次性延迟任务**。
 *     每收到一帧就把它往后推；推不动 ⇒ 到点落锁。
 *
 * 【为什么必须 ②】"人走了"的典型形态就是"收不到帧"，而收不到帧 = 没有事件 = 没人调用我们。
 * 只用 ① 的话，"解锁后立刻走开、走远到收不到帧"这一整类场景永远不会落锁。
 * 这个任务**不是常驻轮询**：它只在"已解锁且还在收帧"的窗口里存在，一帧一推；
 * 会话结束（落锁/复位/关开关）就被取消，线程回到空转等待。
 *
 * 【为什么门槛是 18 s（4.7.4）】取值一路改过：16 s（4.3.0）→ 20 s（4.3.1）→ 15 s（4.7.3）→ **18 s**。
 * 20 s 的依据是早通勤实测最大间隔 12 s；但 12-01 晚通勤（430 个间隔）出现了 **18 s**，
 * 15 s 只剩 0~2 s 余量、已贴边，故回调到 18 s（= 实测上限，比 20 s 快 2 s）。
 * 注意 `BLE_FRAME` 日志有 5 s 限流，日志间隔对应的真实间隔在 [gap-5s, gap]。
 * 若实测出现误锁，回退到 18~20 s，别再往下调。
 * 与状态机的 30 s `GAP_RESET_MS` 故意不同：状态机误复位会误解锁（必须保守），
 * 落锁误触发只是多锁一次（可再解），可以激进。
 *
 * 【只锁我们开过会话的车】所有入口都要求"本次会话由 BLE 命中开启"：
 *   · [onUnlocked] 只在 `BleScanHook` 的 `hit` 分支调用；
 *   · [onUnlockWithheld] 只在命中后被「解锁校验车况」挡下时调用（会话照开，只是没解锁）；
 *   · [onLeftConfirmed] 只在状态机 `reset` 时调用，而 reset 只能从 TRIGGERED 出去。
 * 用户自己开的车、自己按钥匙锁的车（我们没命中过），一次都不会碰。
 *
 * 【不重试】[sAttempted] 保证一个会话最多落锁一次：下发失败也不重来，
 * 否则网络不好时会变成每 18 s 发一条的循环。
 */
public final class BleAutoLock {

    /** 一次性延迟任务（唯一线程，daemon，无任务时空转）。 */
    private static final ScheduledExecutorService TIMER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "BYDHK-BLE-LOCK");
                t.setDaemon(true);
                return t;
            });

    private static volatile ScheduledFuture<?> sPending;

    /** 本会话是否已经发起过落锁（成功失败都算，防止失败后每 18 s 重试一次）。 */
    private static final AtomicBoolean sAttempted = new AtomicBoolean(false);

    /**
     * **本会话起点**（0 = 本进程当前没有活会话）。4.9.4 新增，2026-12-07 扩语义。
     *
     * 【原语义】最近一次**真正投递成功**的解锁时刻。
     * 【现语义（2026-12-07 用户拍板）】最近一次 **BLE 命中并投递成交**的时刻 ——
     * 包括"命中但被「解锁校验车况」挡下、根本没解锁"那种（见 [onUnlockWithheld]）。
     * 于是这个字段同时承担两件事，改名会牵动 docs/50·54，故保留原名：
     *   ① `fire()` 的"只锁本模块会话"闸门（值 0 = 不是我们的会话，绝不落锁）；
     *   ② 解锁后抑制窗口的起点（[suppressRemainMs]）。
     *
     * 【为什么 pg 拦下也要留会话】否则"车停着上电、人靠近被拦"一次，本会话就永久
     * 失去落锁能力，人真走了车会通电过夜。上电到底该不该锁，交给落锁那一刻的
     * pg 门禁（`BleLocalExec` ⓪b）判断，而不是在解锁这一步提前放弃整趟会话。
     *
     * 【用途：解锁后抑制落锁（docs/54）】2026-12-02 07:19 实车事故：解锁后 **3 s**，
     * 一帧 -91 就触发单帧 exit → 落锁 → CLOSEAIR → 整车下电。紧接着 07:20:03~08 连续
     * 5 条 `BLE_SUPPRESS`（rssi -76/-74/-71/-62/-64）证明人一直站在车边。
     *
     * 判定"人已离开"靠信号，而人刚从车边走过来的那段时间信号必然还在剧烈变化 ——
     * 这段时间里任何"离开"证据都不可信。所以：**解锁（或命中被挡）后一个完整窗口期内，不落锁。**
     *
     * 窗口长度直接取"开门上电的窗口期"（`ConfigStore.windowSeconds`，默认 60 s），
     * **与是否打开「BLE解锁自动上电」无关** —— 这是时间上的"人正在路上"，不是上电功能的一部分。
     */
    private static volatile long sUnlockedAtMs = 0L;

    private BleAutoLock() {
    }

    /**
     * **解锁成功那一刻**调用：开一个新会话，清掉"已尝试"标记并起 18 s 计时。
     *
     * 必须在这里起计时而不是"等下一帧"：解锁后立刻走开、走远到收不到帧，
     * 就再也不会有帧来触发计时了。
     *
     * ⚠️ 4.9.4 起调用方（`BleScanHook`）**只在解锁请求真正投递成功时**调这里 ——
     * 否则会出现"解锁被 `IN_FLIGHT` 丢掉、落锁会话却重置了"的错位（见 docs/54 §2）。
     */
    public static void onUnlocked() {
        if (!enabled()) {
            cancel();
            return;
        }
        sAttempted.set(false);
        sUnlockedAtMs = System.currentTimeMillis();
        schedule();
    }

    /**
     * **命中但没解锁**（被「解锁校验车况」按 pg=3 挡下）时调用：保留/续建本会话。
     *
     * 2026-12-07 用户拍板："解锁被 pg 拦下后，仍需具备落锁能力。"
     *
     * 与 [onUnlocked] 的差别只有一处：**`sUnlockedAtMs` 只在还没有会话时补设，绝不后移**。
     * 因为命中那一刻 `BleScanHook` 已经调过 [onUnlocked] 把窗口起点定好了；这里若无条件
     * 覆盖，被拦时若刚等过 12 s 唤醒，抑制窗口就会整体后移 12 s，落锁跟着晚 12 s。
     *
     * 同时复位 `sAttempted`：本会话此前若尝试过落锁被挡（行驶中 / 上电），得让它还能再试；
     * 真正的"上电到底锁不锁"由落锁侧 pg 门禁在那一刻复核。
     */
    public static void onUnlockWithheld() {
        if (!enabled()) {
            cancel();
            return;
        }
        sAttempted.set(false);
        if (sUnlockedAtMs == 0L) sUnlockedAtMs = System.currentTimeMillis();
        schedule();
        EventLog.INSTANCE.info("BLE_LOCK_SESSION",
                "解锁被挡 ⇒ 落锁会话保留（不发解锁，但仍会按离车判定落锁）");
    }

    /** 每收到一帧（状态仍为 TRIGGERED）时调用：把 18 s 空闲计时往后推。 */
    public static void onFrameSeen() {
        if (!enabled() || sAttempted.get()) {
            cancel();
            return;
        }
        schedule();
    }

    /**
     * 状态机判定"人已离开"（单帧 < exit（4.7.2 起）/ 断帧 > 30 s）时调用：立刻落锁。
     *
     * @param why 复位原因，仅日志用
     */
    public static void onLeftConfirmed(String why) {
        if (!enabled()) return;
        cancel();
        fire(why);
    }

    /**
     * **彻底结束本会话**（落锁总开关关闭时调）。
     *
     * ⚠️ 只有"落锁能力本身不再成立"才该调这里。**不要**因为"下发内容变了"就调 ——
     * 2026-12-08 实车事故（docs/83）：App 把 `bleAutoLockPowerOff`（落锁时要不要下发
     * CLOSEAIR，与"该不该落锁"毫无关系）改成 false 重新发布配置 ⇒ 这里把
     * `sUnlockedAtMs` 清零 ⇒ 人走后 [fire] 第一道闸直接 return ⇒ **整趟不落锁、车通电过夜**。
     * 当天 App 发布了 30 次配置、其中 `bleAutoLockPowerOff` 变了 7 次，每变一次就丢一次会话。
     */
    public static void reset() {
        cancel();
        sAttempted.set(false);
        sUnlockedAtMs = 0L;
        EventLog.INSTANCE.debug("BLE_LOCK_SESSION", "会话已结束（sUnlockedAtMs=0）");
    }

    /**
     * 落锁被判据挡下（4.6.0：车辆行驶中）时调用：**释放"本会话已尝试"标记**。
     *
     * 【为什么必须放】痕迹意义上是"这次不锁"，不是"这趟车不锁"。如果不释放，
     * 一次在行驶中被挡的落锁会让这整个会话再也不会尝试 —— 人真正下车时就不锁了。
     * 这里不重新计时（当时没有帧），等下一帧 `onFrameSeen` 自然会重新起 18 s。
     */
    public static void onLockBlocked() {
        sAttempted.set(false);
        // 落锁被挡（pg=3/行驶/车机 BT）后下次会重试：此时 ONCE_LOCK 已被上一次消费成
        // OS_USED，不重清槽则下次 beginOnceNoWake 静默失败 → 未知放行。清槽让重试重新取基线。
        BleStatusCache.resetOnce(BleStatusCache.ONCE_LOCK, "落锁被挡，重试前清槽");
    }

    /**
     * **登记本会话已发起落锁**（6.1.22）：本地落锁帧已发出、或云端兜底已受理时调用。
     *
     * 【为什么必须登记】[fire] 会在走 [BleLocalExec.onLeaveCar] 前置 `sAttempted`，但
     * 本地离开确认（探针确认离开）与云端兜底 `lockViaCloud` 都绕过了 [fire]：
     * 前者收尾断开触发 [rearm]（20 s），后者同理 —— 到点后 `sAttempted` 仍是 false，
     * 于是又走一遍 `onLeaveCar` 再发一次 LOCKDOOR（12-16 07:48 实测两次）。
     * 登记后连待发的断帧计时一起撤销；下一次 [onUnlocked] 再复位（一次会话最多锁一次）。
     */
    public static void markAttempted(final String why) {
        cancel();
        if (sAttempted.compareAndSet(false, true)) {
            EventLog.INSTANCE.debug("BLE_LOCK_TICK", "登记本会话已发起落锁（不再重复）|" + why);
        }
    }

    private static boolean enabled() {
        return ConfigStore.INSTANCE.getBleEnabled() && ConfigStore.INSTANCE.getBleAutoLock();
    }

    private static void schedule() {
        scheduleAt(BridgeContract.BLE_LOCK_GAP_MS, BleAutoLock::onIdleTimeout);
    }

    /** 排一次任务（断帧门槛 / 抑制期结束重判共用）。 */
    private static void scheduleAt(long delayMs, Runnable task) {
        cancel();
        try {
            sPending = TIMER.schedule(task, delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            // 4.7.4：原先这里是 `catch (Throwable ignored)` —— 线程池被关、拒绝执行
            // 这类故障会被**完全吞掉**，表现为"断帧计时器再也不触发"却查无实据。
            // 保持"不影响蓝牙回调"的立场（不重抛），但必须留下痕迹。
            EventLog.INSTANCE.warn("BLE_LOCK_SCHED_FAIL",
                    "断帧计时排不上：" + t.getClass().getSimpleName()
                            + (t.getMessage() == null ? "" : "|" + t.getMessage()));
        }
    }

    private static void cancel() {
        ScheduledFuture<?> f = sPending;
        if (f != null) {
            f.cancel(false);
            sPending = null;
        }
    }

    /**
     * 门槛到点：先复核"真的这么久没帧"（防止期间来过帧但 cancel 没赶上）。
     *
     * 4.7.4：**进来第一件事就打点**（`BLE_LOCK_TICK`）。这是一次性任务，
     * 正常情况下 15/18 s 才有一行，不会刷屏；而"计时器到底有没有跑到"、
     * "跑到了 gap 是多少"这两件事此前完全不可观测 —— 12-01 晚通勤就是因为
     * 分不清"没排上"还是"排上了没跑"，才只能靠猜。
     */
    private static void onIdleTimeout() {
        final boolean on = enabled();
        final boolean attempted = sAttempted.get();
        final long last = BleHitDetector.INSTANCE.lastFrameTsMs();
        final long gap = last == 0L ? -1L : System.currentTimeMillis() - last;
        EventLog.INSTANCE.debug("BLE_LOCK_TICK",
                "计时到点|enabled=" + on + "|attempted=" + attempted
                        + "|gap=" + gap + "ms|门槛=" + BridgeContract.BLE_LOCK_GAP_MS + "ms");

        if (!on || attempted) return;
        if (last == 0L) return;
        if (gap < BridgeContract.BLE_LOCK_GAP_MS) {
            // ★★ 2026-12-14（两次实车都没落锁的根因）：**必须自己续命**。
            //
            // 原来这里是 `return` —— 而重新武装只有两个入口：`onUnlocked()`（一次）与
            // `onFrameSeen()`（**只有广播帧**才调）。车机被连上后会停播（docs/110 §9.1 实测
            // 连接后广播 0 条），人走远后更不会有帧 ⇒ 这个一次性任务一旦"提前到点"
            // （gap<20 s，连接态下必然如此），就**永久失效**，之后不管多久没有信号都不会兜底。
            // 现场：12:28:49 到点(gap=363ms) 之后整段日志再无 BLE_LOCK_TICK，人到公司也没锁。
            long next = BridgeContract.BLE_LOCK_GAP_MS - gap;
            if (next < 1_000L) next = 1_000L;
            EventLog.INSTANCE.debug("BLE_LOCK_TICK",
                    "未到门槛（gap=" + gap + "ms）→ " + next + "ms 后复查（不再依赖广播帧续命）");
            scheduleAt(next, BleAutoLock::onIdleTimeout);
            return;
        }
        fire("断帧 " + (gap / 1000) + " s ≥ " + (BridgeContract.BLE_LOCK_GAP_MS / 1000) + " s");
    }

    /**
     * **重新武装**断帧计时（2026-12-14）：会话断开时调。
     *
     * 【为什么单独一个方法】连接期间车机停播，`onFrameSeen()` 没有机会被调用；
     * 会话一断、人走远，就没有任何东西能把这个一次性任务排上。断开的那一刻是最后一个
     * 可靠时机，所以由会话层显式叫一次，并留痕（否则"为什么没锁"又只能靠猜）。
     */
    public static void rearm(String why) {
        if (!enabled()) {
            EventLog.INSTANCE.debug("BLE_LOCK_TICK", "重新武装跳过（开关关）|" + why);
            return;
        }
        if (sAttempted.get()) {
            EventLog.INSTANCE.debug("BLE_LOCK_TICK", "重新武装跳过（本会话已尝试过）|" + why);
            return;
        }
        EventLog.INSTANCE.debug("BLE_LOCK_TICK",
                "重新武装断帧计时（" + (BridgeContract.BLE_LOCK_GAP_MS / 1000) + "s）|" + why);
        schedule();
    }

    private static void fire(String why) {
        if (!enabled()) {
            EventLog.INSTANCE.debug("BLE_LOCK_SKIP", "开关已关 ⇒ 不落锁|" + why);
            return;
        }

        // ★ 6.1.27（用户口径）：删除「只锁本模块开过会话的车」闸门 —— 是否真落锁只由
        //   落锁门禁（车速/上电状态）决定；这里只保留 [sAttempted] 去重（一次离开只锁一次）。
        // 4.9.4 A：解锁后安静期（固定 30 s，与状态机同源）内不落锁（docs/54）
        final long remain = suppressRemainMs();
        if (remain > 0L) {
            final long win = suppressMs();
            EventLog.INSTANCE.info("BLE_LOCK_INHIBIT",
                    "命中（解锁或被 pg 挡）后 " + ((win - remain) / 1000) + " s，仍在窗口期（"
                            + (win / 1000) + " s）内 ⇒ 本次不落锁，窗口结束后重判|" + why);
            scheduleAt(remain, BleAutoLock::onSuppressRecheck);
            return;
        }

        if (!sAttempted.compareAndSet(false, true)) {
            EventLog.INSTANCE.debug("BLE_LOCK_SKIP", "本会话已尝试过落锁 ⇒ 不重复|" + why);
            return;
        }
        EventLog.INSTANCE.info("BLE_AUTOLOCK", "判定已离车（" + why + "）→ 发起落锁");
        try {
            BleLocalExec.onLeaveCar(why);
        } catch (Throwable t) {
            EventLog.INSTANCE.warn("BLE_AUTOLOCK",
                    "落锁投递失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * 抑制期结束后的重判（4.9.4 A）。
     *
     * 【为什么不能只排一次 `onIdleTimeout`】抑制期内被挡下的那次落锁，往往同时伴随
     * 状态机已经复位成 IDLE —— 而 `onFrameSeen` 只在 TRIGGERED 时才被调用，于是
     * **常规 18 s 计时不会再被武装**。若窗口结束时人还站在车边（还有帧，gap 很小），
     * 一句话就 return 掉，之后再也没有任何东西能触发落锁 ⇒ **漏锁**。
     *
     * 所以这里自己续命：人还在（gap < 门槛）就再排一次，直到帧真的断掉。
     * 间隔用 18 s（与断帧门槛一致），人在车里坐一小时也只是每 18 s 一次空转，可忽略。
     */
    private static void onSuppressRecheck() {
        if (!enabled() || sAttempted.get() || sUnlockedAtMs == 0L) return;

        // 期间又解锁过一次（窗口顺延）⇒ 继续等新窗口结束
        final long remain = suppressRemainMs();
        if (remain > 0L) {
            scheduleAt(remain, BleAutoLock::onSuppressRecheck);
            return;
        }

        final long last = BleHitDetector.INSTANCE.lastFrameTsMs();
        final long gap = last == 0L ? -1L : System.currentTimeMillis() - last;
        if (last == 0L || gap < BridgeContract.BLE_LOCK_GAP_MS) {
            scheduleAt(BridgeContract.BLE_LOCK_GAP_MS, BleAutoLock::onSuppressRecheck);
            return;
        }
        fire("抑制期结束重判：断帧 " + (gap / 1000) + " s ≥ "
                + (BridgeContract.BLE_LOCK_GAP_MS / 1000) + " s");
    }

    /** 抑制窗口长度 = 解锁安静期（6.1.27 固定 30 s）。 */
    private static long suppressMs() {
        return BridgeContract.BLE_UNLOCK_QUIET_MS;
    }

    /** 还要抑制多久（0 = 不在抑制期）。{@code sUnlockedAtMs == 0} 表示本进程还没解锁过。 */
    private static long suppressRemainMs() {
        final long at = sUnlockedAtMs;
        if (at == 0L) return 0L;
        final long remain = at + suppressMs() - System.currentTimeMillis();
        return remain > 0L ? remain : 0L;
    }
}
