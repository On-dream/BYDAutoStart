package com.bydhooker.autostart.ble.direct

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.bydhooker.autostart.ble.BleCalibration
import com.bydhooker.autostart.ble.BleFrameCodec
import com.bydhooker.autostart.ble.BleLink
import com.bydhooker.autostart.ble.KeyMaterial
import com.bydhooker.autostart.ble.BleSessionManager
import com.bydhooker.autostart.ble.android.BleLinkAndroid
import com.bydhooker.autostart.ble.flow.BleFlow
import com.bydhooker.autostart.ble.flow.DkPort
import com.bydhooker.autostart.ble.flow.LegacyPort
import com.bydhooker.autostart.ble.legacy.LegacyDirectProbe
import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.core.BleHitDetector
import com.bydhooker.autostart.core.EventLog
import com.bydhooker.autostart.hook.ble.BleStatusCache

/**
 * BLE 本地直连的**适配器**：把现有 hook 入口（`BleLocalExec.onHit` / `onLeaveCar`）
 * 接到 [BleSessionManager] 上。
 *
 * 设计原则（这一层唯一存在的理由就是"可关、可退"）：
 *
 * 1. **默认关闭**。`[KEY_ENABLED]` 不为 true 时，任何入口都返回 false，
 *    调用方原样走云端路径 —— 也就是"装上这版 APK 行为零变化"。
 * 2. **没有钥匙材料就不接管**。材料（dk / keyNo）取不到时同样返回 false 并记一行日志，
 *    绝不出现"开关打开了但从没动作"的沉默失败。
 * 3. **不吞异常**。所有入口 body 都包 try/catch —— 这里跑在**车机蓝牙进程**里，
 *    一个未捕获异常会连蓝牙一起带走。
 * 4. **自己驱动时钟**。会话层是"事件 + tick"，不含线程；tick 由这里的 HandlerThread 发，
 *    会话结束后停止（不做常连、不常驻耗电）。
 */
object BleDirect {

    private const val TAG = "BLE_DIRECT"
    private const val TICK_MS = 250L

    // ───────────── 配置键（设置页/探针页写入；键名集中在这里，避免散落） ─────────────
    //
    // ⚠ 6.1.2（用户口径）：`KEY_ENABLED`（"bleDirect"）**已删除**。
    // 本地直连不再是"可选接管"，它就是 BLE 方案的实现：随 `bleEnabled` 总开关生效。
    // 这样探针卡片（已隐藏）就没有能力关掉模块的基础功能。
    const val KEY_DK = "bleDirectDk"
    const val KEY_KEYNO = "bleDirectKeyNo"
    const val KEY_KEYNO_ALT = "bleDirectKeyNoAlt"
    const val KEY_CALIB = "bleDirectCalib"

    private var prefs: SharedPreferences? = null
    private var contextProvider: (() -> Context?)? = null

    /**
     * 让 BT 侧先把配置同步进来（`BleLocalExec.refreshIfStale()`）。
     *
     * 【为什么需要】本进程的 remote prefs 是"只读镜像 + 增量 diff"，实测会僵死十几小时；
     * 真正新鲜的那份在 `ble_cfg.txt` / [ConfigStore] 里。所以每次入口前先让 BT 侧按
     * rev 规则同步一次，再读 [ConfigStore] —— 直接读 prefs 会拿到上上次的开关。
     */
    private var configRefresher: Runnable? = null

    private var mgr: BleSessionManager? = null
    private var mgrSignature: String? = null
    private var dkPort: DkPort? = null
    private var lastAddress: String? = null

    /** 6.1.31：legacy 端口只建一次（转发 LegacyNear，行为零变化）。 */
    private val legacyPort: LegacyPort by lazy { LegacyPort({ a -> openLink(a) }) }

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var ticking = false

    private var loggedNoMaterial = false

    private val clock: Long get() = SystemClock.elapsedRealtime()

    /** 是否真正接管（开关已开 + 材料齐）。供入口判断，也是探针页的绿灯之一。 */
    @Volatile
    private var active = false

