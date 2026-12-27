package com.bydhooker.autostart.hook.ble;

import com.bydhooker.autostart.bridge.BridgeContract;
import com.bydhooker.autostart.bridge.ConfigStore;
import com.bydhooker.autostart.core.BleConfig;
import com.bydhooker.autostart.core.BleHitDetector;
import com.bydhooker.autostart.core.CredentialVault;
import com.bydhooker.autostart.core.EventLog;
import com.bydhooker.autostart.core.WakeGate;
import com.bydhooker.autostart.core.WindowManager;
import com.bydhooker.autostart.crypto.WatchRequest;
import com.bydhooker.autostart.model.Credential;
import com.bydhooker.autostart.model.FetchOutcome;
import com.bydhooker.autostart.model.StatusFrame;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 车速基线 + 预热（**2026-12-06 按 `docs/67` 重写**，取代 4.6.0 的"快照 + 数据龄分档"）。
 *
 * 【为什么重写】旧实现的核心是"这份速度还能不能用"（下电不限龄 / 上电 10 s），
 * 但 12-06 实测（`docs/65`/`docs/68`）证明两件事：
 * ① 帧龄**双向**都不可靠：`age≤30 s` 的旧帧可能是上一次解锁留下的 `锁=1`（误信），
 *    而 `time` 冻住时字段真的在变（误杀）；
 * ② 唤醒只换来 ~2 份快照，产数窗口 ~15 s（`docs/68` R/F 对照），
 *    轮询/换号都不能延长它。
 *
 * 所以用户拍板（`docs/67`）：**完全不看数据龄**，改用两条更硬的规则：
 * - **段一（预热）**：RSSI 未达标时开始取帧，**拿到第一帧"可用"即停**（不再无限轮询）；
 * - **段二（命中）**：有基线就直接用它判车速；没有就**打一发唤醒**、等一帧新的（≤12 s）。
 *
 * 【基线"用一次即失效"（D2）】它不是"按时间过期"，而是"被用于一次放行判定后作废"。
 * 判为**行驶中而拒绝**时**不消费**（那帧还没被"用"在放行上，留给下一次）。
 *
 * 【"可用帧"的定义（D1）】`time>0` 且 门/锁/电/速 均非 null。
 * `time=0` 是空壳帧（车机还没上报，命令后 3~5 s 常见），字段 null 的速度没有意义；
 * `connectState=-1`（TBOX 离线）是常态，**不作为条件**。
 *
 * 【线程】预热走独立单线程池（**绝不复用 `BleLocalExec.EXEC`** —— 那是下发队列，
 * 被一次 2.5 s 查询占住会把要下发的解锁排到后面）。`wakeAndAwait` 由调用方在自己的
 * 执行线程上跑（会阻塞，只在"真要拦/真要放行"之前付这个时间）。
 */
public final class BleStatusCache {

    /** 速度判定的三种结论。 */
    public static final int SPEED_UNKNOWN = 0;
    public static final int SPEED_STILL = 1;
    public static final int SPEED_MOVING = 2;

    /** 预热失败后的退避：不要在每一次扫到车时都重开一轮 30 s 的轮询。 */
    private static final long PREWARM_RETRY_COOLDOWN_MS = 20_000L;

    /** 预热/等待期间的读节拍（取帧层另有 1.5 s 节流，这里只是"别忙等"）。 */
    private static final long READ_GAP_MS = 1_000L;

    /** 单次读取的最小预算，低于它连一次 request+result 往返都跑不完。 */
    private static final long MIN_READ_BUDGET_MS = 1_200L;

    /**
     * 「保温」的一轮 = **换号 + 一发唤醒 → 每 1 s 只读不催 → 拿到有效车况或满 10 s**。
     *
     * 【为什么改成周期制（2026-12-09 5.1.18，用户口径）】
     * 「保温的时候逻辑应该像开窗的时候一样，获取到有效车况再换号。但不必刷新基线」。
     *
     * 旧写法是「换号 → **立刻读一次** → 3 s 后再换号」，而换号后的首读几乎必然是空壳
     * （车端要 ~2 s 才把这次采样传上来，`docs/90` §8 实测 18/18 轮都是第 3 次读才命中）
     * ⇒ 18:56 那窗保温 4 轮全是 `time=0`，日志写着「新鲜帧 0 个」，读起来像没生效。
     * 现在与 `StatusPoller` 同构：一轮内**同一个号**每秒读一次，拿到有效车况才结束本轮，
     * 下一轮才换号。读数才有意义，车端沉默时也不会卡死（满 [KEEPWARM_CYCLE_MAX_MS] 换号重来）。
     */
    private static final long KEEPWARM_TICK_MS = 1_000L;

    /** 保温总时长上限（与 M1 窗口同预算：人还在车边晃这么久都够了）。 */
    private static final long KEEPWARM_MAX_MS = 60_000L;

    /** 保温单轮上限（= 开窗的 `POLL_CYCLE_MAX_MS`）：这么久了还没有效车况 ⇒ 换号重来。 */
    private static final long KEEPWARM_CYCLE_MAX_MS = 10_000L;

    /** 保温里单次读取的预算（< tick，保证一次慢读不拖垮整轮节拍）。 */
    private static final long KEEPWARM_READ_BUDGET_MS = 1_500L;

    /** 「这份帧算新鲜」的判定线（只用于保温日志统计，不参与任何判定）。 */
    private static final long KEEPWARM_FRESH_SEC = 5L;

