package com.bydhooker.autostart.ble.direct

import com.bydhooker.autostart.ble.BleCalibration
import com.bydhooker.autostart.ble.BleLink
import com.bydhooker.autostart.ble.KeyMaterial
import com.bydhooker.autostart.ble.legacy.LegacyDirectProbe
import com.bydhooker.autostart.ble.legacy.LegacyJni
import com.bydhooker.autostart.ble.legacy.LegacyJniFrames
import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.core.BleConfig
import com.bydhooker.autostart.core.BleHitDetector
import com.bydhooker.autostart.core.CredentialVault
import com.bydhooker.autostart.core.EventLog
import com.bydhooker.autostart.hook.ble.BleAutoLock
import com.bydhooker.autostart.hook.ble.BleEnv
import com.bydhooker.autostart.hook.ble.BleLocalExec

/**
 * legacy 族的 **BLE 靠近解锁 / 离车落锁本地会话**（跑在 `com.xiaomi.bluetooth` 进程内）。
 *
 * 与 [com.bydhooker.autostart.ble.BleSessionManager]（DK 族）同级、二选一：
 * [BleDirect] 按材料族决定用哪个。对外只有 [request] / [warm] / [beginLeaveCheck] /
 * [tick] / [isBusy]。
 *
 * **为什么需要它**：本车云端不给 dk（legacy 族），旧的 `BleDirect` 在第 135 行直接放弃、
 * 回落云端 —— 那条路 12-11 已实测"受理但不执行"。legacy 本地直连在探针页验证成功后
 * （16:53 控车回执 结果=1、门位 0x20/0x29，车真的动了），现在把它接到这条生产入口上。
 *
 * **两条硬约束**（用户 2026-12-13 定）：
 * 1. 只走本地，**BLE 不通不回落云端** —— 由 [BleDirect.onApproach] 恒返回 true 保证；
 * 2. 复用已认证会话：靠近时若链路活着且会话 <45s，直接发帧、跳过 1.8s 握手。
 *
 * **2026-12-13（`docs/110`）新增：预热建连**
 * 认出本车广播就建连（不看 RSSI），认证完停在 WARMING，用连接态 500 ms 的 RSSI 判解锁 ——
 * 多帧也不增加延迟。断连后进冷却（默认 60 s），否则会形成"连 60 s → 断 → 立刻重建"的死循环。
 */
object LegacyNear {

    private const val TAG = "BLE_NEAR"

    @Volatile
    private var probe: LegacyDirectProbe? = null

    /** 最近一次扫描到的**广播地址**（车机用 RPA，10~20s 换一次，必须用最新的）。 */
    @Volatile
    private var address: String? = null

    /** 最近一次会话结束的时刻（`docs/110` §10.1 断连冷却的起点，0 = 从未断过）。 */
    @Volatile
    private var lastClosedAt = 0L

    /** 冷却期跳过的日志最多 10 s 一条，否则一帧一行会把 events.log 的 256 KB 冲掉。 */
    private var lastCoolLogAt = 0L

    /** 「命中未接管」留痕的去重（同一原因 1 分钟一行）。 */
    private var lastSkipWhy = ""
    private var lastSkipAt = 0L

    // ───────────── 本地链路可用性 / 云端兜底重连（6.1.25）─────────────

    /**
     * **当前本地链路是否可直接解锁**（6.1.25 用户口径：只要当前本地链路失效 + 满足阈值就云端兜底）。
     *
     * 可用 = 有活会话 + 已认证 + 链路就绪 + 未超时效 + 相位可直发（WARMING/READY）。
     * 无会话 / 会话失效 / 断开 / 未认证（LINKING/AUTHING/FAIL/IDLE/过期）均算「失效」→ 云端兜底。
     * 注意：正在建连/首次握手（LINKING/AUTHING）也算不可用 —— 命中时不再排队等本地握手，
     * 直接由云端发解锁（随后重置重连次数并本地重连拿车况）。
     */
    fun isLocalUsable(now: Long): Boolean {
        val p = probe ?: return false
        if (p.isDead()) return false
        if (!p.isUsable(now)) return false
        val ph = p.phase
        return ph == LegacyDirectProbe.Phase.WARMING || ph == LegacyDirectProbe.Phase.READY
    }

    /** 排障用：本地链路当前状态摘要（给云端兜底日志说明为什么判失效）。 */
    fun stateBrief(): String {
        val p = probe ?: return "无会话"
        return "phase=" + p.phase + ",authOk=" + p.authOk +
            ",usable=" + isLocalUsable(lastTickNow)
    }