    /**
     * 本车走的是 legacy 族（云端不给 dk）→ 用 [LegacyNear]，而不是 DK 的 [BleSessionManager]。
     *
     * 2026-12-13 新增：12-11 探针页实测 legacy 本地直连可执行（控车回执 结果=1、
     * 门位 0x20/0x29，车真的动了），现在接到生产入口。
     */
    @Volatile
    private var legacyMode = false

    val isActive: Boolean get() = active

    val isLegacy: Boolean get() = legacyMode

    // ───────────── 初始化 ─────────────

    /**
     * @param contextProvider 每次连接时取 Context（蓝牙进程的 Context 可能在装配期还没到）
     */
    fun init(
        contextProvider: () -> Context?,
        prefs: SharedPreferences?,
        configRefresher: Runnable? = null,
    ) {
        try {
            this.contextProvider = contextProvider
            this.prefs = prefs
            this.configRefresher = configRefresher
            refreshConfig(log = true)
        } catch (t: Throwable) {
            EventLog.error(TAG, "初始化异常：" + t.javaClass.simpleName + "|" + t.message)
        }
    }

    /** 配置可能被设置页改过（蓝牙进程收不到推送），每次入口前对一次。 */
    fun refreshIfStale() {
        try {
            refreshConfig(log = false)
        } catch (_: Throwable) {
        }
    }