    private static final ExecutorService PRE = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BYDHK-BLE-STATUS");
        t.setDaemon(true);
        return t;
    });

    private static final AtomicBoolean PRIMING = new AtomicBoolean(false);

    /**
     * 「未预热」日志节流（2026-12-09 5.1.16）。
     *
     * `startPrewarm()` 由扫描回调逐帧调用，一秒可能来好几帧 —— 不节流会把 256 KB 的
     * 环形日志刷满（`staleStreak` 那套限流就是为此加的）。这里按**原因**去重：
     * 同一原因 {@link #PREWARM_SKIP_LOG_GAP_MS} 内只留一行，原因变化立刻再打一条。
     */
    private static final long PREWARM_SKIP_LOG_GAP_MS = 30_000L;
    private static volatile String sLastSkipKey = "";
    private static volatile long sLastSkipLogAt = 0L;

    /**
     * `startPrewarm()` 被调用过多少次（进程内累计，只进日志）。
     *
     * 【为什么需要】预热只由「rssi < enter 的帧」触发（`BleScanHook`）—— 若人快速走近、
     * 第一帧就已经达标，这个分支**一次都不会进**，四条早退日志自然也一条不出，
     * 现象上就是"没有基线却查不出原因"（`docs/103`：18:23 窗连续 2.5 min 一条弱信号帧都没有）。
     * 有它就能一眼分清「调了但被早退」和「压根没走到这一步」。
     */
    private static volatile int sPrewarmCalls = 0;

    // ---- 基线（一份）----
    private static volatile boolean sHave = false;
    private static volatile boolean sUsed = false;
    private static volatile double sSpeed = Double.NaN;
    /** 基线帧里的 `powerGear`（-1 = 未知）。3 = 已上电，见 `BridgeContract.KEY_BLE_UNLOCK_POWER_CHECK`。 */
    private static volatile int sPowerGear = -1;
    private static volatile long sTimeSec = 0L;
    private static volatile long sLastTryTs = 0L;

    // ---- 最近一次「用于判定」的那一帧（速度与 powerGear 必须同源）----
    //
    // 【为什么单独存一份而不是让调用方各查一次】车速与 `powerGear` 若来自两份不同的帧，
    // 就可能出现"速度取自刚唤醒的新帧、pg 取自 12 s 前那次判定的旧帧"这类自相矛盾的结论。
    // 判定链上的两个闸门（解锁 / 落锁）都跑在 `BleLocalExec.EXEC` 单线程上，串行调用，
    // 所以这里只留一份就够，不需要按线程区分。
    private static volatile double sVerdictSpeed = Double.NaN;
    private static volatile int sVerdictPg = -1;
    private static volatile long sVerdictTimeSec = 0L;

    private BleStatusCache() {
    }

    /**
     * 预热（段一）：**扫描回调线程调用**，只做几次 volatile 读 + 一次 CAS，绝不做 IO。
     *
     * 调用点见 `BleScanHook`：只在「本帧没命中、状态 IDLE、rssi < enter、judge=true」时调。
     *
     * 行为：已有一份未消费的基线 ⇒ 什么都不做（**这就是"拿到一帧就停"**）；
     * 否则起一个后台会话，最多 {@link BridgeContract#PREWARM_BUDGET_MS} 或换号
     * {@link BridgeContract#PREWARM_MAX_TRIGGERS} 次，拿到第一帧可用即停。
     */
    public static void startPrewarm() {
        sPrewarmCalls++;
        // ★ 2026-12-09（5.1.16）：四条早退路径**全部落一条节流日志**。
        // 原来它们一条都不打（`docs/103` ③），于是「这次为什么没预热」只能靠
        // `BLE_FRAME` 为空去反推 —— 18:23 那窗查了半天才确认「一帧弱信号都没收到」。
        if (sHave && !sUsed) {
            skip("hasBaseline", "已有未消费基线（命中直接用，零延迟）");
            return;
        }
        // D9：夜间且未开「夜间可用」⇒ 不为一个不会发生的解锁去发云端请求
        if (BleConfig.INSTANCE.nightBlocked()) {
            skip("night", "夜间且未开「夜间可用」");
            return;
        }
        long now = System.currentTimeMillis();
        long sinceLast = now - sLastTryTs;
        if (sinceLast < PREWARM_RETRY_COOLDOWN_MS) {
            skip("cooldown", "距上次预热不足 " + (PREWARM_RETRY_COOLDOWN_MS / 1000)
                    + "s 冷却（还差 " + (PREWARM_RETRY_COOLDOWN_MS - sinceLast) + "ms）");
            return;
        }
        if (!PRIMING.compareAndSet(false, true)) {
            skip("running", "上一轮预热还在跑（会话未收工）");
            return;
        }
        sLastTryTs = now;
        // 真正开跑：清掉节流状态，让下一次「未预热」能立刻打出来
        sLastSkipKey = "";
        try {
            PRE.execute(BleStatusCache::prewarmSession);
        } catch (Throwable t) {
            PRIMING.set(false);
        }
    }

    /**
     * 「未预热」日志（按原因节流，见 [PREWARM_SKIP_LOG_GAP_MS]）。
     *
     * 只在 DEBUG 级：正常运行时（车醒着、或已有基线）它每 30 s 一行，属背景噪声；
     * 真要排查「为什么没预热」时把日志级别打开即可看到完整的四类原因。
     */
    private static void skip(String key, String detail) {
        long now = System.currentTimeMillis();
        String last = sLastSkipKey;
        if (key.equals(last) && now - sLastSkipLogAt < PREWARM_SKIP_LOG_GAP_MS) return;
        sLastSkipKey = key;
        sLastSkipLogAt = now;
        EventLog.INSTANCE.debug("BLE_PREFETCH", "未预热：" + detail);
    }

    /** 预热会话本体（跑在 [PRE] 线程）。 */
    private static void prewarmSession() {
        long t0 = System.currentTimeMillis();
        long deadline = t0 + BridgeContract.PREWARM_BUDGET_MS;
        int reads = 0;
        int rotations = 0;
        /** 基线是否超龄（= 车在睡）⇒ 预热收工后要不要接「保温」。 */
        boolean staleBaseline = false;
        String why = "超时";
        try {
            Credential cred = CredentialVault.INSTANCE.current();
            if (cred == null) {
                EventLog.INSTANCE.debug("BLE_PREFETCH", "无凭据，跳过预热");
                why = "无凭据";
                return;
            }
            if (WatchRequest.INSTANCE.getStatusSource() == null) {
                // 装配期 initStatusSource 失败时不必再试
                EventLog.INSTANCE.debug("BLE_PREFETCH", "取帧数据源未就绪，跳过预热");
                why = "未就绪";
                return;
            }
            int seq0 = WatchRequest.INSTANCE.serialSeq();
            while (System.currentTimeMillis() < deadline) {
                if (sHave && !sUsed) break;
                long left = deadline - System.currentTimeMillis();
                if (left < MIN_READ_BUDGET_MS) break;
                reads++;
                FetchOutcome o = WatchRequest.INSTANCE.pollStatus(cred, left, 1, 800L, false);
                rotations = WatchRequest.INSTANCE.serialSeq() - seq0;
                if (o instanceof FetchOutcome.Frame) {
                    StatusFrame f = ((FetchOutcome.Frame) o).getFrame();
                    if (accept(f, "预热")) {
                        store(f);
                        why = "已取到可用帧";
                        // 2026-12-09（5.1.14，用户口径）：**基线照旧不重取**，只在发现这份基线
                        // 已经超龄（= 车在睡）时补一发唤醒 —— 把「唤醒→首采样 11 s」摊在
                        // 「人从几米外走到车门」这段路上，而不是摊在开窗那一刻（`docs/99`）。
                        staleBaseline = wakeIfBaselineStale(f, cred);
                        break;
                    }
                }
                if (rotations >= BridgeContract.PREWARM_MAX_TRIGGERS) {
                    why = "换号达 " + rotations + " 次上限";
                    break;
                }
                try {
                    Thread.sleep(READ_GAP_MS);
                } catch (InterruptedException e) {
                    why = "被中断";
                    break;
                }
            }
            long cost = System.currentTimeMillis() - t0;
            EventLog.INSTANCE.info("BLE_PREFETCH", "预热结束（" + why + "，"
                    + cost + "ms，" + reads + " 次读，" + rotations + " 次换号）"
                    + (sHave && !sUsed
                    ? "｜基线 speed=" + sSpeed + " km/h，time=" + sTimeSec
                    : "｜本次未取到可用帧，命中时改走唤醒分支"));
            // ★ 2026-12-09（5.1.15 用户拍板方案 A）：车在睡 ⇒ 预热收工后**接着保温**。
            //
            // 【为什么一发唤醒不够】`docs/101` 实测：预热在 rssi=−96（10 m 外）就触发，
            // 距命中 36 s；那一发唤醒只换来 1 份采样（11 s 后），之后车又睡了，
            // 于是解锁后头 10 s 只能回放 25 分钟前的快照，「解锁 3 s 就拉门」必然漏。
            if (staleBaseline && sHave && !sUsed) {
                keepwarmSession(cred);
            }
        } catch (Throwable t) {
            EventLog.INSTANCE.debug("BLE_PREFETCH",
                    "预热异常：" + t.getClass().getSimpleName());
        } finally {
            PRIMING.set(false);
        }
    }

    /**
     * 缓存里那份基线能否直接用于判定（**不做 IO**）。
     *
     * 只剩两个条件：**有基线**且**没被消费过**。数据龄一概不看（`docs/67` §2 段一）。
     * 理由：这个判据真正要拦的是"人坐在车里、车在动"的场景，那种场景车速必然在刷新；
     * 而人站在车外时车不可能在行驶，8 小时前的冻结帧读到的 0 也仍然正确。
     */
    public static int baselineVerdict() {
        if (!sHave || sUsed) return SPEED_UNKNOWN;
        if (Double.isNaN(sSpeed)) return SPEED_UNKNOWN;
        markVerdict(sSpeed, sPowerGear, sTimeSec);
        return sSpeed <= BridgeContract.BLE_SPEED_LIMIT_KMH ? SPEED_STILL : SPEED_MOVING;
    }

    /**
     * 最近一次用于判定的帧里的 `powerGear`（-1 = 未知 / 还没判过）。
     *
     * 3 = 已上电（全项目唯一实测确认的取值）。解锁校验车况、落锁前的 pg 门禁都读它，
     * 保证"速度已判过"与"pg 已判过"用的是同一帧。
     */
    public static int lastPowerGear() {
        return sVerdictPg;
    }

    /** 最近一次判定所用帧的车速（NaN = 未知）。仅日志/诊断用。 */
    public static double lastSpeed() {
        return sVerdictSpeed;
    }

    /**
     * 最近一次判定所用帧的 `time`（0 = 还没判过）。仅日志/诊断用。
     *
     * 【为什么要暴露】5.1.15 的日志写「静止（唤醒后取到新帧）」，但 18:23 那窗实到的是
     * `age=144s` 的旧帧（`docs/103` ①）—— `accept()` 从来不看帧龄，文案却说"新帧"，
     * 排查时极易误判成"唤醒生效了"。改成打真实帧龄，别再靠猜。
     */
    public static long lastTimeSec() {
        return sVerdictTimeSec;
    }

    /** 进程内累计调用 `startPrewarm()` 的次数（0 = 从未走到预热的帧分支）。仅日志/诊断用。 */
    public static int prewarmCalls() {
        return sPrewarmCalls;
    }

    private static void markVerdict(double speed, int powerGear, long timeSec) {
        sVerdictSpeed = speed;
        sVerdictPg = powerGear;
        sVerdictTimeSec = timeSec;
    }

    /** 基线是否**存在且未被消费**（日志/诊断用）。 */
    public static boolean hasFreshBaseline() {
        return sHave && !sUsed;
    }

    /** 基线消费（D2：只在**下发成功之后**调）。 */
    public static void consumeBaseline() {
        if (sHave) {
            sUsed = true;
            EventLog.INSTANCE.debug("BLE_SPEED_CHECK",
                    "基线已消费（本次放行用过，下一次命中需重新预热或唤醒）");
        }
    }

    /**
     * 段二 / 落锁门禁：**打一发唤醒，然后等一帧可用车况**（≤ budgetMs）。
     *
     * 为什么必须先唤醒：实测（`docs/68` R 组）唤醒后**零换号**，19 次读全部回放同一份
     * 旧帧、一次都没变 —— 只唤醒不换号取不到；而只换号不唤醒也拿不到新采样。
     * 两者缺一不可，`pollStatus` 内部会按 TTL 换号，所以这里只需补"唤醒"这一脚。
     *
     * @return {@link #SPEED_STILL} / {@link #SPEED_MOVING} / {@link #SPEED_UNKNOWN}（等不到）
     */
    public static int wakeAndAwait(Credential cred, long budgetMs, String why) {
        // 进这里就作废旧判定帧：万一下面取不到可用帧，调用方读到的 pg 必须是"未知"，
        // 绝不能是上一次判定留下的旧值（那会让 pg 门禁拿几分钟前的上电态拦下这次解锁）。
        markVerdict(Double.NaN, -1, 0L);
        if (cred == null) return SPEED_UNKNOWN;
        if (WatchRequest.INSTANCE.getStatusSource() == null) {
            EventLog.INSTANCE.info("BLE_SPEED_CHECK", why + "：取帧数据源未就绪 → 未知");
            return SPEED_UNKNOWN;
        }
        long t0 = System.currentTimeMillis();
        long deadline = t0 + budgetMs;
        // 唤醒本身受 3 s 去重地板；被去重时照样继续等帧（上一发可能刚把车叫醒）
        boolean woke = WakeGate.INSTANCE.awake(cred, why + "：先唤醒车端");
        int reads = 0;
        try {
            while (System.currentTimeMillis() < deadline) {
                long left = deadline - System.currentTimeMillis();
                if (left < MIN_READ_BUDGET_MS) break;
                reads++;
                FetchOutcome o = WatchRequest.INSTANCE.pollStatus(cred, left, 1, 800L, false);
                if (o instanceof FetchOutcome.Frame) {
                    StatusFrame f = ((FetchOutcome.Frame) o).getFrame();
                    if (accept(f, why)) {
                        double sp = f.getSpeedKmh();
                        int pg = f.getPowerGear() == null ? -1 : f.getPowerGear();
                        int v = sp <= BridgeContract.BLE_SPEED_LIMIT_KMH
                                ? SPEED_STILL : SPEED_MOVING;
                        // 让调用方（解锁/落锁门禁）能用**同一帧**判 pg，避免再取一次帧
                        markVerdict(sp, pg, f.getTimeSec());
                        EventLog.INSTANCE.info("BLE_SPEED_CHECK", why + "：speed=" + sp
                                + " km/h，powerGear=" + (pg < 0 ? "未知" : String.valueOf(pg))
                                + "（time=" + f.getTimeSec() + "，等了 "
                                + (System.currentTimeMillis() - t0) + "ms，" + reads + " 次读）→ "
                                + (v == SPEED_STILL ? "静止，放行" : "行驶中，拒绝"));
                        return v;
                    }
                }
                try {
                    Thread.sleep(READ_GAP_MS);
                } catch (InterruptedException e) {
                    break;
                }
            }
        } catch (Throwable t) {
            EventLog.INSTANCE.warn("BLE_SPEED_CHECK",
                    why + "：等帧异常 " + t.getClass().getSimpleName());
        }
        EventLog.INSTANCE.info("BLE_SPEED_CHECK", why + "："
                + (budgetMs / 1000) + "s 内未取到可用车况（唤醒=" + (woke ? "已发" : "被去重/失败")
                + "，" + reads + " 次读）→ 车速未知");
        return SPEED_UNKNOWN;
    }

    /** 只清理基线（预热会话自行结束，不在这里打断）。 */
    public static void clear() {
        sHave = false;
        sUsed = false;
        sSpeed = Double.NaN;
        sPowerGear = -1;
        sTimeSec = 0L;
        sLastTryTs = 0L;
        markVerdict(Double.NaN, -1, 0L);
        PRIMING.set(false);
    }

    // ------------------------------------------------------------------
    // ★ 6.1.27：单次「不唤醒基线」（解锁 / 落锁门禁用）
    //
    // 用户口径：不打唤醒、不看数据龄，但**必须是有效帧**（time>0 且 门/锁/电/速 非空，
    // 即 accept() 同口径）；一次靠近/一次离开只取一次，失败不重试按未知，用一次即失效。
    // 阻塞几秒可接受：等待方在 GATE/PRE 线程，扫描回调只触发 begin。
    // ------------------------------------------------------------------

    public static final int ONCE_UNLOCK = 1;
    public static final int ONCE_LOCK = 2;
    private static final int ONCE_SLOTS = 3;
    private static final int OS_NONE = 0;
    private static final int OS_RUNNING = 1;
    private static final int OS_HAVE = 2;
    private static final int OS_FAILED = 3;
    private static final int OS_USED = 4;

    private static final Object ONCE_SYNC = new Object();
    private static final int[] sOnceState = new int[ONCE_SLOTS];
    private static final int[] sOnceGen = new int[ONCE_SLOTS];
    private static final double[] sOnceSpeed = new double[ONCE_SLOTS];
    private static final int[] sOncePg = new int[ONCE_SLOTS];
    private static final long[] sOnceTime = new long[ONCE_SLOTS];

    /**
     * 6.4.9（docs/150）：单次基线的**本地取帧完成时刻**（墙钟），用于 120 s 有效期。
     * 用户拍板从本地时刻起算（不依赖车况 time 字段，抗车机时钟漂移）。
     */
    private static final long[] sOnceAt = new long[ONCE_SLOTS];

    /**
     * 6.4.9（docs/150）：单次基线有效期 **120 s**。超龄的 OS_HAVE 不得再用于车速/上电判定
     * （12-27 14:26:21 的 speed=0/pg=3 被 14:33:47 复用 → 误判静止 → 整车下电 + 关窗）。
     */
    private static final long ONCE_TTL_MS = 120_000L;

    private static final ExecutorService ONCE = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BYDHK-BLE-ONCE");
        t.setDaemon(true);
        return t;
    });

    /**
     * 触发一次「不唤醒」取基线（幂等：同一轮已取过/在取/已用过都直接返回 false）。
     * 不调用 [WakeGate.awake]、不换号、不保温、不做超龄补唤醒。
     */
    public static boolean beginOnceNoWake(int purpose, String why) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return false;
        // 6.4.9（docs/150）：过期基线先清槽重取（已发起重取 → 直接返回 true）。
        if (expireIfStale(purpose, why)) return true;
        final int gen;
        synchronized (ONCE_SYNC) {
            if (sOnceState[purpose] != OS_NONE) {
                EventLog.INSTANCE.debug("BLE_BASE_ONCE",
                        "单次基线跳过（槽位占用 state=" + sOnceState[purpose] + "）|" + why);
                return false;
            }
            gen = ++sOnceGen[purpose];
            sOnceState[purpose] = OS_RUNNING;
            sOnceSpeed[purpose] = Double.NaN;
            sOncePg[purpose] = -1;
            sOnceTime[purpose] = 0L;
        }
        try {
            ONCE.execute(() -> onceFetch(purpose, gen, why));
            return true;
        } catch (Throwable t) {
            synchronized (ONCE_SYNC) {
                if (sOnceGen[purpose] == gen) sOnceState[purpose] = OS_FAILED;
                ONCE_SYNC.notifyAll();
            }
            return false;
        }
    }

    private static void onceFetch(int purpose, int gen, String why) {
        long t0 = System.currentTimeMillis();
        long deadline = t0 + BridgeContract.BLE_BASELINE_FETCH_TIMEOUT_MS;
        int reads = 0;
        boolean ok = false;
        try {
            Credential cred = CredentialVault.INSTANCE.current();
            if (cred == null || WatchRequest.INSTANCE.getStatusSource() == null) {
                EventLog.INSTANCE.info("BLE_BASE_ONCE", "单次基线跳过（"
                        + (cred == null ? "无凭据" : "取帧数据源未就绪") + "）|" + why);
            } else {
                while (System.currentTimeMillis() < deadline) {
                    long left = deadline - System.currentTimeMillis();
                    if (left < MIN_READ_BUDGET_MS) break;
                    reads++;
                    FetchOutcome o = WatchRequest.INSTANCE.pollStatus(cred, left, 1, 800L, false);
                    if (o instanceof FetchOutcome.Frame) {
                        StatusFrame f = ((FetchOutcome.Frame) o).getFrame();
                        if (accept(f, why)) {
                            synchronized (ONCE_SYNC) {
                                if (sOnceGen[purpose] != gen) return;
                                sOnceSpeed[purpose] = f.getSpeedKmh();
                                sOncePg[purpose] = f.getPowerGear() == null ? -1 : f.getPowerGear();
                                sOnceTime[purpose] = f.getTimeSec();
                                sOnceAt[purpose] = System.currentTimeMillis();
                                sOnceState[purpose] = OS_HAVE;
                                ONCE_SYNC.notifyAll();
                            }
                            ok = true;
                            break;
                        }
                    }
                    try {
                        Thread.sleep(READ_GAP_MS);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            EventLog.INSTANCE.warn("BLE_BASE_ONCE",
                    "单次基线异常：" + t.getClass().getSimpleName());
        }
        synchronized (ONCE_SYNC) {
            if (sOnceGen[purpose] != gen) return;
            if (!ok && sOnceState[purpose] == OS_RUNNING) sOnceState[purpose] = OS_FAILED;
            ONCE_SYNC.notifyAll();
            long cost = System.currentTimeMillis() - t0;
            if (sOnceState[purpose] == OS_HAVE) {
                EventLog.INSTANCE.info("BLE_BASE_ONCE", "单次基线（不唤醒）" + why
                        + "：speed=" + sOnceSpeed[purpose] + " km/h，powerGear="
                        + sOncePg[purpose] + "（time=" + sOnceTime[purpose] + "，用时 "
                        + cost + "ms，" + reads + " 次读）");
            } else if (sOnceState[purpose] == OS_FAILED) {
                EventLog.INSTANCE.info("BLE_BASE_ONCE", "单次基线（不唤醒）" + why
                        + "：" + (BridgeContract.BLE_BASELINE_FETCH_TIMEOUT_MS / 1000)
                        + "s 内未取到有效帧 → 本轮按未知（" + reads + " 次读）");
            }
        }
    }

    /**
     * 等本轮单次基线（最多 maxWaitMs；通常传 [BridgeContract#BLE_BASELINE_FETCH_TIMEOUT_MS]）。
     * 返回 [SPEED_STILL]/[SPEED_MOVING]/[SPEED_UNKNOWN]；不消费（用后调用 [consumeOnce]）。
     */
    public static int awaitOnceNoWake(int purpose, long maxWaitMs) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return SPEED_UNKNOWN;
        // 6.4.9（docs/150）：过期基线不得返回；清槽并重取（重取失败按 UNKNOWN）。
        expireIfStale(purpose, "awaitOnceNoWake");
        markVerdict(Double.NaN, -1, 0L);
        long t0 = System.currentTimeMillis();
        synchronized (ONCE_SYNC) {
            if (sOnceState[purpose] == OS_RUNNING) {
                while (sOnceState[purpose] == OS_RUNNING) {
                    long left = maxWaitMs - (System.currentTimeMillis() - t0);
                    if (left <= 0L) break;
                    try {
                        ONCE_SYNC.wait(Math.min(left, 200L));
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
            if (sOnceState[purpose] != OS_HAVE) return SPEED_UNKNOWN;
            double sp = sOnceSpeed[purpose];
            markVerdict(sp, sOncePg[purpose], sOnceTime[purpose]);
            return sp <= BridgeContract.BLE_SPEED_LIMIT_KMH ? SPEED_STILL : SPEED_MOVING;
        }
    }

    /** 本轮是否已经取过（取到 / 失败都算，running 也算已发起）。 */
    public static boolean onceAttempted(int purpose) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return false;
        synchronized (ONCE_SYNC) {
            return sOnceState[purpose] != OS_NONE;
        }
    }

    /** 本轮是否已出结果（取到或失败，不再 running）。 */
    public static boolean onceReady(int purpose) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return false;
        // 6.4.9（docs/150）：过期基线视为未就绪，同时清槽重取（上层会继续等 ≤5 s）。
        expireIfStale(purpose, "onceReady");
        synchronized (ONCE_SYNC) {
            int s = sOnceState[purpose];
            return s == OS_HAVE || s == OS_FAILED || s == OS_USED;
        }
    }

    public static boolean onceHas(int purpose) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return false;
        expireIfStale(purpose, "onceHas");
        synchronized (ONCE_SYNC) {
            return sOnceState[purpose] == OS_HAVE;
        }
    }

    public static int oncePowerGear(int purpose) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return -1;
        synchronized (ONCE_SYNC) {
            return sOnceState[purpose] == OS_HAVE && !isStaleLocked(purpose) ? sOncePg[purpose] : -1;
        }
    }

    public static double onceSpeedKmh(int purpose) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return Double.NaN;
        synchronized (ONCE_SYNC) {
            return sOnceState[purpose] == OS_HAVE && !isStaleLocked(purpose)
                    ? sOnceSpeed[purpose] : Double.NaN;
        }
    }

    public static long onceTimeSec(int purpose) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return 0L;
        synchronized (ONCE_SYNC) {
            return sOnceState[purpose] == OS_HAVE && !isStaleLocked(purpose)
                    ? sOnceTime[purpose] : 0L;
        }
    }

    /** 用一次即失效：本轮的基线被判定用过之后标记 USED（不可再用于下一次判定）。 */
    public static void consumeOnce(int purpose, String why) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return;
        synchronized (ONCE_SYNC) {
            int s = sOnceState[purpose];
            if (s == OS_HAVE) {
                sOnceState[purpose] = OS_USED;
                EventLog.INSTANCE.debug("BLE_BASE_ONCE", "单次基线已消费（" + why + "）");
            } else if (s == OS_RUNNING) {
                // 判定已超时放弃：作废在途结果（gen++），避免稍后写回被下一次复用。
                sOnceGen[purpose]++;
                sOnceState[purpose] = OS_USED;
                ONCE_SYNC.notifyAll();
                EventLog.INSTANCE.debug("BLE_BASE_ONCE", "单次基线超时放弃（" + why + "）");
            }
        }
    }

    /** 新一轮靠近/离开开始：清槽（在途的旧 fetch 结果按 gen 丢弃）。 */
    public static void resetOnce(int purpose, String why) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return;
        synchronized (ONCE_SYNC) {
            if (sOnceState[purpose] == OS_NONE) return;
            sOnceGen[purpose]++;
            sOnceState[purpose] = OS_NONE;
            sOnceSpeed[purpose] = Double.NaN;
            sOncePg[purpose] = -1;
            sOnceTime[purpose] = 0L;
            sOnceAt[purpose] = 0L;
            ONCE_SYNC.notifyAll();
        }
        EventLog.INSTANCE.debug("BLE_BASE_ONCE", "单次基线清槽|" + why);
    }

    /** 6.4.9（docs/150）：OS_HAVE 是否已超过 120 s 有效期（调用方需持 ONCE_SYNC）。 */
    private static boolean isStaleLocked(int purpose) {
        final long at = sOnceAt[purpose];
        return sOnceState[purpose] == OS_HAVE && at > 0L
                && System.currentTimeMillis() - at > ONCE_TTL_MS;
    }

    /**
     * 6.4.9（docs/150）：过期基线清槽并重取一次（不唤醒）。
     * 120 s 有效期从**本地取帧完成时刻**起算；重取失败由上层按 SPEED_UNKNOWN（只锁不下电）。
     */
    private static boolean expireIfStale(int purpose, String why) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return false;
        synchronized (ONCE_SYNC) {
            if (!isStaleLocked(purpose)) return false;
            sOnceGen[purpose]++;
            sOnceState[purpose] = OS_NONE;
            sOnceSpeed[purpose] = Double.NaN;
            sOncePg[purpose] = -1;
            sOnceTime[purpose] = 0L;
            sOnceAt[purpose] = 0L;
            ONCE_SYNC.notifyAll();
        }
        EventLog.INSTANCE.info("BLE_BASE_ONCE",
                "单次基线超龄(>" + (ONCE_TTL_MS / 1000) + "s) → 清槽重取|" + why);
        beginOnceNoWake(purpose, "超龄重取（" + why + "）");
        return true;
    }

    /**
     * 新一轮落锁判定开始：仅在槽位已被上一轮**消费**（OS_USED）或上一轮**失败**（OS_FAILED）时清槽，
     * 保留本轮刚预取到 / 正在取（OS_HAVE / OS_RUNNING）的基线。
     *
     * 6.4.8（docs/149）：云端兜底落锁把 ONCE_LOCK 消费成 OS_USED 后，只要长时间没有新的
     * BLE_HIT/靠近，`beginOnceNoWake` 就会一直因「槽位占用 state=4」被跳过 → 车速永远未知
     * → 落锁门禁 `wantOff=false` → 只落锁不下电（12-27 13:33 自动熄火未触发）。
     */
    public static void resetOnceIfConsumed(int purpose, String why) {
        if (purpose <= 0 || purpose >= ONCE_SLOTS) return;
        synchronized (ONCE_SYNC) {
            final int st = sOnceState[purpose];
            if (st != OS_USED && st != OS_FAILED) return;
        }
        resetOnce(purpose, why);
    }

    public static void resetAllOnce(String why) {
        resetOnce(ONCE_UNLOCK, why);
        resetOnce(ONCE_LOCK, why);
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 「可用帧」判据（`docs/67` D1）：`time>0` 且 门/锁/电/速 均非 null。
     *
     * 缺字段时**逐项落日志**：如果实车上 `leftFrontDoor` 经常缺失，预热会一直失败、
     * 每次解锁都退化成"唤醒 + 等 12 s"。那种情况必须能从日志一眼看出来，而不是猜。
     */
    private static boolean accept(StatusFrame f, String why) {
        if (f == null) return false;
        if (f.getTimeSec() <= 0L) return false;   // 空壳帧：车机还没上报
        StringBuilder miss = null;
        if (f.getLeftFrontDoor() == null) miss = add(miss, "门");
        if (f.getDoorLockFL() == null) miss = add(miss, "锁");
        if (f.getPowerGear() == null) miss = add(miss, "电");
        if (f.getSpeedKmh() == null) miss = add(miss, "速");
        if (miss != null) {
            EventLog.INSTANCE.debug("BLE_SPEED_CHECK",
                    why + "：帧缺字段（" + miss + "，time=" + f.getTimeSec() + "）→ 不可用");
            return false;
        }
        return true;
    }

    private static StringBuilder add(StringBuilder sb, String name) {
        if (sb == null) return new StringBuilder(name);
        return sb.append('/').append(name);
    }

    /**
     * 基线超龄 ⇒ **补一发唤醒**（2026-12-09 5.1.14，用户口径：只补唤醒，不重取基线）。
     *
     * 【为什么】预热只做 `read + 换号`、从不发唤醒，而实测证明「只 trigger 不唤醒，
     * 深睡车端一份采样都不出」（`docs/68` R 组、`docs/99` 11:55 窗）。于是出现：
     * 预热拿到的是 **8 分钟前**的快照 ⇒ 解锁后头 10 s 只能回放它 ⇒ 用户 3 s 就拉门时，
     * 「门开」这个事实还没进云端 ⇒ 漏检，只能开第二次门。
     *
     * 判据 = [BridgeContract#PREWARM_STALE_WAKE_SEC]。超龄才发，车端还在出数
     * （age ≤ 30 s）时**一个字都不变**，不多打一发云端的唤醒。
     *
     * 唤醒走统一出口 [WakeGate]（3 s 去重地板）；被去重或失败都不影响预热结果 ——
     * 基线仍然可用、仍然零延迟，只是"提前叫醒"这一脚没踢出去而已。
     *
     * @return true = 这份基线**超龄**（车在睡）⇒ 调用方应接着跑 [keepwarmSession]
     */
    private static boolean wakeIfBaselineStale(StatusFrame f, Credential cred) {
        long age = System.currentTimeMillis() / 1000L - f.getTimeSec();
        if (age <= BridgeContract.PREWARM_STALE_WAKE_SEC) {
            return false;
        }
        boolean woke = WakeGate.INSTANCE.awake(cred,
                "预热基线超龄（age=" + age + "s，车在睡，提前叫醒）");
        EventLog.INSTANCE.info("BLE_PREFETCH", "基线超龄：age=" + age + "s > "
                + BridgeContract.PREWARM_STALE_WAKE_SEC + "s（车在睡）→ 补一发唤醒"
                + (woke ? "（已发出）" : "（被去重/失败，已有在途唤醒）")
                + "｜基线沿用，不重取");
        return true;
    }

    /**
     * **保温**（2026-12-09 5.1.15，用户拍板方案 A）：预热之后让车端保持"醒着出数"。
     *
     * 【为什么需要】`docs/101` 实测三件事：
     * ① 唤醒 → 第一份采样要 **11 s**；
     * ② 一次唤醒只换来 **1 份**采样，之后车睡回去（14:57:56 唤醒 → 14:58:07 一份 → 37 s 空档）；
     * ③ 一旦**持续催**，采样稳定在 **1~3 s 一份**（14:58:44 → 14:58:47 只隔 3 s）。
     * 而「解锁 → 拉门」只有 3 s ⇒ 只有让数据流在解锁那一刻**已经在跑**，才抓得到。
     *
     * 【做什么】按 [KEEPWARM_TICK_MS]（3 s）循环：`唤醒(force) → 换号 → 只读`。
     * **不判门、不下发**（车还锁着，门不可能真开），读到什么都只进 DEBUG 日志。
     *
     * 【什么时候停】任一条件成立即停，绝不与开窗轮询抢号：
     * · 基线被消费（解锁已放行）—— 开窗轮询接手；
     * · 状态机离开 IDLE（命中/被 pg 挡）—— 同上；
     * · 窗口已开 —— 同上（双保险）；
     * · 满 [KEEPWARM_MAX_MS]（60 s）。
     *
     * 【代价，已知并接受】人站车边/路过会持续催车端（最坏 20 发唤醒）。
     * 量与开窗期完全同级（实测 20 发/60 s 无限流）。
     */
    private static void keepwarmSession(Credential cred) {
        long t0 = System.currentTimeMillis();
        long deadline = t0 + KEEPWARM_MAX_MS;
        long roundStart = 0L;        // 本轮起始（0 = 本轮已结束、可以换号开下一轮）
        int rounds = 0;
        int fresh = 0;
        int readsThisRound = 0;
        String stop = "到达 " + (KEEPWARM_MAX_MS / 1000) + "s 上限";
        EventLog.INSTANCE.info("BLE_KEEPWARM", "保温开始：一轮 = 换号 + 唤醒 → 每 "
                + (KEEPWARM_TICK_MS / 1000) + "s 只读不催 → 拿到有效车况或满 "
                + (KEEPWARM_CYCLE_MAX_MS / 1000) + "s｜轮间地板 "
                + ConfigStore.INSTANCE.getPollCycleMinMs() + "ms｜不判门、不下发、不刷新基线｜"
                + "命中/基线被消费/" + (KEEPWARM_MAX_MS / 1000) + "s 即停");
        while (true) {
            long now = System.currentTimeMillis();
            if (now >= deadline) break;
            // 三个「交给开窗轮询」的出口，每 tick 都查一次（与 StatusPoller 同款双保险）
            if (sUsed) {
                stop = "基线已被消费（解锁已放行），交给开窗轮询";
                break;
            }
            if (BleHitDetector.INSTANCE.currentState() != BleHitDetector.State.IDLE) {
                stop = "已命中/已解锁，交给开窗轮询";
                break;
            }
            if (WindowManager.INSTANCE.isWindowOpen(now)) {
                stop = "窗口已开，交给开窗轮询";
                break;
            }

            // ---- 是否开新一轮：本轮结束（0，已拿到有效车况）或满单轮上限 ----
            boolean roundOver = roundStart <= 0L || now - roundStart >= KEEPWARM_CYCLE_MAX_MS;
            // 轮间地板从**上一次真实触发**算（`docs/93` F3 的同一教训）：本轮起点在唤醒之前，
            // 而换号地板从 trigger 之后算，两者差一个唤醒 HTTP。若拿「上一轮起点」当基准，
            // 间隔正好 2.5 s 时这一轮的 trigger 会被地板挡回（`Failed("trigger")`），
            // 接着整轮 10 s 只读空号 —— 18:56 那窗的「第 1 轮无帧」就是这类。
            long lastTriggerAt = WatchRequest.INSTANCE.lastTriggerAtMs();
            long sinceTrigger = lastTriggerAt <= 0L ? Long.MAX_VALUE : now - lastTriggerAt;
            boolean roundStartedNow = false;
            if (roundOver && sinceTrigger >= ConfigStore.INSTANCE.getPollCycleMinMs()) {
                // 换号 → 唤醒 → 本轮第一次读（那一读才真正发 trigger，与开窗侧同序）
                WatchRequest.INSTANCE.resetRtSession();
                roundStart = now;
                rounds++;
                readsThisRound = 0;
                roundStartedNow = true;
                // force：跳过 3 s 去重地板（本轮与上轮正好隔一个地板），与开窗期「每轮一发」同款
                WakeGate.INSTANCE.awake(cred, "保温第 " + rounds + " 轮（换新号后）", true);
                EventLog.INSTANCE.debug("BLE_KEEPWARM",
                        "第 " + rounds + " 轮开始：已换新号 + 已唤醒（本轮只读不催）");
            }

            // ---- 读一次（只读不催；只有本轮第一读允许换号/触发）----
            // 本轮已结束但轮间地板还没到点 ⇒ 这个 tick 什么都不做（不留 HTTP），
            // 否则会在同一个号上反复读到同一份帧、并把「第 N 轮结束」重复刷进日志。
            if (roundStart <= 0L) {
                if (!sleepToNextTick(now)) {
                    stop = "被中断";
                    break;
                }
                continue;
            }
            readsThisRound++;
            FetchOutcome o = null;
            try {
                o = WatchRequest.INSTANCE.pollStatus(cred, KEEPWARM_READ_BUDGET_MS, 1, 800L,
                        false, roundStartedNow);
            } catch (Throwable t) {
                // 单次失败不影响节拍，下一 tick 再来
            }
            boolean usable = false;
            if (o instanceof FetchOutcome.Frame) {
                StatusFrame f = ((FetchOutcome.Frame) o).getFrame();
                long age = f.getTimeSec() > 0L
                        ? System.currentTimeMillis() / 1000L - f.getTimeSec() : -1L;
                // 「有效车况」与开窗侧同口径：有时间戳 + 门/锁都不缺（**不看帧龄**）
                usable = f.getTimeSec() > 0L
                        && f.getLeftFrontDoor() != null && f.getDoorLockFL() != null;
                if (usable && age >= 0L && age <= KEEPWARM_FRESH_SEC) fresh++;
                EventLog.INSTANCE.debug("BLE_KEEPWARM", "第 " + rounds + " 轮 读#"
                        + readsThisRound + "：time=" + f.getTimeSec() + " age=" + age + "s 门="
                        + str(f.getLeftFrontDoor()) + " 锁=" + str(f.getDoorLockFL())
                        + (usable ? " ⇒ 有效" : " ⇒ 无效（字段不全）"));
            } else {
                EventLog.INSTANCE.debug("BLE_KEEPWARM", "第 " + rounds + " 轮 读#"
                        + readsThisRound + "：" + (isTriggerMiss(o)
                                ? "空档 tick（换号未到地板）" : "无帧（" + stageOf(o) + "）"));
            }
            // 拿到有效车况 ⇒ 本轮结束，等轮间地板到点再换号（基线**不刷新**，用户口径）
            if (usable) {
                EventLog.INSTANCE.debug("BLE_KEEPWARM", "第 " + rounds + " 轮结束（用时 "
                        + (System.currentTimeMillis() - roundStart) + "ms，读 " + readsThisRound
                        + " 次）→ 下一轮换号 + 唤醒");
                roundStart = 0L;
            }

            // ---- 对齐到下一个 1 s tick（自排程：读耗时只吃自己那一格，docs/96）----
            if (!sleepToNextTick(now)) {
                stop = "被中断";
                break;
            }
        }
        EventLog.INSTANCE.info("BLE_KEEPWARM", "保温结束（" + stop + "）：共 " + rounds
                + " 轮，其中 age≤" + KEEPWARM_FRESH_SEC + "s 的新鲜帧 " + fresh
                + " 个｜用时 " + (System.currentTimeMillis() - t0) + "ms");
    }

    /**
     * 睡到「本 tick 起点 + 1 s」。自排程对齐（与 `StatusPoller` 的
     * `delay = max(0, 起点+1000−现在)` 同款）：一次读的耗时只吃掉自己那一格，
     * 不会像 `sleep(1000)` 那样把耗时累加进节拍（`docs/96` 实测 1 s 漂成 1.78 s）。
     *
     * @return false = 线程被中断（调用方应退出保温）
     */
    private static boolean sleepToNextTick(long tickStart) {
        long wait = (tickStart + KEEPWARM_TICK_MS) - System.currentTimeMillis();
        if (wait <= 0L) return true;
        try {
            Thread.sleep(wait);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 空档 tick（换号被地板挡回）：这类 `Failed("trigger"/"noTrigger")` 不是故障。 */
    private static boolean isTriggerMiss(FetchOutcome o) {
        return o instanceof FetchOutcome.Failed
                && ("trigger".equals(((FetchOutcome.Failed) o).getStage())
                    || "noTrigger".equals(((FetchOutcome.Failed) o).getStage()));
    }

    /** 取帧结论 → 一行可读的阶段名（只用于日志）。 */
    private static String stageOf(FetchOutcome o) {
        if (o == null) return "exception";
        if (o instanceof FetchOutcome.NoData) return "noData/" + ((FetchOutcome.NoData) o).getCode();
        if (o instanceof FetchOutcome.Rejected) return "rejected/" + ((FetchOutcome.Rejected) o).getCode();
        if (o instanceof FetchOutcome.Failed) return "failed/" + ((FetchOutcome.Failed) o).getStage();
        return "unknown";
    }

    private static String str(Integer v) {
        return v == null ? "null" : String.valueOf(v);
    }

    /** 写基线（**新的一帧覆盖旧的，并把"已消费"复位**）。 */
    private static void store(StatusFrame f) {
        sSpeed = f.getSpeedKmh();
        sPowerGear = f.getPowerGear() == null ? -1 : f.getPowerGear();
        sTimeSec = f.getTimeSec();
        sHave = true;
        sUsed = false;
    }
}