    /**
     * **云端解锁受理后处理本地会话**（6.1.25；6.3.7 改为优先复用）。
     *
     * 按受理瞬间本地相位分流（用户拍板）：
     * - `WARMING` / `READY`（已认证）→ [LegacyDirectProbe.adoptCloudUnlock] 复用现有连接直接进门窗口
     *   （不拆链、不重新握手；状态订阅已在跑）；
     * - `LINK_ONLY`（预热握手失败保持连接）→ **拆旧重建** `Intent.CLOUD`（6.3.11，docs/136：
     *   12-24 15:12 实车证明原连接重启握手无应答、车机 8 s 后 status=19 终止；新连接 1.7 s 通过）；
     * - `AUTHING`（正在握手）→ **拆旧重建** `Intent.CLOUD`（12-19 实证重建握手约 1.6 s）；
     * - 无会话 / FAIL / 冷却 / 其他 → 拆旧重建 `Intent.CLOUD`（原逻辑）。
     */
    fun reconnectAfterCloudUnlock(
        now: Long,
        addr: String?,
        newLink: (String) -> BleLink?,
        windowDeadline: Long = 0L,
    ): Boolean {
        if (!addr.isNullOrEmpty()) address = addr
        val old = probe
        if (old != null && !old.isDead()) {
            when (old.phase) {
                LegacyDirectProbe.Phase.WARMING, LegacyDirectProbe.Phase.READY -> {
                    if (old.adoptCloudUnlock(now, windowDeadline)) {
                        EventLog.info(
                            TAG,
                            "云端解锁已受理 → 复用已认证本地会话（不拆链）|addr=" +
                                (address ?: "-") + "|phase=" + old.phase,
                        )
                        return true
                    }
                }
                LegacyDirectProbe.Phase.LINK_ONLY -> {
                    // 6.3.11（docs/136）：12-24 15:12 实车——LINK_ONLY 原连接重启握手无任何应答，
                    // 车机 8 s 后 status=19 对端终止；随后新建连接 1.7 s 握手通过。
                    // 旧连接已不可信 ⇒ 与 AUTHING 同路：拆旧重建 Intent.CLOUD。
                    EventLog.info(
                        TAG,
                        "云端解锁已受理 → LINK_ONLY 原连接不可信 → 拆旧重建 intent=CLOUD|addr=" +
                            (address ?: "-"),
                    )
                }
                LegacyDirectProbe.Phase.AUTHING -> {
                    EventLog.info(
                        TAG,
                        "云端解锁已受理 → 正在握手（AUTHING）→ 拆旧重建 intent=CLOUD|addr=" +
                            (address ?: "-"),
                    )
                }
                else -> Unit
            }
        }
        val prev = probe
        if (prev != null) {
            remember(prev)
            try {
                prev.detach()
            } catch (_: Throwable) {
            }
            probe = null
        }
        // 重置「可重试连接的次数」：冷却起点清零；新探针的握手重试/133 重连计数天然为 0。
        lastClosedAt = 0L
        val m1 = ConfigStore.bleAutoPower &&
            ConfigStore.blePowerMode.equals("M1", ignoreCase = true)
        val p = connect(now, address, newLink, LegacyDirectProbe.Intent.CLOUD, windowDeadline) ?: return false
        EventLog.info(
            TAG,
            "云端解锁已受理 → 拆旧重建本地会话（只负责获取车门状态）|addr=" +
                (address ?: "-") + "|retries=0/relink=0|intent=CLOUD" +
                (if (m1 && windowDeadline > 0L) "|门窗口计时自受理起 " +
                    ((windowDeadline - now).coerceAtLeast(0L) / 1000) + "s" else ""),
        )
        return p.phase == LegacyDirectProbe.Phase.LINKING
    }

    // ───────────── 云端兜底解锁后的本地闭环（门位/电源获取；pending 状态 6.1.32 起在 BleFlow）─────────────

    /** 是否已有活着的本地会话（pending 重连前判，避免冲掉正在建链/认证的会话）。 */
    fun hasActiveSession(): Boolean = probe?.let { !it.isDead() } ?: false

    /** 云端兜底重连是否已认证进入门窗口（phase==UNLOCKED）。 */
    fun isUnlockedPhase(): Boolean = probe?.phase == LegacyDirectProbe.Phase.UNLOCKED

    /**
     * 门窗口到期：拆掉未完成的本地重连会话（phase 非 IDLE/FAIL）。
     * @return 被拆会话的阶段名；null = 没有需要拆的
     */
    fun abandonPendingSession(now: Long): String? {
        val cur = probe ?: return null
        val ph = cur.phase
        if (ph == LegacyDirectProbe.Phase.IDLE || ph == LegacyDirectProbe.Phase.FAIL) return null
        remember(cur)
        try {
            cur.detach()
        } catch (_: Throwable) {
        }
        if (probe === cur) probe = null
        return ph.name
    }