    private fun refreshConfig(log: Boolean) {
        // 先让 BT 侧按 rev 规则同步（file 通道优先），再读 ConfigStore。
        try {
            configRefresher?.run()
        } catch (_: Throwable) {
        }
        val p = prefs
        // 材料/标定一律以 ConfigStore 为准；prefs 仅在 ConfigStore 从未同步过
        // （dk/标定全空）时兜底 —— 那条路只为"文件与 prefs 都还没来"的冷启动窗口。
        val cfgDk0 = ConfigStore.bleDirectDk.trim()
        val unsynced = cfgDk0.isEmpty() && ConfigStore.bleDirectCalib.isEmpty()
        // ★ 6.1.2（用户口径）：接管条件只剩**总开关 + 材料**。
        //   本地直连是 BLE 方案的实现本身，不再有"要不要本地化"这一维可选开关。
        val on = ConfigStore.bleEnabled
        val dk = if (unsynced) (p?.getString(KEY_DK, null)?.trim().orEmpty()) else cfgDk0
        val keyNo = if (unsynced) (p?.getInt(KEY_KEYNO, 0) ?: 0) else ConfigStore.bleDirectKeyNo
        val altRaw = if (unsynced) (p?.getInt(KEY_KEYNO_ALT, -1) ?: -1) else ConfigStore.bleDirectKeyNoAlt
        val keyNoAlt = if (altRaw >= 0) altRaw else keyNo
        val calibText = if (unsynced) p?.getString(KEY_CALIB, null) else ConfigStore.bleDirectCalib

        if (!on) {
            val wasActive = active
            active = false
            legacyMode = false
            // ★ 关总开关时必须**拆掉已建立的会话**（2026-12-14）：
            //   否则那条 GATT 连接会一直挂着 —— ticker 只在本层驱动，`active=false` 之后
            //   没人再喂 tick，超时/窗口都判不了，连接既不释放也不再工作。
            //   车机是单连接槽，挂着它还会挡住官方 App。
            if (wasActive) teardown("BLE 总开关已关")
            if (log && mgr != null) EventLog.info(TAG, "BLE 总开关已关 → 本地直连停止接管")
            return
        }
        // ── legacy 族：走 [LegacyNear]，与 DK 族二选一 ──
        //
        // 12-11 之前这里直接放弃（"暂不支持，继续走云端"），而云端那条路已实测
        // "受理但不执行"。现在 legacy 本地直连在探针页验证成功，改为真正接管。
        val mat = KeyMaterial.parse(ConfigStore.bleDirectMaterial)
        if (mat?.family == KeyMaterial.Family.LEGACY) {
            val pwd = mat.pwd?.trim().orEmpty()
            if (pwd.isEmpty()) {
                val wasActive = active
                active = false
                legacyMode = false
                if (wasActive) teardown("材料缺 pwd")
                if (!loggedNoMaterial) {
                    loggedNoMaterial = true
                    EventLog.warn(TAG, "legacy 族但材料缺 pwd → 不接管（也不会回落云端）")
                }
                return
            }
            loggedNoMaterial = false
            legacyMode = true
            active = true
            // DK 引擎在 legacy 车上不该存在；留着只会让状态显示自相矛盾。
            mgr = null
            mgrSignature = null
            dkPort = null
            // 6.1.31：legacy 接到族无关业务编排（BleFlow）；过渡期引擎自带本地业务，行为等价。
            BleFlow.bind(legacyPort) { startTicker() }
            if (log) {
                EventLog.info(
                    TAG,
                    "本车 legacy 族 → 本地 legacy 直连接管|pwd=" + pwd.length +
                        " 字符|失败不回落云端|flow=unified",
                )
            }
            return
        }
        legacyMode = false

        if (dk.length != 32) {
            active = false
            if (!loggedNoMaterial) {
                loggedNoMaterial = true
                EventLog.warn(TAG, "开关已开但没有钥匙材料（dk 长度 ${dk.length}）→ 继续走云端链路")
            }
            return
        }
        loggedNoMaterial = false

        val calib = if (calibText.isNullOrBlank()) BleCalibration.DEFAULT else BleCalibration.parse(calibText)
        val sig = "$dk|$keyNo|$keyNoAlt|${calib.toText()}"
        active = true
        if (sig == mgrSignature && mgr != null) {
            // 配置未变：确保 BleFlow 绑定到当前 DK 端口（首次进入或从 legacy 切回时）
            dkPort?.let { BleFlow.bind(it) { startTicker() } }
            return
        }

        val m = mgr
        if (m != null && m.isBusy) {
            // 正在跑就不换引擎：换掉会让进行中的会话拿不到回调
            if (log) EventLog.info(TAG, "配置已变但会话进行中，等本次结束再重建")
            return
        }

        val candidates = keyNoCandidates(keyNo, keyNoAlt)
        val mgrNew = BleSessionManager(
            cfg = BleSessionManager.Config(
                dkHex = dk,
                keyNoCandidates = candidates,
                calib = calib,
            ),
            newLink = { logSink ->
                val ctx = contextProvider?.invoke()
                val adapter = adapter(ctx)
                val addr = lastAddress
                if (ctx == null || adapter == null || addr.isNullOrEmpty()) {
                    throw IllegalStateException("缺少 Context/适配器/目标地址，无法建链")
                }
                val dev = adapter.getRemoteDevice(addr)
                BleLinkAndroid.open(ctx, dev, logSink)
            },
            log = { line -> EventLog.debug(TAG, line) },
        )
        mgrNew.onResult = { r ->
            // 结果一行打完：动作、来源、是否确认、证据、耗时。排障先看这一行。
            EventLog.info(TAG, "结果|" + r.toString())
        }
        mgrNew.onState = { s -> EventLog.debug(TAG, "会话状态 → " + s.name) }
        // 6.1.31：DK 旧 gateOf（档位 P/上电态）由 BleFlow 的统一闸门取代；
        // 旧口径仅留给探针页（探针用独立 manager）。这里显式放行，避免双重闸门。
        mgrNew.gateOverride = { _, _ -> null }

        mgr = mgrNew
        mgrSignature = sig
        val dp = DkPort(mgrNew, { clock }, { addr -> if (!addr.isNullOrEmpty()) lastAddress = addr })
        dkPort = dp
        BleFlow.bind(dp) { startTicker() }
        if (log) {
            EventLog.info(
                TAG,
                "本地直连已接管|keyNo=" + candidates.joinToString(",") +
                    "|标定=" + (if (calib.measured) "实测" else "默认") + "|flow=unified",
            )
        }
    }

