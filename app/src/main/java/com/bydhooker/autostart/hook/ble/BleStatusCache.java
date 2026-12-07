package com.bydhooker.autostart.hook.ble;

import com.bydhooker.autostart.bridge.BridgeContract;
import com.bydhooker.autostart.core.BleConfig;
import com.bydhooker.autostart.core.CredentialVault;
import com.bydhooker.autostart.core.EventLog;
import com.bydhooker.autostart.core.WakeGate;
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

    private static final ExecutorService PRE = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BYDHK-BLE-STATUS");
        t.setDaemon(true);
        return t;
    });

    private static final AtomicBoolean PRIMING = new AtomicBoolean(false);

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
        if (sHave && !sUsed) return;
        // D9：夜间且未开「夜间可用」⇒ 不为一个不会发生的解锁去发云端请求
        if (BleConfig.INSTANCE.nightBlocked()) return;
        long now = System.currentTimeMillis();
        if (now - sLastTryTs < PREWARM_RETRY_COOLDOWN_MS) return;
        if (!PRIMING.compareAndSet(false, true)) return;
        sLastTryTs = now;
        try {
            PRE.execute(BleStatusCache::prewarmSession);
        } catch (Throwable t) {
            PRIMING.set(false);
        }
    }

    /** 预热会话本体（跑在 [PRE] 线程）。 */
    private static void prewarmSession() {
        long t0 = System.currentTimeMillis();
        long deadline = t0 + BridgeContract.PREWARM_BUDGET_MS;
        int reads = 0;
        int rotations = 0;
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

    /** 写基线（**新的一帧覆盖旧的，并把"已消费"复位**）。 */
    private static void store(StatusFrame f) {
        sSpeed = f.getSpeedKmh();
        sPowerGear = f.getPowerGear() == null ? -1 : f.getPowerGear();
        sTimeSec = f.getTimeSec();
        sHave = true;
        sUsed = false;
    }
}