    /** M2 云端兜底：云端上电已发出的时刻（elapsedRealtime；0=无），会话未建好时先记下。 */
    @Volatile
    private var pendingCloudPowerAt = 0L

    /** 云端上电已发出（M2 云端兜底）→ 交给重连后的本地探针复核 powerGear==3。 */
    fun onCloudPowerSent(now: Long, why: String) {
        val p = probe
        if (p == null) {
            pendingCloudPowerAt = now
            EventLog.info(TAG, "云端上电已发出（M2 云端兜底）→ 等本地重连会话建立后复核 powerGear=3|" + why)
            return
        }
        p.markCloudPowerSent(now)
        EventLog.info(TAG, "云端上电已发出（M2 云端兜底）→ 本地复核 powerGear=3|" + why)
    }

    /** 云端上电未受理/失败（M2 云端兜底）。 */
    fun onCloudPowerFailed(why: String) {
        pendingCloudPowerAt = 0L
        probe?.clearCloudPowerSent(why)
    }

    /** 云端兜底解锁已受理、自动上电未开：拆掉可能还在重试的旧会话（无门窗口/无本地车况需求）。 */
    fun dropLocalAfterCloudUnlock(why: String) {
        val old = probe
        if (old != null) {
            remember(old)
            try {
                old.detach()
            } catch (_: Throwable) {
            }
            probe = null
        }
        pendingCloudPowerAt = 0L
        EventLog.info(TAG, "云端兜底解锁已受理（自动上电未开）→ 拆旧会话、不重连|" + why)
    }

    private var loggedBuild = false

    init {
        // ── 会话内夜豁免（用户 2026-12-14 口径）──
        //
        // 注册"我还有没有活着的会话"给状态机：`BleConfig.shouldJudge` 与
        // `BleScanPolicyHook.isAllowScan` 共用这一个判据，避免"续扫了但不判"的半截状态。
        // 不另设布尔锁存 —— 会话被回收 / 落锁后探针自然返回 false，也就是"会话结束即复位"。
        BleHitDetector.registerSessionProbe {
            val p = probe ?: return@registerSessionProbe false
            !p.isDead()
        }
    }

    // ───────────── 会话生命周期 ─────────────

    /**
     * 请求一个控车动作（靠近命中 / 离车落锁 / 探针都走这里）。
     *
     * @param cmd `BleFrameCodec.Cmd.UNLOCK` / `LOCK`
     * @param addr 本次命中帧的广播地址（新建链时必需）
     * @param newLink 由 [BleDirect] 提供（它持有 Context 与 adapter）
     * @return true = 已受理（已发出/已排队）；false = 建链条件不足
     */
    fun request(cmd: Int, now: Long, addr: String?, newLink: (String) -> BleLink?): Boolean {
        if (!addr.isNullOrEmpty()) address = addr

        // 先把现有会话用到底：认证过就直接发，握手途中就排队（认证通过自动补发）。
        val old = probe
        if (old != null) {
            if (old.request(cmd, now)) return true
            // 只可能是 FAIL / IDLE（链路已断或从未建起）→ 关掉重建
            remember(old)
            try {
                old.detach()
            } catch (_: Throwable) {
            }
            probe = null
        }

        val p = connect(now, address, newLink, LegacyDirectProbe.Intent.COMMAND) ?: return false
        return p.request(cmd, now)
    }

    /**
     * **预热建连**（`docs/110` §4.1）：认出本车广播就建连，不看 RSSI。
     *
     * @return true = 本次真的发起了建连（用于日志）；已有会话 / 冷却中 / 材料不足 → false
     */
    fun warm(now: Long, addr: String?, newLink: (String) -> BleLink?): Boolean {
        if (!addr.isNullOrEmpty()) address = addr
        val cur = probe
        if (cur != null) {
            // 已有会话（不管在哪个相位）就不重建：车机单连接，重来会冲掉正在进行的会话
            if (!cur.isDead()) return false
            remember(cur)
            try {
                cur.detach()
            } catch (_: Throwable) {
            }
            probe = null
        }
        val p = connect(now, address, newLink, LegacyDirectProbe.Intent.WARM) ?: return false
        EventLog.info(TAG, "WARMING 建连|addr=" + (address ?: "-") + cooldownNote(now))
        return p.phase == LegacyDirectProbe.Phase.LINKING
    }