    /**
     * 拆掉**已在跑的本地会话**（关开关 / 材料失效 / 换引擎时调）。
     *
     * 【为什么需要】ticker 只在本层驱动：`active=false` 之后没人再喂 `tick`，
     * 连接窗口、门窗口、离开确认全部判不了 —— 那条 GATT 连接会一直挂着不释放。
     * 车机**只有一个连接槽**，挂着它等于挡住官方 App / 下一轮解锁。
     */
    private fun teardown(why: String) {
        try {
            // 6.1.31：先解绑业务编排端口，再拆两族会话（无条件 reset：本层可能已置 legacyMode=false）。
            BleFlow.detach()
            // 无条件 reset：本层可能在 teardown 之前就把 legacyMode 置了 false，
            // 用标志位判会把会话漏掉。`reset()` 本身对"没有会话"是空操作。
            LegacyNear.reset()
            dkPort?.reset()
            dkPort = null
            val m = mgr
            if (m != null && !m.isBusy) mgr = null
            EventLog.info(TAG, "本地会话已拆除|" + why)
        } catch (t: Throwable) {
            EventLog.warn(TAG, "拆会话异常：" + t.javaClass.simpleName)
        }
    }

    private fun adapter(ctx: Context?): BluetoothAdapter? = try {
        if (ctx == null) null
        else (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: BluetoothAdapter.getDefaultAdapter()
    } catch (_: Throwable) {
        null
    }

    /**
     * keyNo 候选表 —— 与 qinl `keyNoCandidates(stored)` 同口径：`[存值, 备选, 0, 1, 2, 3]` 去重取 5。
     *
     * ★ 2026-12-13：原来只有 `[keyNo, keyNoAlt]`，而 `keyNoAlt` 默认 -1 会退化成 `[keyNo]`
     * —— **实际只试一个号**。qinl 的实车记录说明这是致命的：
     * `keyState=1` 只代表"这个槽位有钥匙"，不代表"槽位密钥就是我们的 dk"，
     * 验签不过时必须换槽（C346BEEA7FE2：keyNo=3 死循环、keyNo=2 一次过）。
     * 只试一个号 = 第一次试错就放弃整轮。
     *
     * 顺序上把用户配置的两个值排在前（尊重人工指定），再铺 qinl 的 0..3 兜底。
     */
    private fun keyNoCandidates(stored: Int, alt: Int): IntArray {
        val out = LinkedHashSet<Int>(6)
        out.add(stored.coerceIn(0, 255))
        if (alt in 0..255) out.add(alt)
        for (s in 0..3) out.add(s)
        return out.take(5).toIntArray()
    }

    /**
     * 建一条到**广播地址**的链路（legacy 族的会话与重连都用它）。
     *
     * 地址必须用命中那一帧的 RPA：云端下发的是车机真身 MAC，用它 connectGatt 连不上
     * （车机只认自己当前广播的那个随机地址）。
     */
    private fun openLink(addr: String): BleLink? = try {
        val ctx = contextProvider?.invoke()
        val ad = adapter(ctx)
        if (ctx == null || ad == null) {
            EventLog.warn(TAG, "建链失败：缺少 Context/适配器|addr=$addr")
            null
        } else {
            BleLinkAndroid.open(ctx, ad.getRemoteDevice(addr)) { line -> EventLog.debug(TAG, line) }
        }
    } catch (t: Throwable) {
        EventLog.error(TAG, "建链异常|addr=$addr|" + t.javaClass.simpleName + "|" + t.message)
        null
    }

    // ───────────── 入口 ─────────────

    /**
     * BLE 接近命中 → 请求解锁。
     *
     * @param address 命中那一帧的**广播地址**（车机用 RPA，10~20 s 换一次，
     *                所以必须用刚扫到的那一个，不能用云端下发的真身 MAC —— 那是连不上的）。
     * @return true = 已交给本地会话（调用方不要再走云端）；false = 没接管（开关关/无材料/异常）
     */
    fun onApproach(nowWallClock: Long, address: String?): Boolean {
        return try {
            refreshConfig(log = false)
            if (!active) return false
            if (!address.isNullOrEmpty()) lastAddress = address
            // 6.1.31：业务编排统一走 BleFlow（闸门/本地解锁/云端兜底/回调），这里只做适配路由。
            BleFlow.onApproach(clock, nowWallClock, address)
        } catch (t: Throwable) {
            EventLog.error(TAG, "onApproach 异常，回落云端：" + t.javaClass.simpleName + "|" + t.message)
            false
        }
    }

    /**
     * **认出车机广播**（还没到命中阈值）→ 预热建连（`docs/110` §4.1）。
     *
     * 这条入口每个扫描帧都会被叫一次（`BleScanHook`），所以必须便宜：
     * 已有会话直接返回、冷却期直接返回，两者都不碰 IO。
     *
     * @return true = 本次真的发起了建连（日志/探针用）；false = 没接管/已有会话/冷却中
     */
    fun onSighting(nowWallClock: Long, address: String?, rssi: Int = Int.MIN_VALUE): Boolean {
        return try {
            refreshConfig(log = false)
            if (!active) return false
            if (!ConfigStore.bleEnabled) return false
            if (!address.isNullOrEmpty()) lastAddress = address
            BleFlow.onSighting(clock, nowWallClock, address, rssi)
        } catch (t: Throwable) {
            EventLog.error(TAG, "onSighting 异常：" + t.javaClass.simpleName + "|" + t.message)
            false
        }
    }

    /**
     * 广播帧跌破 **A**（人可能正在走开）→ 建连确认（`docs/110` §5.1）。
     *
     * 【为什么不在这一层判落锁】A 只是"值得建连"的阈值；真正判离开要连接态的
     * 3 帧递减趋势。这一层只负责把会话摆到 LEAVE_CHECK，判据与下发都在会话里。
     *
     * @return true = 已接管（会话会自行决断）；false = 没接管
     */
    fun onLeaving(nowWallClock: Long, address: String?): Boolean {
        return try {
            refreshConfig(log = false)
            if (!active) return false
            if (!ConfigStore.bleEnabled || !ConfigStore.bleAutoLock) return false
            if (!address.isNullOrEmpty()) lastAddress = address
            BleFlow.onLeaving(clock, address)
        } catch (t: Throwable) {
            EventLog.error(TAG, "onLeaving 异常：" + t.javaClass.simpleName + "|" + t.message)
            false
        }
    }

    // ───────────── 云端兜底解锁后的本地重连 / 本地复核（6.1.25）─────────────

    /**
     * 云端兜底解锁已受理（由 BleLocalExec 在 EXEC 线程调用）：
     * · reconnect=true（解锁上电 M1/M2）：重置重连次数并**立刻本地重连**（Intent.CLOUD）——
     *   后续门位/档位/电源等车况全部走本地状态帧，不用云端取帧；
     * · reconnect=false（自动上电未开）：拆掉可能还在重试的旧会话，不重连。
     */
    fun onCloudUnlockAccepted(reconnect: Boolean, address: String?, why: String) {
        try {
            refreshConfig(log = false)
            if (!active) {
                EventLog.warn(
                    TAG,
                    "云端兜底解锁已受理但本地未接管（active=$active legacy=$legacyMode）→ 不重连|" + why,
                )
                return
            }
            if (!address.isNullOrEmpty()) lastAddress = address
            val h = ensureHandler()
            if (h == null) {
                EventLog.warn(TAG, "云端兜底解锁后重连失败：Handler 不可用|" + why)
                return
            }
            h.post {
                try {
                    val target = address ?: lastAddress
                    BleFlow.onCloudUnlockAccepted(clock, reconnect, target, why)
                } catch (t: Throwable) {
                    EventLog.error(
                        TAG,
                        "云端兜底解锁后本地重连异常：" + t.javaClass.simpleName + "|" + t.message,
                    )
                }
            }
        } catch (t: Throwable) {
            EventLog.error(TAG, "云端兜底解锁后重连入口异常：" + t.javaClass.simpleName + "|" + t.message)
        }
    }

    /**
     * 6.3.7：云端解锁未受理/未发出（由 BleLocalExec 在 EXEC 线程调用）→ 交 [BleFlow.onCloudUnlockFailed]
     * 判断能否回退本地 0x05（已认证 WARMING/READY 会话）或回滚命中状态。
     *
     * @return true = 已投递到 BleDirect 线程（由编排处理）；false = 本地未接管（调用方直接回滚）
     */
    fun onCloudUnlockFailed(why: String, address: String?): Boolean {
        try {
            refreshConfig(log = false)
            if (!active) return false
            if (!address.isNullOrEmpty()) lastAddress = address
            val h = ensureHandler() ?: return false
            h.post {
                try {
                    val target = address ?: lastAddress
                    BleFlow.onCloudUnlockFailed(clock, target, why)
                } catch (t: Throwable) {
                    EventLog.error(TAG, "云端解锁失败回退异常：" + t.javaClass.simpleName + "|" + t.message)
                }
            }
            return true
        } catch (t: Throwable) {
            EventLog.error(TAG, "云端解锁失败回调入口异常：" + t.javaClass.simpleName + "|" + t.message)
            return false
        }
    }

    /** M2 云端兜底：云端上电已发出 → 本地重连会话复核 powerGear==3（不走云端复核）。 */
    fun onCloudPowerSent(why: String) {
        try {
            val h = ensureHandler()
            val run = Runnable {
                try {
                    BleFlow.onCloudPowerSent(clock, why)
                } catch (t: Throwable) {
                    EventLog.warn(TAG, "云端上电本地复核登记异常：" + t.javaClass.simpleName)
                }
            }
            if (h != null) h.post(run) else run.run()
        } catch (t: Throwable) {
            EventLog.warn(TAG, "云端上电本地复核登记入口异常：" + t.javaClass.simpleName)
        }
    }

    /** M2 云端兜底：云端上电未受理/失败 → 取消本地复核等待。 */
    fun onCloudPowerFailed(why: String) {
        try {
            val h = ensureHandler()
            val run = Runnable {
                try {
                    BleFlow.onCloudPowerFailed(clock, why)
                } catch (_: Throwable) {
                }
            }
            if (h != null) h.post(run) else run.run()
        } catch (_: Throwable) {
        }
    }

    /** 离车 → 请求锁车（是否再补下电由配置决定；闸门/落锁链/云端兜底统一在 BleFlow）。 */
    fun onLeave(why: String): Boolean {
        return try {
            refreshConfig(log = false)
            if (!active) return false
            BleFlow.onLeave(why, clock)
        } catch (t: Throwable) {
            EventLog.error(TAG, "onLeave 异常，回落云端：" + t.javaClass.simpleName + "|" + t.message)
            false
        }
    }

    // ───────────── 时钟 ─────────────

    private fun startTicker() {
        if (ticking) return
        val h = ensureHandler() ?: return
        ticking = true
        h.postDelayed(ticker, TICK_MS)
    }

    private val ticker = object : Runnable {
        override fun run() {
            try {
                // 6.1.31：统一时钟 —— BleFlow 驱动 port.tick（legacy=LegacyNear / DK=BleSessionManager）
                // 以及 DK 的门窗口/上电、云端 pending、离车落锁链。
                BleFlow.tick(clock)
                val h = handler
                val busy = BleFlow.isBusy() || ((mgr?.isBusy == true || (mgr?.queueSize ?: 0) > 0))
                if (h != null && busy) {
                    h.postDelayed(this, TICK_MS)
                } else {
                    ticking = false
                }
            } catch (t: Throwable) {
                ticking = false
                EventLog.error(TAG, "tick 异常：" + t.javaClass.simpleName + "|" + t.message)
            }
        }
    }

    private fun ensureHandler(): Handler? {
        val existing = handler
        if (existing != null) return existing
        return try {
            val t = HandlerThread("bledirect").also { it.start() }
            thread = t
            Handler(t.looper).also { handler = it }
        } catch (t: Throwable) {
            EventLog.error(TAG, "线程创建失败：" + t.javaClass.simpleName)
            null
        }
    }

    /** 探针/排障用：当前会话状态与快照（含族+统一编排标识，docs/113 Phase 0）。 */
    fun describe(): String = try {
        if (legacyMode) return "legacy|active=$active|" + LegacyNear.describe() + "|flow=unified(engine-owned)"
        val m = mgr ?: return "dk|未初始化"
        "dk|active=$active|" + BleFlow.describe() + "|legacy状态=${m.state} 队列=${m.queueSize}"
    } catch (t: Throwable) {
        "描述异常：" + t.javaClass.simpleName
    }
}
