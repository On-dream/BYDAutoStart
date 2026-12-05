package com.bydhooker.autostart.hook.ble;

import com.bydhooker.autostart.bridge.BridgeContract;
import com.bydhooker.autostart.core.CredentialVault;
import com.bydhooker.autostart.core.EventLog;
import com.bydhooker.autostart.crypto.WatchRequest;
import com.bydhooker.autostart.model.Credential;
import com.bydhooker.autostart.model.StatusFrame;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 车况快照 + 预取（`docs/50` §5ter）—— **4.6.0 起判据是车速，不再是"是否上电"**。
 *
 * 【为什么需要预取】
 * 一次车况查询是**真实 HTTP 往返**（0.2~2.5 s）。如果只在命中那一刻查，每次解锁都要多等
 * 这么久。所以把人还在走近的路上时查出来的车况存下来，命中时直接读缓存：
 * **放行路径零额外延迟，只有真要拦的时候才付查询时间**。
 *
 * 【判据：车速 ≤ 2 km/h 才算静止】
 * 解锁 / 落锁 / 下电都要求静止（用户 2026-12-01 拍板）。车速来自 rt-result 的顶层
 * `speed`（km/h），与车控 App `CarStateGate` 用的同一个字段、同一个阈值。
 *
 * 【数据龄必须分档（用户 2026-12-01 拍板）】
 * `speed` 是**快变量**，`powerGear` 是慢变量。所以"这份速度还能不能用"取决于车是否上电：
 *
 * | 车况 | 数据龄 | 结论 |
 * |---|---|---|
 * | `powerGear != 3`（下电） | **不限** | 可信 —— 下电的车不会动（用户 2026-12-01 拍板） |
 * | `powerGear == 3`（上电） | ≤ 10 s | 可信 |
 * | `powerGear == 3`（上电） | > 10 s | **不可信 → 当未知** |
 * | `powerGear` 缺失 | ≤ 10 s | 可信；否则未知 |
 *
 * 缓存自身的刷新由 `primeIfStale` 每 {@link #COOLDOWN_MS} 拉一次，与"判定是否可用"解耦：
 * 下电的判定可以长期有效，但快照不能几天不更新（车可能早就上电开走了）。
 *
 * 【未知时怎么办（用户拍板）】
 * 解锁 / 落锁**放行**（宁可多执行一次，也不能因为没网把人挡在车外），
 * 但**落锁下电不发**（它是唯一有实际副作用的动作：行驶中关空调会起雾）。
 *
 * 【线程】预取走**独立的单线程池**，绝不复用 `BleLocalExec.EXEC`（那是下发队列，
 * 被一次 2.5 s 的查询占住会把要下发的解锁排在后面 —— 与预取的目的相反）。
 */
public final class BleStatusCache {

    /** 速度判定的三种结论。 */
    public static final int SPEED_UNKNOWN = 0;
    public static final int SPEED_STILL = 1;
    public static final int SPEED_MOVING = 2;

    /** 上电状态下速度可信的最大帧龄（下电不受此限，见类注释）。 */
    private static final long POWERED_MAX_AGE_MS = 10_000L;

    /** 预取冷却：失败后不要每帧重试。帧间隔 5~8 s，20 s 约等于每 3~4 帧一次。 */
    private static final long COOLDOWN_MS = 20_000L;

    /** 单次查询总预算（沿用 2.5 s，绝不把解锁无限期拖住）。 */
    private static final long BUDGET_MS = 2500L;

    private static final int PG_UNKNOWN = Integer.MIN_VALUE;

    private static final ExecutorService PRE = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BYDHK-BLE-STATUS");
        t.setDaemon(true);
        return t;
    });

    private static final AtomicBoolean PRIMING = new AtomicBoolean(false);

    /** 最近一帧的 speed（NaN = 没取到）。 */
    private static volatile double sSpeed = Double.NaN;

    /** 同一帧的 powerGear（决定"数据龄能不能放宽"）。 */
    private static volatile int sPg = PG_UNKNOWN;

    /**
     * 上面两个值所属的**服务端数据时间**（`StatusFrame.timeSec`，epoch 秒）。
     *
     * 4.6.1 起帧龄一律按它算（用户 2026-12-01 拍板）：车况是否可用是"车端采样的新旧"，
     * 本机把帧存下来的时刻并不能说明数据本身有多旧（两次查询之间缓存可能一直被复用）。
     * ⚠️ 2026-12-05 起 `WatchRequest` 在响应缺 `time` 时**置 0**（不再回落本机时刻），
     * 所以 0 是可能出现的 —— 它代表"没有时间锚点"，[#verdictOf] 直接判未知，绝不当新鲜。
     */
    private static volatile long sTimeSec = 0L;

    /** 最近一次**发起**预取的时刻（含失败），用于冷却。 */
    private static volatile long sLastTryTs = 0L;

    private BleStatusCache() {
    }

    /**
     * 尽力预取（**扫描回调线程调用**，只做几次 volatile 读 + 一次 CAS，绝不做 IO/取凭据）。
     *
     * 调用点见 `BleScanHook`：只在"本帧没有命中、状态为 IDLE、且 rssi < enter"时调 ——
     * 命中那一下缓存已经来不及用了，而 TRIGGERED 期间（人在车里/已解锁）也没必要查。
     */
    public static void primeIfStale() {
        long now = System.currentTimeMillis();
        // 【4.7.1】刷新条件从"判定不可用"改成"数据本身超过冷却时间"。
        // 因为下电的判定现在可以长期有效（不受数据龄限制），若还拿"可用"当刷新条件，
        // 缓存会永远不再刷新 —— 车早就上电开走了，我们还拿着几天前的快照说"静止"。
        long dataAgeMs = sTimeSec <= 0L ? Long.MAX_VALUE : (now - sTimeSec * 1000L);
        if (dataAgeMs < COOLDOWN_MS) return;
        if (now - sLastTryTs < COOLDOWN_MS) return;
        if (!PRIMING.compareAndSet(false, true)) return;
        sLastTryTs = now;
        try {
            PRE.execute(() -> {
                try {
                    Credential cred = CredentialVault.INSTANCE.current();
                    if (cred == null) {
                        EventLog.INSTANCE.debug("BLE_PREFETCH", "无凭据，跳过预取");
                        return;
                    }
                    int v = fetchVerdict(cred, "预取");
                    if (v != SPEED_UNKNOWN) {
                        EventLog.INSTANCE.debug("BLE_PREFETCH", "车况基线已刷新|"
                                + (v == SPEED_STILL ? "静止" : "行驶中"));
                    }
                } catch (Throwable t) {
                    EventLog.INSTANCE.debug("BLE_PREFETCH",
                            "预取异常：" + t.getClass().getSimpleName());
                } finally {
                    PRIMING.set(false);
                }
            });
        } catch (Throwable t) {
            PRIMING.set(false);
        }
    }

    /** 只读缓存判速度（**不做 IO**）。 */
    public static int cachedVerdict(long nowMs) {
        return verdictOf(sSpeed, sPg, sTimeSec, nowMs / 1000);
    }

    /** 缓存年龄（ms）；无缓存返回 -1。仅日志用。 */
    public static long ageMs(long nowMs) {
        return sTimeSec == 0L ? -1L : nowMs - sTimeSec * 1000L;
    }

    /**
     * 现场查一次（**只能在执行线程调用**，阻塞 ≤ {@link #BUDGET_MS}），成功时写缓存。
     *
     * @return {@link #SPEED_STILL} / {@link #SPEED_MOVING} / {@link #SPEED_UNKNOWN}
     */
    public static int fetchVerdict(Credential cred, String why) {
        if (cred == null) return SPEED_UNKNOWN;
        try {
            if (WatchRequest.INSTANCE.getStatusSource() == null) {
                // 装配期 initStatusSource 失败（BLE_INIT 里 src=false），此时不必再试
                return SPEED_UNKNOWN;
            }
            StatusFrame f = WatchRequest.INSTANCE.fetchFreshStatus(
                    cred, 2, 800L, BUDGET_MS);
            if (f == null) {
                EventLog.INSTANCE.info("BLE_SPEED_CHECK", why + "：车况查询无结果 → 未知");
                return SPEED_UNKNOWN;
            }
            long nowSec = System.currentTimeMillis() / 1000;
            // 【2026-12-05】time=0（服务端没给时间戳）的帧是"没有时间锚点的数据"，
            // 以前会算出 now-0 ≈ 17 亿秒，日志里写成 serverAge=1796437023s，
            // 还会把 sTimeSec 写成 0 毒化整份缓存。这里直接不采信、不写缓存。
            if (f.getTimeSec() <= 0L) {
                EventLog.INSTANCE.info("BLE_SPEED_CHECK",
                        why + "：车况无时间戳（time=0，车机未上报）→ 未知，不写缓存");
                return SPEED_UNKNOWN;
            }
            long serverAge = nowSec - f.getTimeSec();
            Integer pg = f.getPowerGear();
            Double sp = f.getSpeedKmh();
            int pgVal = pg == null ? PG_UNKNOWN : pg;
            // 写缓存：即使本帧判不出来也存（下一次读缓存可能还在有效期内）
            if (sp != null) {
                sSpeed = sp;
                sPg = pgVal;
                sTimeSec = f.getTimeSec();
            }
            int v = sp == null
                    ? SPEED_UNKNOWN
                    : verdictOf(sp, pgVal, f.getTimeSec(), nowSec);
            EventLog.INSTANCE.info("BLE_SPEED_CHECK", why + "：serverAge=" + serverAge
                    + "s，speed=" + (sp == null ? "缺失" : sp + " km/h")
                    + "，powerGear=" + (pg == null ? "缺失" : String.valueOf(pg)) + " → "
                    + (v == SPEED_STILL ? "静止，放行"
                    : v == SPEED_MOVING ? "行驶中，拒绝" : "未知"));
            return v;
        } catch (Throwable t) {
            EventLog.INSTANCE.warn("BLE_SPEED_CHECK",
                    why + "：车况查询异常 " + t.getClass().getSimpleName() + " → 未知");
            return SPEED_UNKNOWN;
        }
    }

    /**
     * 分档判定：见类注释那张表。
     *
     * 帧龄 = 本机当前时间 − 帧的**服务端数据时间**（`StatusFrame.timeSec`），单位为秒。
     * 4.6.1 起不再用"我们把帧存下来的时刻"（用户 2026-12-01 拍板）：缓存只是同一份车端
     * 采样的副本，用落库时刻算会把"10 分钟前采的、刚被读出来"算成新鲜的。
     *
     * 代价是依赖手机与服务端的时钟一致：偏差会让判定整体偏松或偏紧。校时偏差导致
     * `ageSec < 0` 时按 0 处理（不放宽成未知，否则校时一错就永远判不出）。
     */
    private static int verdictOf(double speed, int pg, long timeSec, long nowSec) {
        if (timeSec <= 0L || Double.isNaN(speed)) return SPEED_UNKNOWN;
        // 【下电：不看数据龄】（用户 2026-12-01 拍板，原话"下电状态不需要考虑数据龄"）
        // 下电的车不会动，快照再旧结论也一样。实测：车休眠时车况根本不上报，
        // 查询只会拿回几十分钟前的同一份快照；再卡 30 s 就等于每次都白查一遍（+1 s）。
        // 风险（已接受）：缓存说下电、实际已上电开走 —— 由 `primeIfStale` 每 20 s 刷新兜底，
        // 车一醒就会取到新的 powerGear。
        if (pg >= 0 && pg != 3) {
            return speed <= BridgeContract.BLE_SPEED_LIMIT_KMH ? SPEED_STILL : SPEED_MOVING;
        }
        // 上电（或 powerGear 未知）：speed 是快变量，只认 10 s 内的数据
        long ageSec = nowSec - timeSec;
        if (ageSec < 0L) ageSec = 0L;   // 校时偏差：按"刚采到"处理，不放宽成未知
        if (ageSec * 1000L > POWERED_MAX_AGE_MS) return SPEED_UNKNOWN;
        return speed <= BridgeContract.BLE_SPEED_LIMIT_KMH ? SPEED_STILL : SPEED_MOVING;
    }

    /** 清缓存（换车 / 关总开关时调）。 */
    public static void clear() {
        sSpeed = Double.NaN;
        sPg = PG_UNKNOWN;
        sTimeSec = 0L;
        sLastTryTs = 0L;
        PRIMING.set(false);
    }

}