    /**
     * **离开确认**（`docs/110` §5.1）：广播帧跌破 A 时调用。
     *
     * - 会话活着 ⇒ 直接切到 LEAVE_CHECK（不再重新建连，省 1 秒）；
     * - 会话没了 ⇒ 按 [LegacyDirectProbe.Intent.LEAVE] 建一条（**受冷却约束**）。
     */
    fun beginLeaveCheck(now: Long, addr: String?, newLink: (String) -> BleLink?): Boolean {
        if (!addr.isNullOrEmpty()) address = addr
        val cur = probe
        if (cur != null && !cur.isDead()) {
            if (cur.beginLeaveCheck(now)) {
                EventLog.info(TAG, "离开确认 → 复用现有会话进入 LEAVE_CHECK|addr=" + (address ?: "-"))
                return true
            }
            return false
        }
        if (cur != null) {
            remember(cur)
            try {
                cur.detach()
            } catch (_: Throwable) {
            }
            probe = null
        }
        val p = connect(now, address, newLink, LegacyDirectProbe.Intent.LEAVE) ?: return false
        EventLog.info(TAG, "离开确认建连|addr=" + (address ?: "-") + cooldownNote(now))
        // 6.4.9（docs/150）：建链没发出去（phase=FAIL）要如实返回 false → 上层回退广播态判定
        return p.phase == LegacyDirectProbe.Phase.LINKING
    }

    /** 6.1.30：离开落锁链入口（下电 → 等本地 powerGear=1 → 落锁 → 关窗；岛/回执在链内处理）。 */
    fun startLeaveLock(now: Long, wantOff: Boolean): Boolean {
        val p = probe ?: return false
        if (p.isDead()) return false
        return p.startLeaveLock(now, wantOff)
    }

    /**
     * 时钟驱动（由 [BleDirect] 的 ticker 每 250ms 调一次）。
     * 必须持续调用：握手超时重试、133 重连、控车观察窗、**连接态 RSSI 轮询**、窗口到点都靠它。
     */
    fun tick(now: Long) {
        lastTickNow = now
        try {
            val p = probe ?: return
            p.tick(now)
            if (probe !== p) return
            // 会话彻底死了就回收并记冷却起点 —— 不在 onClosed 里做，是因为那时可能还在重连退避。
            if (p.isDead()) {
                val fromLinkOnly = p.endedFromLinkOnly
                if (!fromLinkOnly) remember(p)
                // 6.4.9（docs/150）：会话没能拿到连接态 RSSI 就结束（建链失败/被回收）→ 离开确认回退广播判定
                try {
                    com.bydhooker.autostart.hook.ble.LeaveExitFallback.onLeaveUnavailable(
                        "本地会话结束未取得连接态 RSSI（phase=" + p.phase + "）",
                    )
                } catch (_: Throwable) {
                }
                p.detach()
                probe = null
                EventLog.info(
                    TAG,
                    if (fromLinkOnly) {
                        "会话回收|phase=" + p.phase + "|LINK_ONLY 结束（由预热抑制接管，不记断连冷却）"
                    } else {
                        "会话回收|phase=" + p.phase + "|进入断连冷却"
                    },
                )
            }
        } catch (t: Throwable) {
            EventLog.error(TAG, "tick 异常：" + t.javaClass.simpleName + "|" + t.message)
        }
    }

    /** 会话是否还在忙（ticker 据此决定继续跑还是停）。 */
    fun isBusy(): Boolean = when (probe?.phase) {
        LegacyDirectProbe.Phase.LINKING,
        LegacyDirectProbe.Phase.AUTHING,
        LegacyDirectProbe.Phase.ACTING,
        LegacyDirectProbe.Phase.WARMING,
        LegacyDirectProbe.Phase.UNLOCKED,
        LegacyDirectProbe.Phase.LEAVE_CHECK,
        LegacyDirectProbe.Phase.LINK_ONLY,
        -> true

        else -> false
    }

    /** 6.3.12：最近一次广播地址（FamilyPort.currentAddress 用）。 */
    fun currentAddress(): String? = address

    /** 6.3.12：连接态 RSSI 命中可接受的相位（与 handleLinkSignal 的 canHit 同口径）。 */
    fun canHitByLink(): Boolean {
        val p = probe ?: return false
        return when (p.phase) {
            LegacyDirectProbe.Phase.WARMING,
            LegacyDirectProbe.Phase.READY,
            LegacyDirectProbe.Phase.AUTHING,
            LegacyDirectProbe.Phase.LINK_ONLY,
            -> true
            else -> false
        }
    }

    /** 当前相位（null = 无会话）。排障/日志用。 */
    fun phase(): LegacyDirectProbe.Phase? = probe?.phase

    /** 会话是否可用（链路活 + 已认证 + 未超时效）。 */
    fun isUsable(now: Long): Boolean = try {
        probe?.isUsable(now) ?: false
    } catch (_: Throwable) {
        false
    }

    /** 排障用快照。 */
    fun describe(): String = try {
        val p = probe ?: return "无会话"
        "phase=" + p.phase + " addr=" + (address ?: "-") +
            " authOk=" + p.authOk + " pwd=" + p.currentPwd.length + " 字符" +
            " 档位=" + p.lastGearState + "/电源=" + p.lastPowerGear +
            " 链路RSSI=" + (if (p.lastLinkRssi == Int.MIN_VALUE) "-" else p.lastLinkRssi.toString()) +
            " 门=" + p.driverDoorOpen(lastTickNow) +
            " 冷却=" + cooldownNote(lastTickNow)
    } catch (t: Throwable) {
        "描述异常：" + t.javaClass.simpleName
    }

    private var lastTickNow = 0L

    /**
     * 档位态（-1=未知；1P 2R 3N 4D），来自订阅的状态帧，带新鲜度（超 30s 当未知）。
     *
     * 这是 [BleDirect] 解锁闸门的输入端 —— 本地实时，替代原来"车速 > 2km/h"那条云端判据。
     */
    fun gearState(now: Long): Int = try {
        probe?.gearStateFresh(now) ?: -1
    } catch (_: Throwable) {
        -1
    }

    /** 电源挡位（-1=未知；3=已上电）。 */
    fun powerGear(now: Long): Int = try {
        probe?.powerGearFresh(now) ?: -1
    } catch (_: Throwable) {
        -1
    }

    /** 主驾门位（null = 未知），读状态帧缓存。 */
    fun doorOpen(now: Long): Boolean? = try {
        probe?.driverDoorOpen(now)
    } catch (_: Throwable) {
        null
    }

    /** 会话已断开时清干净，避免下一次命中复用死链路。 */
    fun reset() {
        try {
            probe?.detach()
        } catch (_: Throwable) {
        }
        probe = null
        pendingCloudPowerAt = 0L
    }

    // ───────────── 连接态信号（`docs/110` §6.2）─────────────

    /**
     * 一条**成功的连接态 RSSI** ⇒ 等价于"收到一帧信号"。
     *
     * 状态机是**墙钟**（`currentTimeMillis`，与 `BleScanHook` 一致），探针是 `elapsedRealtime`，
     * 所以时刻在这里现取，不能把探针的 `at` 传进去（混用会把断帧计时算成负数）。
     *
     * 【顺序（2026-12-14 改）】**先判守卫，再喂信号**。
     *
     * 原来的写法是：`onSignal()` 先跑（命中就把状态推到 `TRIGGERED`），再判
     * `probe == null` / 相位。守卫一 return，后果三连：
     * 状态机说"这趟已解锁"、解锁动作没做、落锁会话也没建（`sUnlockedAtMs=0`）、
     * 而且**一行日志都没有** —— 07:53 那次通勤就是这样查了两小时。
     * 现在：会话没了直接返回（本来就无信号可喂）；相位不该解锁时传 `allowHit=false`，
     * 只续命不推进，并留一行"命中未接管"。
     *
     * ★ 6.1.28（12-17 20:35 实证）：**AUTHING 也允许命中**。休眠车机每次预热都会卡在
     * 握手超时重试（3 轮约 30 s，6.2.6 起单次 9 s），期间车机停播广播、只剩连接态 RSSI（每 500 ms 一喂且
     * 往往已 ≥ enter，日志 20:35:48 -82 / 20:35:49 -79 / 20:35:51 -74…）。原来 `canHit`
     * 只认 WARMING/READY，这些达标信号全被吞掉 → 不产生命中事件 → `BleDirect.onApproach`
     * 里的「本地链路失效 → 云端兜底解锁」（6.1.25，AUTHING 本就算失效）永远执行不到。
     * 现在 AUTHING 期达标的连接态信号也推进状态机：连 2 帧命中后走同一套门禁，
     * `isLocalUsable()` 对 AUTHING 返回 false → 云端发 OPENDOOR 唤醒车机；
     * 低于 enter 的帧仍由 `onSignal` 的阈值判断挡掉（不满足阈值不兜底）。
     */
    private fun handleLinkSignal(rssi: Int) {
        try {
            val p = probe
            if (p == null) {
                // 探针已被回收：链路回调可能还在路上（Binder 线程），没有会话可喂信号。
                noteHitSkip("会话已回收", rssi)
                return
            }
            val phase = p.phase
            // 6.1.28：AUTHING 也放行（见方法注释）；LINKING/ACTING/FAIL 等相位仍不接管。
            // 6.3.7：LINK_ONLY（预热握手失败保持连接仅取 RSSI）同样放行 —— 命中改走云端解锁。
            val canHit = phase == LegacyDirectProbe.Phase.WARMING ||
                phase == LegacyDirectProbe.Phase.READY ||
                phase == LegacyDirectProbe.Phase.AUTHING ||
                phase == LegacyDirectProbe.Phase.LINK_ONLY
            if (!canHit) noteHitSkip("相位=" + phase, rssi)

            val nowWall = System.currentTimeMillis()
            val screenOn = BleEnv.screenOn()
            val enter = BleConfig.enterFor(screenOn)
            val judge = BleConfig.shouldJudge(screenOn)
            // `allowHit=false`：仍刷新 lastFrameTs（20 s 无信号兜底靠它），只是不推进判定
            val v = BleHitDetector.onSignal(
                nowWall, rssi, BleHitDetector.Src.LINK, enter, judge, canHit,
            )
            if (!v.hit) return
            EventLog.info(
                TAG,
                "达解锁条件|连接口径 rssi=" + rssi + "|enter=" + enter + "|phase=" + phase,
            )
            // 复用生产入口的闸门（上电状态 / 车速）与落锁会话建立，避免两套判据分叉。
            val accepted = BleLocalExec.onHit(nowWall, address)
            if (accepted) {
                BleAutoLock.onUnlocked()
            } else {
                EventLog.warn(TAG, "命中但本地未接管（见上一条 BLE_DIRECT）→ 保留落锁会话")
                BleAutoLock.onUnlockWithheld()
                // 指令没出网卡 ⇒ 回滚 TRIGGERED（6.1.9，docs/111 §16），
                // 否则会话一直连着（信号只续命）就再也不判解锁了。
                try {
                    com.bydhooker.autostart.core.BleHitDetector.onUnlockNotSent()
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            EventLog.error(TAG, "连接态信号处理异常：" + t.javaClass.simpleName + "|" + t.message)
        }
    }

    /**
     * 「连接态命中了，但这一帧不接管」的留痕（同一原因 1 分钟最多一行）。
     *
     * 【为什么要它】这条分支以前**完全静默** —— 查"为什么不解锁"时日志里什么都没有，
     * 只能靠 `state=TRIGGERED` 去猜。任何"本该有动作却没有"的分支都必须自己说出来。
     */
    private fun noteHitSkip(why: String, rssi: Int) {
        val now = System.currentTimeMillis()
        if (why == lastSkipWhy && now - lastSkipAt < 60_000L) return
        lastSkipWhy = why
        lastSkipAt = now
        EventLog.info(TAG, "连接态信号未接管|" + why + "|rssi=" + rssi + "（同类 1 分钟内只记一次）")
    }

    // ───────────── 内部 ─────────────

    /** 建一条新会话（含材料/so/冷却校验）。返回 null = 条件不足。 */
    private fun connect(
        now: Long,
        addr: String?,
        newLink: (String) -> BleLink?,
        intent: LegacyDirectProbe.Intent,
        cloudWindowDeadline: Long = 0L,
    ): LegacyDirectProbe? {
        // 冷却只约束"主动断开之后要不要**主动**重建"（预热 / 离开确认），不影响两件事：
        //  · 从没连过的首次建连（lastClosedAt=0）；
        //  · **真正命中**（Intent.COMMAND）与**云端兜底解锁后的重连**（Intent.CLOUD，6.1.25）——
        //    人已经走到车边要解锁/云端刚发完解锁，这时为了"防循环"而拒绝建连，
        //    代价是把人锁在车外或拿不到门位。冷却永远不该挡这两条。
        if (intent != LegacyDirectProbe.Intent.COMMAND &&
            intent != LegacyDirectProbe.Intent.CLOUD &&
            lastClosedAt > 0 && now - lastClosedAt < cooldownMs()
        ) {
            if (now - lastCoolLogAt > 10_000L) {
                lastCoolLogAt = now
                EventLog.info(
                    TAG,
                    "断连冷却中（还剩 " + ((cooldownMs() - (now - lastClosedAt)) / 1000) +
                        "s）→ 暂不建连|intent=" + intent + cooldownNote(now),
                )
            }
            return null
        }
        val a = addr ?: address
        if (a.isNullOrEmpty()) {
            EventLog.warn(TAG, "还没有广播地址（未收到过车机扫描帧）→ 无法本地建链")
            return null
        }
        val m = KeyMaterial.parse(ConfigStore.bleDirectMaterial)
        if (m == null || m.pwd.isNullOrEmpty()) {
            EventLog.warn(TAG, "材料缺 pwd（legacy 族的必要项）→ 无法本地建链")
            return null
        }
        // so 必须在造帧前加载好：6.1.13 起已删软件兜底（车机不认），so 不可用即握手必败。
        if (!LegacyJni.warmUp()) {
            EventLog.warn(TAG, "原厂造帧库加载失败：" + LegacyJni.error + " → 无法本地建链")
            return null
        }

        val pwd = m.pwd.trim()
        // 6.1.20：已删除硬编码手机号兜底 —— uid11 只认材料手机号 / 授权号 / 本地凭据；
        // 三处都没有就判材料不足、不建链（不再静默用某个固定号码去握手）。
        val (phone, phoneSrc) = resolveUid11(m) ?: run {
            EventLog.warn(
                TAG,
                "uid11 来源缺失（材料手机号 / 授权号 / 本地凭据均无 11 位纯数字号）→ 无法本地建链",
            )
            return null
        }
        val frames = LegacyJniFrames(
            uid11 = phone,
            pwd = pwd,
            keyNo = m.keyNo,
            dkHex = m.dkHex,
            log = { line -> EventLog.debug(TAG, line) },
        )
        // 6.1.24（用户口径）：删除预热建连前的云端唤醒（6.1.23 的 wakeBeforeWarm 已移除）——
        // 12-16 18:55 实证：预热前 remoteAwakeRequest 返回 code=0 但车机仍 0 通知，白打一发；
        // 改为「预热发现车机无验证应答 → 满足解锁阈值时由云端直接兜底解锁」（BleDirect.onApproach）。
        val link = newLink(a)
        if (link == null) {
            EventLog.warn(TAG, "建链对象创建失败|addr=$a")
            return null
        }
        val p = LegacyDirectProbe(
            frames = frames,
            framesReport = { frames.summary() },
            log = { line -> EventLog.debug(TAG, line) },
        )
        // 车机 133 断开后同连接重连（旧 GATT client 必须丢弃，所以用同一个建链工厂）
        p.relink = { newLink(address ?: a) }
        p.calib = calib()
        p.onLinkSignal = { rssi -> handleLinkSignal(rssi) }
        // 生产链自动行为（6.1.11 常驻离开检查 / 6.1.12 下电后关窗）只在生产链开；
        // 探针页不开 —— 诊断工具不该自己锁车、关窗。
        p.prodAuto = true
        // 6.3.7：LINK_ONLY 结束（超时/踢链）且云端未受理 → 进入预热抑制（直到 rssi≥enter 或 20s 无帧）
        p.onLinkOnlyEnded = { why ->
            try {
                com.bydhooker.autostart.ble.flow.BleFlow.suppressWarm(why)
            } catch (t: Throwable) {
                EventLog.warn(TAG, "预热抑制回调异常：" + t.javaClass.simpleName)
            }
        }
        // 判离开时链路断了 ⇒ 本地发不出帧，交给云端落锁 + 复核（`docs/110` §5.3）
        p.onLeaveLinkLost = { why ->
            try {
                BleLocalExec.lockViaCloud(why)
            } catch (t: Throwable) {
                EventLog.warn(TAG, "云端兜底投递失败：" + t.javaClass.simpleName)
            }
        }
        // 解锁最终没发出（认证失败/作废/写失败）⇒ 回滚命中状态（6.1.9，docs/111 §16）
        p.onUnlockAbandoned = { _ ->
            try {
                com.bydhooker.autostart.core.BleHitDetector.onUnlockNotSent()
            } catch (_: Throwable) {
            }
            // ★ 6.1.23（docs/111 §30）：解锁没发出 ⇒ 这次"命中会话"是幽灵，连 BleAutoLock 的
            //   落锁会话/60s 抑制窗一起清掉。否则人走远后抑制窗结束 + 断帧 20s 会去云端发
            //   LOCKDOOR，复核旧车况失败再弹 LOCK_FAIL（12-16 15:16 实证：根本没解锁却触发上锁）。
            try {
                BleAutoLock.reset()
            } catch (_: Throwable) {
            }
        }
        val enter = BleConfig.enterFor(BleEnv.screenOn())
        // ★ 2026-12-14（docs/111 §13）：上电**只走云端** `RUNENGINENODRIVE`。
        //   本地 0x02 / 开空调两条路都已实测/源码否掉（qinl 3.24.18「legacy 车机不认 0x02」+
        //   12:28 实车无回执 + qinl 对 legacy 也把拉门上电整体改道云端），云端是唯一通道。
        //   探针页的手动按钮仍发本地帧（那是诊断工具，不受此影响）。
        p.onPowerRequest = { why, done ->
            try {
                BleLocalExec.cloudPowerOn(why, done)
            } catch (t: Throwable) {
                EventLog.warn(TAG, "云端上电投递异常：" + t.javaClass.simpleName)
                try {
                    done.accept(false)
                } catch (_: Throwable) {
                }
            }
        }
        p.attach(
            link,
            LegacyDirectProbe.Config(
                phone = phone,
                pwd = pwd,
                doorWindowMs = doorWindowMs(),
                leaveB = BleConfig.leaveBFor(enter),
            ),
            now,
            intent,
        )
        probe = p
        // 6.1.30：M1 云端兜底门窗口以「云端解锁受理时刻」为起点（岛 OPEN 已在受理时发出）
        if (intent == LegacyDirectProbe.Intent.CLOUD && cloudWindowDeadline > 0L) {
            p.setCloudWindowDeadline(cloudWindowDeadline)
        }
        // 6.1.25：M2 云端兜底时云端上电可能先于重连会话建立发出 → 补交给新探针（认证后复核 powerGear）。
        if (intent == LegacyDirectProbe.Intent.CLOUD) {
            val cps = pendingCloudPowerAt
            if (cps > 0L) {
                pendingCloudPowerAt = 0L
                p.markCloudPowerSent(cps)
            }
        }
        // 这一行只在"本来会被夜间拦下"的会话里出现一次，便于实车判读。
        if (BleConfig.nightBlocked()) {
            EventLog.info(
                TAG,
                "夜间未开「夜间可用」→ 本会话已开始，会话期间继续判定与续扫" +
                    "（锁车/会话结束后复位）",
            )
        }
        if (!loggedBuild) {
            loggedBuild = true
            EventLog.info(
                TAG,
                "legacy 本地会话建立|addr=" + a + "|uid11 来源=" + phoneSrc +
                    "|pwd=" + pwd.length + " 字符|intent=" + intent,
            )
        }
        return p
    }

    /** 记一次断开的时刻（冷却起点）；只在比已知的更新时才覆盖。 */
    private fun remember(p: LegacyDirectProbe) {
        val at = p.closedAt
        if (at > lastClosedAt) lastClosedAt = at
    }

    private fun cooldownMs(): Long {
        // 6.3.1（docs/126）：断连冷却去滑块、固定默认 60 s（不再读 ConfigStore 旧配置值）
        return BridgeContract.DEF_BLE_WARM_COOLDOWN_SEC * 1000L
    }

    private fun cooldownNote(now: Long): String {
        if (lastClosedAt <= 0L) return ""
        val cd = cooldownMs()
        if (cd <= 0L) return "（冷却已关）"
        val since = (now - lastClosedAt) / 1000
        return "（距上次断开 " + since + "s，冷却 " + (cd / 1000) + "s）"
    }

    /**
     * 解锁后等待开门的窗口时长（`docs/110` §4.4）。
     *
     * ★ 6.1.16：接**设置页「等待窗口」滑块**（`ConfigStore.windowSeconds`，10~120 s、
     *   10 s 一档）—— 以前读的是没人调的 `bleDoorWindow`（恒 60 s），设置页改了窗口期
     *   直连这边不跟着变，用户看到的「等待窗口」和实际门窗口两张皮。
     *   同一份 windowSeconds 还喂：岛 S0 倒计时（IslandEvent.K_WINDOW）、
     *   云端 WindowManager、离开抑制窗口（BleConfig.lockQuietMs），口径统一。
     */
    private fun doorWindowMs(): Long {
        val sec = ConfigStore.windowSeconds.coerceIn(10, 300)
        return sec * 1000L
    }

    private fun calib(): BleCalibration {
        val text = ConfigStore.bleDirectCalib
        return if (text.isBlank()) BleCalibration.DEFAULT else BleCalibration.parse(text)
    }

    /**
     * uid11：材料手机号 → 授权号（11 位纯数字）→ 本地凭据 identifier。
     *
     * 6.1.20：不再有硬编码手机号兜底；三处都没有返回 null（由调用方判材料不足）。
     * 因为车机只认"它认识的手机号"（12-11 实测：传 "10" → 结果 48）。
     */
    private fun resolveUid11(m: KeyMaterial): Pair<String, String>? {
        m.phone?.takeIf { it.isNotEmpty() }?.let { return it to "材料" }
        m.authNumber?.takeIf { it.length == 11 && it.all { c -> c in '0'..'9' } }
            ?.let { return it to "授权号" }
        try {
            CredentialVault.peek()?.identifier
                ?.takeIf { it.length == 11 && it.all { c -> c in '0'..'9' } }
                ?.let { return it to "凭据" }
        } catch (_: Throwable) {
        }
        return null
    }
}
