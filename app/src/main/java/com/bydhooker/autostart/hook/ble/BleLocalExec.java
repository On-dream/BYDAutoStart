package com.bydhooker.autostart.hook.ble;

import android.content.SharedPreferences;

import com.bydhooker.autostart.bridge.BridgeContract;
import com.bydhooker.autostart.bridge.ConfigStore;
import com.bydhooker.autostart.core.CommandSender;
import com.bydhooker.autostart.core.CredentialVault;
import com.bydhooker.autostart.core.EventLog;
import com.bydhooker.autostart.core.M2Runner;
import com.bydhooker.autostart.core.UnlockAwait;
import com.bydhooker.autostart.core.WakeGate;
import com.bydhooker.autostart.core.WindowManager;
import com.bydhooker.autostart.core.Whitebox;
import com.bydhooker.autostart.crypto.WatchRequest;
import com.bydhooker.autostart.crypto.WbKeys;
import com.bydhooker.autostart.model.UnlockEvent;
import com.wbsk.CryptoTool;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 架构 C · **第四执行源：BLE 就地解锁**（运行在 `com.xiaomi.bluetooth` 进程内）。
 *
 * 【为什么在这个进程里执行】
 * 架构 C（`docs/34`）的执行层就在被注入进程内：官方 App（`UnlockHooker`）、tsmclient
 * （`NfcLocalExec`）、system_server（`InjectableExec`）各自读配置/凭据/白盒 so 并自建 HTTPS。
 * BLE 的判定发生在蓝牙扩展进程，按同一模型就该在这里就地发 —— 而不是把包丢回模块 App
 * （那是已废弃的 B 架构，模块侧执行入口已删除）。
 *
 * 【与 tsmclient 那条的差别】
 * · 目录用 `com.xiaomi.bluetooth` 自己的 `files/`（`/data/user/0/com.xiaomi.bluetooth`，本进程可写）
 * · 多一个"先发 unlock，再决定要不要上电"的分流（BLE 是**主动解锁**，不像刷卡/三击那样
 *   解锁动作已经发生）
 * · 多了崩溃半径的顾虑 —— 所以所有对外动作都在独立单线程池里，全 try/catch 兜死
 *
 * 【凭据】ARCH C 的口径是"每个执行进程各存一份"（`D10` 已接受）：
 * remote prefs → `CredentialVault` 落本进程 `files/bydhooker/cred.bin`。
 * 不能读 `/data/system/bydhk`（0700:system，uid 1002 被 DAC 挡住）。
 */
public final class BleLocalExec {

    private static final String TAG = "BLE_LOCAL";

    /** system 侧已发布好的 so（2.0.47 起），本进程解不出时兜底。 */
    private static final String SYSTEM_SO = "/data/system/bydhk/so/libwbsk_crypto_tool.so";

    /** 单线程：装配 + 每次触发串行，避免两次触发同时下发。 */
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BYDHK-BLE");
        t.setDaemon(true);
        return t;
    });

    /** 一次只允许一条下发流程在跑（扫描回调可能连发几帧）。 */
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);

    /**
     * 下电观察窗的两个"放弃"返回值（5.0.23，`docs/79 §3.3`）。
     *
     * 取 100/101 是为了与 `BleStatusCache.SPEED_*`（0/1/2）共用同一个 int 返回通道，
     * 调用方不用再包一层结果对象 —— 这三种车速值本来就是要透传给后面流程的。
     */
    private static final int WINDOW_ABORT_ENTER = 100;
    private static final int WINDOW_ABORT_CONNECTED = 101;

    /**
     * 车况复核专用线程（4.8.1）。
     *
     * 【为什么必须单独一条】复核最长会给到 12 s（门锁）+ 12 s（下电），而它原来是跑在
     * `EXEC` 上的、并且期间一直占着 `IN_FLIGHT` —— 那意味着这十几秒内人走回来触发解锁，
     * `onHit` 会直接打一行 DEBUG「上一次下发还在跑，忽略本次命中」然后**丢掉这次解锁**。
     * 把复核挪出来之后，`runLockFlow` 发完指令就释放 `IN_FLIGHT`，复核只负责写日志。
     */
    private static final ExecutorService VERIFY = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BYDHK-BLE-VERIFY");
        t.setDaemon(true);
        return t;
    });

    private static volatile SharedPreferences sPrefs;
    private static volatile File sFilesDir;
    private static volatile boolean sReady;

    /** 必须持强引用，否则 SharedPreferences 的 listener 会被 GC 掉。 */
    private static SharedPreferences.OnSharedPreferenceChangeListener sListener;

    private BleLocalExec() {
    }

    /** 是否已装配（供 hook 侧判断要不要做配置刷新）。 */
    public static boolean isReady() {
        return sReady;
    }

    private static volatile long sLastSync;

    /** 配置文件（3.4.12）：模块 App 用 su 写到本进程 files/bydhooker/，全量、无 diff。 */
    private static final String CFG_FILE = "bydhooker/ble_cfg.txt";

    /** 上次生效的配置指纹 + 来源，只在变化时打日志（否则每 10 s 一条会刷屏）。 */
    private static volatile String sCfgSig = "";
    private static volatile String sCfgSrc = "";

    /**
     * 重新从 remote prefs 拉一次配置（`syncFromSnapshot`）。
     *
     * 【为什么需要主动拉，不能只靠 listener（2026-11-25 真机实测）】
     * 本进程注册的 `OnSharedPreferenceChangeListener` **一次都没回调过**
     * （日志里没有任何 `BLE_CFG`）：用户在设置页改开关键/阈值，蓝牙进程毫无感知，
     * 必须重启手机才生效 —— 表现为「改了阈值没反应」「开关拨了但日志里值没变」。
     *
     * 由于拿不到可靠的实时推送，改为**按需拉取 + 节流**：
     * · 屏幕开关时**强制**拉（提档判定就在这里，必须是最新值）；
     * · 收到车的帧时**最多每 10 s** 拉一次（有车在附近才付出这次 binder 开销）；
     * · 命中下发前再拉一次（阈值/模式必须最新）。
     * 开销：`getAll()` 一次 binder，10 s 一次，可忽略。
     */
    public static void refreshNow() {
        Map<String, ?> fromPrefs = null;
        try {
            SharedPreferences sp = sPrefs;
            if (sp != null) fromPrefs = sp.getAll();
        } catch (Throwable ignored) {
        }
        Map<String, ?> fromFile = readBleCfgFile();
        long revPrefs = revOf(fromPrefs, "bleCfgRev");
        long revFile = revOf(fromFile, "cfgRev");

        final Map<String, ?> use;
        final String src;
        if (fromFile != null && revFile > 0 && revFile >= revPrefs) {
            use = fromFile;
            src = "file";
        } else {
            use = fromPrefs;
            src = "prefs";
        }
        if (use == null) return;
        try {
            ConfigStore.INSTANCE.syncFromSnapshot(use);
            sLastSync = System.currentTimeMillis();
            // 3.5.1：这里不再顺带对账扫描参数（`BleScanPolicyHook.enforce`）——
            // 用户明确不要"实时检测 + 改写"，提档只在「开开关 / 启动模块 App /
            // 屏幕切换之后」三个瞬间施加（App 侧 root 直写 + hook 侧屏幕广播）。
            // 本方法只负责把**配置**（阈值/口袋/夜间/帧粒度/MAC）同步进来。
            logCfgIfChanged(src, Math.max(revFile, revPrefs));
        } catch (Throwable t) {
            EventLog.INSTANCE.debug("BLE_CFG", "刷新配置失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * 读模块 App 落下的 `ble_cfg.txt`（3.4.12）。
     *
     * 【为什么加这条通道】本进程的 remote prefs 是「只读镜像 + 增量 diff」：
     * 2026-11-27 实测，11-26 23:43 之后 15 小时一次 diff 都没收到，`getAll()` 也一直返回旧值
     * —— 用户改阈值/开口袋模式全不生效，只能重启蓝牙。文件每次都是全量，读不到新值的概率为零。
     *
     * @return 解析后的键值；文件不存在/解析失败返回 null（调用方退回 prefs）
     */
    private static Map<String, ?> readBleCfgFile() {
        File dir = sFilesDir;
        if (dir == null) return null;
        File f = new File(dir, CFG_FILE);
        if (!f.isFile()) return null;
        try {
            Map<String, Object> out = new HashMap<String, Object>();
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    int eq = line.indexOf(61);
                    if (eq <= 0) continue;
                    String k = line.substring(0, eq).trim();
                    String v = line.substring(eq + 1).trim();
                    if (k.isEmpty()) continue;
                    Object val;
                    if ("cfgRev".equals(k)) {
                        val = Long.valueOf(parseLong(v));
                    } else if ("true".equalsIgnoreCase(v) || "false".equalsIgnoreCase(v)) {
                        val = Boolean.valueOf(v);
                    } else if (isInt(v)) {
                        val = Integer.valueOf(v);
                    } else {
                        val = v;
                    }
                    out.put(k, val);
                }
            } finally {
                r.close();
            }
            return out;
        } catch (Throwable t) {
            EventLog.INSTANCE.debug("BLE_CFG", "读 ble_cfg.txt 失败："
                    + t.getClass().getSimpleName());
            return null;
        }
    }

    private static long parseLong(String v) {
        try {
            return Long.parseLong(v);
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static boolean isInt(String v) {
        if (v.isEmpty() || v.length() > 9) return false;
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (!(c >= 48 && c <= 57) && !(i == 0 && c == 45)) return false;
        }
        return true;
    }

    private static long revOf(Map<String, ?> m, String key) {
        if (m == null) return 0L;
        Object o = m.get(key);
        return (o instanceof Number) ? ((Number) o).longValue() : 0L;
    }

    /**
     * 配置真正变化时留痕（现场排查「改了没生效」全靠它）。
     *
     * 打印的是**生效值**（进阈值/口袋开关/口袋阈值/MAC 是否绑定），
     * 不是「收到了什么 key」—— 旧实现只在 listener 里打 key，僵死时看起来一切正常。
     */
    private static boolean logCfgIfChanged(String src, long rev) {
        String sig = ConfigStore.INSTANCE.getBleEnabled()
                + "|boost=" + ConfigStore.INSTANCE.getBleBoost()
                + "|pgCheck=" + ConfigStore.INSTANCE.getBleUnlockPowerCheck()
                + "|pkt=" + ConfigStore.INSTANCE.getBlePocket()
                + "|night=" + ConfigStore.INSTANCE.getBleNight()
                + "|enter=" + ConfigStore.INSTANCE.getBleScreenThreshold()
                + "|pktEnter=" + ConfigStore.INSTANCE.getBlePocketThreshold()
                + "|lockCustom=" + ConfigStore.INSTANCE.getBleLockCustom()
                + "|lockExit=" + ConfigStore.INSTANCE.getBleLockThreshold()
                + "|mac=" + (ConfigStore.INSTANCE.getBleMac().length() == 0 ? "-" : "set");
        if (sig.equals(sCfgSig) && src.equals(sCfgSrc)) return false;
        sCfgSig = sig;
        sCfgSrc = src;
        EventLog.INSTANCE.info("BLE_CFG_APPLY", "配置生效|src=" + src + "|rev=" + rev + "|" + sig);
        return true;
    }

    /** 节流版刷新（≥10 s 才真的读一次）。 */
    public static void refreshIfStale() {
        if (System.currentTimeMillis() - sLastSync < 10000L) return;
        refreshNow();
    }

    /**
     * 装配（由 {@link BleHookEntry} 在 onPackageLoaded 后台线程调用）。
     *
     * @param sp            getRemotePreferences("bydhooker_main")
     * @param filesDir      com.xiaomi.bluetooth 的 files 目录
     * @param moduleApkPath 模块 base.apk（解白盒 so）
     * @param dataDir       com.xiaomi.bluetooth 的 dataDir（code_cache 解包）
     */
    public static void init(final SharedPreferences sp, final File filesDir,
                            final String moduleApkPath, final String dataDir) {
        EXEC.execute(() -> {
            try {
                doInit(sp, filesDir, moduleApkPath, dataDir);
            } catch (Throwable t) {
                EventLog.INSTANCE.error("BLE_INIT_ERR",
                        t.getClass().getName() + "|" + t.getMessage());
            }
        });
    }

    private static void doInit(SharedPreferences sp, File filesDir,
                               String moduleApkPath, String dataDir) {
        sPrefs = sp;
        sFilesDir = filesDir;

        // ① 日志（本进程私有目录）
        try {
            EventLog.INSTANCE.init(filesDir);
        } catch (Throwable ignored) {
        }
        EventLog.INSTANCE.info(TAG, "BT 进程就地执行层装配开始|dir=" + filesDir);

        if (sp == null) {
            EventLog.INSTANCE.error("BLE_INIT", "getRemotePreferences 返回 null（T4a 失败）");
            return;
        }
        Map<String, ?> all = sp.getAll();
        EventLog.INSTANCE.info(TAG, "remote prefs 快照|keys=" + (all == null ? -1 : all.size()));

        // ② 配置 + 凭据
        CredentialVault.INSTANCE.attach(filesDir, false);
        // 装配时优先用文件通道（可能比 prefs 镜像新）；文件不存在则自动退回 prefs
        refreshNow();
        loadCred(all);
        BleEnv.invalidateMac();

        // ③ 变更监听（用户随时可能改阈值/换车/关开关）
        sListener = (shared, key) -> {
            if (key == null) return;
            try {
                Map<String, ?> now = shared.getAll();
                // 走同一条"取 rev 大的"逻辑：prefs 若已僵死，文件那份不能被旧值覆盖
                refreshNow();
                if (BridgeContract.INSTANCE.getCRED_KEYS().contains(key)
                        || BridgeContract.KEY_CRED_PRESENT.equals(key)) {
                    loadCred(now);
                }
                if (BridgeContract.KEY_BLE_MAC.equals(key)) {
                    BleEnv.invalidateMac();
                    com.bydhooker.autostart.core.BleHitDetector.INSTANCE.reset();
                    // 换车 ⇒ 车况基线必须作废，否则会拿上一辆车的 powerGear 判新一辆
                    BleStatusCache.clear();
                    // 绑定车辆 = filter 的"是否启用"变了，必须让系统重算一次
                    BleScanPolicyHook.requestRescan();
                }
                if (BridgeContract.KEY_BLE_ENABLED.equals(key)) {
                    com.bydhooker.autostart.core.BleHitDetector.INSTANCE.reset();
                    BleStatusCache.clear();
                    // 关总开关/重开：把"离车落锁"的待触发计时一起清掉，避免关掉后还落一次
                    BleAutoLock.reset();
                    // 开：系统那次扫描里还没有 BYD filter，不重算就等于没开；
                    // 关：同样要重算，把那一条 filter 摘掉（否则继续替我们收 BYD 帧，白唤醒）。
                    BleScanPolicyHook.requestRescan();
                }
                if (BridgeContract.KEY_BLE_AUTO_LOCK.equals(key)) {
                    // 关掉落锁：取消已经排上的 18 s 计时，并把会话一起结束（否则关掉后还会落一次）。
                    // 打开：不动任何状态 —— 关着的时候命中不会建会话（`onUnlocked` 先看 enabled），
                    // 而"打开"这一刻可能正处在解锁后的抑制窗口里，清掉会话等于把这一趟的落锁能力扔掉。
                    if (!ConfigStore.INSTANCE.getBleAutoLock()) {
                        BleAutoLock.reset();
                    }
                } else if (BridgeContract.KEY_BLE_AUTO_LOCK_POWER_OFF.equals(key)) {
                    // ⚠️ 2026-12-08（docs/83）：这个键只决定"落锁时要不要跟着下发 CLOSEAIR"，
                    // 与"该不该落锁"毫无关系，**绝不能动落锁会话**。
                    // 12-08 实车两次不落锁，就是因为 App 改了它重新发布配置 ⇒ 旧代码调
                    // `BleAutoLock.reset()` ⇒ 会话清零 ⇒ `fire()` 静默 return ⇒ 车通电过夜。
                    EventLog.INSTANCE.debug("BLE_CFG",
                            "落锁下电开关变更（仅影响是否下发 CLOSEAIR，不动落锁会话）");
                }
                if (BridgeContract.KEY_BLE_BOOST.equals(key)) {
                    // 3.5.1：扫描参数由 **模块 App 侧用 root 直写**（`BleScanTune`），
                    // 蓝牙进程不再参与 —— 这条 prefs 监听在本进程实测从不回调，
                    // 留在这里也只会在"下一次亮灭屏"才生效，做不到"打开的瞬间"。
                    EventLog.INSTANCE.debug("BLE_CFG", "优化解锁体验变更，参数由 App 侧写入");
                }
                // 阈值 / 帧粒度 / 口袋 / 夜间这些"只改判定口径"的键**不需要任何动作**：
                // 状态机不再有"窗口跨会话累计"的问题（docs/49 §3.2），新口径从下一帧自然生效。
                EventLog.INSTANCE.debug("BLE_CFG", "配置更新：" + key);
            } catch (Throwable ignored) {
            }
        };
        sp.registerOnSharedPreferenceChangeListener(sListener);

        // ④ 白盒密钥表 + so
        try {
            WbKeys.INSTANCE.load();
        } catch (Throwable t) {
            EventLog.INSTANCE.error("BLE_WBKEYS", t.getClass().getSimpleName());
        }
        boolean so = ensureSo(moduleApkPath, dataDir);

        // ⑤ 车况数据源（M1 开窗要轮询；只解锁模式其实用不到，但装配一次不亏）
        boolean src = false;
        try {
            WatchRequest.INSTANCE.initStatusSource();
            src = WatchRequest.INSTANCE.getStatusSource() != null;
        } catch (Throwable t) {
            EventLog.INSTANCE.error("BLE_SRC", t.getClass().getSimpleName());
        }

        // ⑥ 凭据预热：把 PBKDF2 的 200~400 ms 花在装配期，别压在触发那一下
        boolean cred = false;
        try {
            cred = CredentialVault.INSTANCE.current() != null;
        } catch (Throwable t) {
            EventLog.INSTANCE.error("BLE_CRED", t.getClass().getSimpleName());
        }

        sReady = cred && so;
        sLastSync = System.currentTimeMillis();
        EventLog.INSTANCE.info("BLE_INIT",
                (sReady ? "就绪" : "未就绪，命中后只记日志不下发")
                        + "|cred=" + cred + "|so=" + so + "|src=" + src
                        + "|bleEnabled=" + ConfigStore.INSTANCE.getBleEnabled()
                        + "|pgCheck=" + ConfigStore.INSTANCE.getBleUnlockPowerCheck()
                        + "|pocket=" + ConfigStore.INSTANCE.getBlePocket()
                        + "|night=" + ConfigStore.INSTANCE.getBleNight()
                        + "|autoLock=" + ConfigStore.INSTANCE.getBleAutoLock()
                        + "|lockAir=" + ConfigStore.INSTANCE.getBleAutoLockPowerOff()
                        + "|mac=" + maskMac(ConfigStore.INSTANCE.getBleMac())
                        + "|enter=" + ConfigStore.INSTANCE.getBleScreenThreshold()
                        + "|pocketEnter=" + ConfigStore.INSTANCE.getBlePocketThreshold()
                        + "|lockCustom=" + ConfigStore.INSTANCE.getBleLockCustom()
                        + "|lockExit=" + com.bydhooker.autostart.core.BleConfig.INSTANCE.exitFor(
                                ConfigStore.INSTANCE.getBleScreenThreshold()));
    }

    /** 从 remote prefs 快照写一份凭据到本进程私有目录（与另三进程同格式）。 */
    private static void loadCred(Map<String, ?> all) {
        if (all == null) return;
        Object present = all.get(BridgeContract.KEY_CRED_PRESENT);
        if (!Boolean.TRUE.equals(present)) {
            boolean hasFile = sFilesDir != null
                    && new File(sFilesDir, "cred.bin").exists();
            boolean hasCached = CredentialVault.INSTANCE.peek() != null;
            if (hasFile || hasCached) {
                CredentialVault.INSTANCE.clear(sFilesDir);
                EventLog.INSTANCE.warn(TAG, "清除意图（present=false）→ BT 进程凭据已清除");
            }
            return;
        }
        Map<String, Object> cred = new HashMap<>();
        for (String k : BridgeContract.INSTANCE.getCRED_KEYS()) {
            if (all.containsKey(k)) cred.put(k, all.get(k));
        }
        cred.put(BridgeContract.KEY_CRED_PRESENT, present);
        try {
            CredentialVault.INSTANCE.onCredChanged(sFilesDir, cred, false);
        } catch (Throwable t) {
            EventLog.INSTANCE.error("BLE_CRED", "写入失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * 白盒 so：先在本进程 code_cache 解包加载，失败再退到 system 侧已 chcon 的那份。
     *
     * ⚠️ `u:r:bluetooth:s0` 域很窄，能否 execute `/data/system/bydhk/so/` 是**待验项（T4b）**；
     * 失败原因原样记日志，不重试。
     */
    private static boolean ensureSo(String moduleApkPath, String dataDir) {
        try {
            if (Whitebox.INSTANCE.ensureLoaded(moduleApkPath, dataDir)) {
                EventLog.INSTANCE.info(TAG, "白盒 so 就地加载成功（code_cache）");
                return true;
            }
            EventLog.INSTANCE.warn(TAG, "code_cache 路径失败，尝试 system 侧已发布的 so");
        } catch (Throwable t) {
            EventLog.INSTANCE.warn(TAG, "code_cache 异常：" + t.getClass().getSimpleName());
        }
        File f = new File(SYSTEM_SO);
        if (!f.exists()) {
            EventLog.INSTANCE.error(TAG, "兜底 so 不存在：" + SYSTEM_SO);
            return false;
        }
        try {
            System.load(f.getAbsolutePath());
            CryptoTool.markLoaded();
            EventLog.INSTANCE.info(TAG, "白盒 so 经 system 侧路径加载成功");
            return true;
        } catch (Throwable t) {
            EventLog.INSTANCE.error(TAG, "兜底 so 加载失败：" + t.getClass().getName()
                    + "|" + t.getMessage());
            return false;
        }
    }

    // ---------------- 下发 ----------------

    /**
     * 命中入口（**扫描回调线程调用**，只做投递，不做 IO/网络）。
     */
    public static boolean onHit(final long ts) {
        if (!ConfigStore.INSTANCE.getBleEnabled()) {
            EventLog.INSTANCE.debug("BLE_SKIP", "总开关关闭，忽略本次命中");
            return false;
        }
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            EventLog.INSTANCE.debug("BLE_SKIP", "上一次下发还在跑，忽略本次命中");
            return false;
        }
        try {
            EXEC.execute(() -> {
                try {
                    runFlow(ts);
                } catch (Throwable t) {
                    EventLog.INSTANCE.error("BLE_SEND_FAIL",
                            "下发流程异常：" + t.getClass().getName() + "|" + t.getMessage());
                } finally {
                    IN_FLIGHT.set(false);
                }
            });
            return true;
        } catch (Throwable t) {
            IN_FLIGHT.set(false);
            EventLog.INSTANCE.error("BLE_SEND_FAIL", "投递失败：" + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 离车落锁入口（**由 `BleAutoLock` 的扫描线程/计时线程调用**，只做投递）。
     *
     * @param why 判定原因（断帧 N s / 状态机复位），仅日志用
     */
    public static void onLeaveCar(final String why) {
        if (!ConfigStore.INSTANCE.getBleEnabled()
                || !ConfigStore.INSTANCE.getBleAutoLock()) {
            EventLog.INSTANCE.debug("BLE_SKIP", "离车落锁未开启，忽略");
            return;
        }
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            EventLog.INSTANCE.debug("BLE_SKIP", "上一次下发还在跑，忽略本次落锁");
            return;
        }
        try {
            EXEC.execute(() -> {
                try {
                    runLockFlow(why);
                } catch (Throwable t) {
                    EventLog.INSTANCE.error("BLE_SEND_FAIL",
                            "落锁流程异常：" + t.getClass().getName() + "|" + t.getMessage());
                } finally {
                    IN_FLIGHT.set(false);
                }
            });
        } catch (Throwable t) {
            IN_FLIGHT.set(false);
            EventLog.INSTANCE.error("BLE_SEND_FAIL", "落锁投递失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * **落锁下电观察窗**（5.0.23，`docs/79 §3.3`）—— 「落锁下电」打开、且车机蓝牙仍连接时走这里。
     *
     * 【用户口径（2026-12-07）】
     *  · 计 5 s；窗口开启**同时**打唤醒取车况（把等待变成有用延迟）；
     *  · 5 s 内 BT 断开 ⇒ 用取到的车况当判据（不直接下发）；
     *  · 5 s 到点仍连接 ⇒ 撤销本次，保持已解锁；
     *  · 窗口内**可以看 RSSI**：出现 `rssi ≥ enter` 的帧（人回到车边）⇒ 放弃本次；
     *  · 5 s 到点车况还没回 ⇒ 继续等到 12 s（`WAKE_AWAIT_MS`）上限，仍无 ⇒ 按"未知"走。
     *
     * 【为什么"取不到车况就按未知"】用户拍板：未知 = 落锁但不下发 `CLOSEAIR`
     * （`docs/67 U4` 同向）。实测取帧失败率很高（12-07 那天 16 次失败 / 15 次 `time=0`），
     * 所以"锁了没下电"会常见 —— 通知链路已用 `FK_POWER_SKIPPED` 如实告知，不谎报。
     *
     * 【为什么要把唤醒丢到独立线程】窗口期间要同时盯两件事（BT 状态、强帧），
     * 而 `wakeAndAwait` 是阻塞的（最长 12 s）。分开后窗口循环只需每 300 ms 读两个 volatile。
     *
     * @return `SPEED_STILL` / `SPEED_MOVING` / `SPEED_UNKNOWN`，或
     *         {@link #WINDOW_ABORT_ENTER} / {@link #WINDOW_ABORT_CONNECTED}
     */
    private static int carBtWindow(final com.bydhooker.autostart.model.Credential cred) {
        final long t0 = System.currentTimeMillis();
        final long tWin = t0 + BridgeContract.BLE_CARBT_WINDOW_MS;
        final long tWake = t0 + BridgeContract.WAKE_AWAIT_MS;
        final java.util.concurrent.atomic.AtomicInteger box =
                new java.util.concurrent.atomic.AtomicInteger(BleStatusCache.SPEED_UNKNOWN);

        Thread wake = new Thread(() -> {
            try {
                box.set(BleStatusCache.wakeAndAwait(
                        cred, BridgeContract.WAKE_AWAIT_MS, "落锁下电观察窗"));
            } catch (Throwable t) {
                EventLog.INSTANCE.debug("BLE_CARBT_WINDOW",
                        "窗口内取车况异常：" + t.getClass().getSimpleName());
            }
        }, "BYDHK-BLE-WINWAKE");
        wake.setDaemon(true);
        boolean wakeStarted = false;
        try {
            wake.start();
            wakeStarted = true;
        } catch (Throwable t) {
            EventLog.INSTANCE.debug("BLE_CARBT_WINDOW",
                    "唤醒线程起不来，改为窗口结束后同步取：" + t.getClass().getSimpleName());
        }

        EventLog.INSTANCE.info("BLE_CARBT_WINDOW",
                "车机蓝牙仍连接（" + BleCarBt.configuredMac() + "）→ 起 5 s 观察窗，同时唤醒取车况");

        boolean btGone = false;
        while (System.currentTimeMillis() < tWin) {
            if (strongFrameSince(t0)) return WINDOW_ABORT_ENTER;
            if (BleCarBt.state() == BleCarBt.DISCONNECTED) {
                btGone = true;
                break;
            }
            try {
                Thread.sleep(300L);
            } catch (InterruptedException e) {
                break;
            }
        }
        if (strongFrameSince(t0)) return WINDOW_ABORT_ENTER;

        if (!btGone) {
            // 到点仍连（含 BT 查询一直 UNKNOWN）⇒ 撤销。UNKNOWN 按"仍连"处理：
            // 宁可这次不锁，也不在没有把握时锁门（用户已接受"漏锁优于误下电"的方向）。
            return WINDOW_ABORT_CONNECTED;
        }

        // BT 已断 ⇒ 等车况到 12 s 上限（从唤醒发出那一刻起算，不是"5 s 之后再等 12 s"）
        final long left = tWake - System.currentTimeMillis();
        if (wakeStarted) {
            if (left > 0L) {
                try {
                    wake.join(left);
                } catch (InterruptedException ignored) {
                }
            }
        } else {
            // 线程起不来（极端情况）：退化成同步取，仍然遵守同一预算
            box.set(BleStatusCache.wakeAndAwait(
                    cred, Math.max(1_000L, left), "落锁下电观察窗（同步）"));
        }
        final int v = box.get();
        EventLog.INSTANCE.info("BLE_CARBT_WINDOW",
                "车机蓝牙已断开 → 按车况判：" + (v == BleStatusCache.SPEED_STILL ? "静止"
                        : v == BleStatusCache.SPEED_MOVING ? "行驶中" : "未知")
                        + "（窗口共 " + (System.currentTimeMillis() - t0) + "ms）");
        return v;
    }

    /** 窗口内是否出现过 `rssi ≥ enter` 的帧（"人回到车边"）。 */
    private static boolean strongFrameSince(long sinceTs) {
        try {
            return com.bydhooker.autostart.core.BleHitDetector.INSTANCE
                    .lastStrongFrameTs() >= sinceTs;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 落锁流程：`LOCKDOOR` →（可选）隔 1.5 s `CLOSEAIR`。
     *
     * 【时序口径（4.3.2 用户拍板）】1.5 s 从**落锁指令发出的那一刻**起算，
     * **不是**从"受理回包"起算，也**不等受理**：两条云端指令是先后发出去的，
     * 下电不依赖落锁的结果。落锁本身若耗时已超过 1.5 s，下电紧接着发。
     *
     * 【为什么仍要串行】两条都由本线程（EXEC 单线程）依次发出，不会并发打同一个
     * `WatchRequest`（凭据/加密链路不保证可重入）。
     *
     * 【顺序为什么是"先锁后下电"】先把车锁上（安全）。反过来的话，
     * 万一中间失败就变成"人走了、车没锁、电倒断了"。
     *
     * 【下电的措辞（4.8.0 更正）】早前为了谨慎写成"CLOSEAIR 只能确认空调已关、不得声称
     * 已下电"，但 2026-12-01 18:45 / 19:57 两次实车都证实：它发出后车况 `powerGear`
     * 从 3 掉到 1、仪表断电 —— **确实下电了**。所以 UI 与日志统一叫「落锁下电」，
     * 小字注明"通过关闭空调指令实现下电"。官方 App 的「一键熄火」= `CLOSEAIR`
     * + 云控 `functionNum=1009`，watch 通道没有 functionNum，能发的只有这一条。
     */
    private static void runLockFlow(String why) {
        refreshNow();
        if (!sReady) {
            EventLog.INSTANCE.warn("BLE_NOT_READY",
                    "装配未就绪（凭据/白盒 so 缺），本次落锁只记录不下发");
            return;
        }
        com.bydhooker.autostart.model.Credential cred = CredentialVault.INSTANCE.current();
        if (cred == null) {
            EventLog.INSTANCE.warn("BLE_NOT_READY",
                    "无可用凭据：无法落锁（请先打开一次比亚迪官方 App 完成授权）");
            return;
        }

        // ⓪ 车机蓝牙闸门（5.0.23，`docs/79 §3.2 / §3.3`）
        //
        // 【两档行为不同，因为风险不对称】
        //   · 落锁下电**关**：车机仍通电时锁门没有任何收益（人可能还在车里），直接不锁；
        //   · 落锁下电**开**：给了 5 s 观察窗 —— 窗口内 BT 断开才继续，且仍要用车况判，
        //     不直接下发（用户 2026-12-07 修订口径）。
        // 【为什么先于车速校验】BT 已连 ⇒ 车机在通电，这一趟要么不锁、要么要窗口，
        // 12 s 唤醒要么白等、要么正好塞进窗口里并行做（省掉串行等待）。
        final boolean powerCfg = ConfigStore.INSTANCE.getBleAutoLockPowerOff();
        final int carBt = BleCarBt.state();
        int speedVerdict;

        if (carBt == BleCarBt.CONNECTED && !powerCfg) {
            EventLog.INSTANCE.warn("BLE_CARBT_SKIP",
                    "车机蓝牙仍连接（" + BleCarBt.configuredMac() + "）→ 视为车仍在上电，"
                            + "本次不落锁（落锁下电关闭档）|" + why);
            // 释放"本会话已尝试"：人真走开时还要能锁（状态机保持 TRIGGERED，
            // 帧一直在 ⇒ onFrameSeen 会续 18 s 计时；帧断了 ⇒ 到点复核 gap ⇒ 再 fire）
            BleAutoLock.onLockBlocked();
            return;
        }

        if (carBt == BleCarBt.CONNECTED) {
            final int w = carBtWindow(cred);
            if (w == WINDOW_ABORT_ENTER) {
                EventLog.INSTANCE.info("BLE_CARBT_WINDOW",
                        "5 s 观察窗内出现 rssi ≥ enter 的帧（人回到车边）→ 放弃本次落锁/下电|" + why);
                BleAutoLock.onLockBlocked();
                return;
            }
            if (w == WINDOW_ABORT_CONNECTED) {
                EventLog.INSTANCE.warn("BLE_CARBT_WINDOW",
                        "5 s 观察窗结束车机蓝牙仍连接 → 放弃本次落锁/下电，保持已解锁|" + why);
                BleAutoLock.onLockBlocked();
                return;
            }
            speedVerdict = w;
        } else {
            // ⓪ 车速门禁（**2026-12-06 按 docs/67 §4.1 ②**：先打一发唤醒，再取一帧判车速）
            //
            // 【这一层其实是冗余保险】车速 > 2 说明人在车里开着车，帧一直在来，
            // 18 s 空闲计时根本不会触发。它真正起作用的场景只有"夜间停扫/扫描被中断"这类异常。
            // 未知（查不到）时按用户口径：**落锁放行、下电拒绝**（docs/67 §7）。
            //
            // 【代价（用户已知悉）】没有可用车况时这一发唤醒要等满
            // WAKE_AWAIT_MS（12 s），所以**落锁会晚约 12 s** —— 换来的是"不因为查不到就不锁车"。
            speedVerdict = BleStatusCache.wakeAndAwait(
                    cred, BridgeContract.WAKE_AWAIT_MS, "落锁前");
        }
        if (speedVerdict == BleStatusCache.SPEED_MOVING) {
            EventLog.INSTANCE.warn("BLE_AUTOLOCK",
                    "车辆行驶中（speed > " + BridgeContract.BLE_SPEED_LIMIT_KMH
                            + " km/h）→ 本次不落锁");
            // 释放"本会话已尝试"，否则这一趟之后再也不会尝试落锁（人下车时就不锁了）
            BleAutoLock.onLockBlocked();
            return;
        }
        boolean speedStill = speedVerdict == BleStatusCache.SPEED_STILL;
        if (!speedStill) {
            EventLog.INSTANCE.info("BLE_AUTOLOCK",
                    "落锁前速度未知（查不到）→ 仍落锁，但不下发落锁下电（CLOSEAIR）");
        }

        // 用户开了「落锁下电」但这一趟没下发：要单独告知（docs/53 §7 第 7 行），
        // 否则用户以为下了电、实际只锁了车。放在这里算，是因为后面两处都要用。
        // 5.0.23：`powerCfg` 已上移到车机蓝牙闸门之前（那一步要按档位走不同分支）。

        // ⓪b 落锁前 pg 门禁（2026-12-07 用户要求）：**落锁下电关闭时**只有下电状态才锁车。
        //
        // 【为什么只在关着落锁下电时生效】开着落锁下电时，落锁后面紧跟着 `CLOSEAIR`，
        // 那一刻如果车还上电着，本来就是要把它下电（用户明确要这个动作）；而关着下电时
        // "车上电着却锁门"没有任何收益 —— 人可能还在车里，锁上门只会让人尴尬地
        // 去按车内解锁键，还容易被误当成"车自己锁了"。
        //
        // 【上电 ⇒ 不锁车、**不切换状态机**、留一条通知】：
        //   · 不调 `BleHitDetector.onLocked()`（那是"落完锁"的收尾，会把状态复位成 IDLE）；
        //   · 释放 `BleAutoLock` 的"本会话已尝试"，否则这一趟之后再也不会尝试落锁；
        //   · 通知文案见 `IslandEvent.TYPE_LOCK_SKIP_POWERED`。
        // 【pg 未知 ⇒ 放行】（`docs/67` U4：未知时落锁放行）—— 否则一次取不到车况就
        // 整夜不锁车，风险比误锁大得多。
        if (!powerCfg) {
            final int pg = BleStatusCache.lastPowerGear();
            if (pg == 3) {
                EventLog.INSTANCE.warn("BLE_AUTOLOCK",
                        "车辆仍是上电状态（powerGear=3）→ 本次不落锁，状态机保持已解锁|"
                                + why);
                try {
                    com.bydhooker.autostart.island.IslandReporter.report(
                            com.bydhooker.autostart.island.IslandEvent.TYPE_LOCK_SKIP_POWERED,
                            System.currentTimeMillis(), 0L, "ble", 0L);
                    EventLog.INSTANCE.info("BLE_NOTIFY",
                            "LOCK_SKIP_POWERED|powerGear=3|why=" + why);
                } catch (Throwable t) {
                    EventLog.INSTANCE.debug("BLE_NOTIFY",
                            "未落锁通知发送失败：" + t.getClass().getSimpleName());
                }
                BleAutoLock.onLockBlocked();
                return;
            }
            EventLog.INSTANCE.info("BLE_AUTOLOCK", pg < 0
                    ? "落锁前 powerGear 未知 → 按 U4 放行落锁"
                    : "落锁前 powerGear=" + pg + "（非上电）→ 放行落锁");
        }

        final boolean powerRequested = powerCfg && speedStill;

        // 岛「正在落锁 / 正在落锁下电」（4.9.0）：放在车速闸门之后 ——
        // 行驶中被拦下时这一趟压根不锁，不该给用户一个"正在落锁"的假过程。
        com.bydhooker.autostart.island.IslandReporter.report(
                com.bydhooker.autostart.island.IslandEvent.TYPE_LOCK_SEND,
                System.currentTimeMillis(), 0L, "ble", 0L,
                powerRequested ? com.bydhooker.autostart.island.IslandEvent.LM_LOCK_POWER
                               : com.bydhooker.autostart.island.IslandEvent.LM_LOCK,
                null);
        EventLog.INSTANCE.info("BLE_NOTIFY", "LOCK_SEND|mode="
                + (powerRequested ? "lockpower" : "lock")
                + "|powerCfg=" + powerCfg + "|speedStill=" + speedStill);

        // 记下"落锁指令发出"的时刻，1.5 s 的间隔从这里算起
        final long sentAt = System.currentTimeMillis();
        boolean locked = CommandSender.INSTANCE.sendLock(cred);
        final long lockCost = System.currentTimeMillis() - sentAt;
        if (locked) {
            EventLog.INSTANCE.info("BLE_AUTOLOCK",
                    "落锁已下发（LOCKDOOR，" + lockCost + " ms）|" + why);
        } else {
            // 不重试：BleAutoLock 的 sAttempted 已置位，下次 BLE 解锁前不会再尝试
            EventLog.INSTANCE.warn("BLE_AUTOLOCK",
                    "落锁未受理（" + why + "，" + lockCost + " ms），本次不重试");
        }

        // 本次会话到此结束 —— **无论受理与否**都要复位：
        // 若失败还把状态留在 TRIGGERED，人再回来就不会自动解锁了（把人锁在车外）。
        try {
            com.bydhooker.autostart.core.BleHitDetector.INSTANCE.onLocked();
        } catch (Throwable ignored) {
        }

        // 下电只在"确认静止"时才发：它是唯一有实际副作用的动作（行驶中关空调会起雾）。
        // 速度未知时宁可少下一次电，也不要在行驶中关掉空调。
        boolean wantOff = powerRequested;
        if (powerCfg && !speedStill) {
            EventLog.INSTANCE.info("BLE_AUTOLOCK", "速度未确认静止 → 跳过落锁下电（CLOSEAIR）");
        }
        if (wantOff) {
            // 扣掉落锁本身已经花掉的时间：目标是"落锁发出后 1.5 s"，不是"回包后 1.5 s"
            long wait = BridgeContract.BLE_LOCK_POWER_OFF_DELAY_MS - lockCost;
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ignored) {
                    // 被中断也照样发，宁可早一点也不要漏
                }
            }
            // 记下"下电指令发出"的时刻：关窗的 1 s 间隔从这里算起（同落锁 1.5 s 的口径）
            final long offSentAt = System.currentTimeMillis();
            boolean off = CommandSender.INSTANCE.sendCloseAir(cred);
            EventLog.INSTANCE.info("BLE_AUTOLOCK", off
                    ? "已下发落锁下电（CLOSEAIR，实测会让整车下电）"
                    : "落锁下电未受理，本次不重试");

            // 5.1.20（2026-12-14 用户口径）：下电指令发出 1 s 后接一条关车窗（CLOSEWINDOW）。
            // 云端关窗有「车辆已熄火」前置，所以永远排在下电之后；无论下电受理与否都发
            // （用户口径是"指令发出后接一个关窗指令"，不是"受理成功才关窗"）。
            long winWait = BridgeContract.BLE_POWER_OFF_CLOSE_WINDOW_DELAY_MS
                    - (System.currentTimeMillis() - offSentAt);
            if (winWait > 0) {
                try {
                    Thread.sleep(winWait);
                } catch (InterruptedException ignored) {
                    // 被中断也照样发，宁可早一点也不要漏
                }
            }
            boolean win = CommandSender.INSTANCE.sendCloseWindow(cred);
            EventLog.INSTANCE.info("BLE_AUTOLOCK", win
                    ? "已下发关车窗（CLOSEWINDOW）"
                    : "关车窗未受理，本次不重试");
        }

        // 下发完再查一次车况，把"到底锁没锁、到底下没下电"落成证据（4.3.3）。
        // 【为什么要这一步】2026-12-01 09:28 那次实测：两条指令都受理了，但日志里
        // 没有任何车况，所以"下电成功"只能靠人看车。而 `powerGear` 是**全项目唯一
        // 实测确认语义**的字段（3=已上电），它从 3 掉下来就是下电的铁证。
        // 【也是后续"落锁成功通知"的判据来源】通知要说的"成功"必须由这里给出，
        // 不能拿"云端受理"冒充。
        //
        // 4.8.1：**异步**执行（`VERIFY` 线程）。复核最长会跑到 12+12 s，原来是同步跑在
        // `EXEC` 上并占着 `IN_FLIGHT`，等于在这十几秒里把"人走回来要解锁"那次请求丢掉。
        // 4.9.0：复核结论同时驱动岛与留存通知（docs/53），所以把"用户是否开了下电"也传进去 ——
        // 用来区分"下电失败"和"下电根本没执行"。
        verifyLockOutcomeAsync(cred, wantOff, powerCfg);
    }

    /** 把复核丢到 [VERIFY] 线程：不占下发线程、不占 `IN_FLIGHT`、失败也只影响日志。 */
    private static void verifyLockOutcomeAsync(
            final com.bydhooker.autostart.model.Credential cred,
            final boolean wantPowerOff,
            final boolean powerDesired) {
        try {
            VERIFY.execute(() -> {
                try {
                    verifyLockOutcome(cred, wantPowerOff, powerDesired);
                } catch (Throwable t) {
                    EventLog.INSTANCE.debug("BLE_AUTOLOCK",
                            "复核线程异常：" + t.getClass().getSimpleName());
                }
            });
        } catch (Throwable t) {
            EventLog.INSTANCE.debug("BLE_AUTOLOCK",
                    "复核投递失败：" + t.getClass().getSimpleName());
        }
    }

    /**
     * 落锁/下电之后的**车况复核**（4.3.3；4.8.1 拆成两个预算 + 分级结论）。
     *
     * 判据（帧龄按字段卡，2026-12-05 起取帧层不再卡年龄）：
     * · 已锁 = `doorLockFL == 2` 且 `age ≤ FRAME_MAX_AGE_LOCK_SEC`
     * · 已下电 = `powerGear` 有值且 `!= 3`（3=已上电是唯一实测确认的值；0/1 语义未知，
     *   但**都不是"已上电"**，所以用"!=3"判断"没上电"是可用的）
     *
     * 【为什么门锁和下电要用两个预算（4.8.1）】两者变化速度不是一个量级：
     * `doorLockFL` 车端 1~2 s 就回写，实测第 1 次查询就过；而下电是慢变量 ——
     * 18:08 那次 CLOSEAIR 后 4.2 s 复核通过，18:45 那次 4 s 窗口内一直是 `powerGear=3`。
     * 老版本用「3 次 / 1.5 s」这一个窗口同时卡两件事，慢的那个必然经常判不出来，
     * 于是每次落锁都留一条 WARN「复核未达成」，把真正的锁失败也淹了。
     *
     * 现在：门锁 12 s（{@code BLE_VERIFY_LOCK_BUDGET_MS}，2026-12-05 由 6 s 上调）、下电 12 s
     * （{@code BLE_VERIFY_POWER_BUDGET_MS}）、间隔 2 s（{@code BLE_VERIFY_INTERVAL_MS}）。
     * 任一判据满足就只等另一个，两个都满足立刻退出。运行在 [VERIFY] 线程，不阻塞下发。
     *
     * 【结论分三级】锁没确认 = WARN（真问题）；锁确认但电没确认 = INFO 且**不叫失败**
     * （CLOSEAIR 的下电延迟可能超出窗口，18:45 就是这种）；两者都确认 = INFO。
     *
     * @param wantPowerOff 本次是否**真的**下发了"落锁下电"（CLOSEAIR）
     * @param powerDesired 用户是否开了「落锁下电」（与 wantPowerOff 的差 = 被车速闸门跳过）
     */
    private static void verifyLockOutcome(com.bydhooker.autostart.model.Credential cred,
                                          boolean wantPowerOff,
                                          boolean powerDesired) {
        final long t0 = System.currentTimeMillis();
        final long lockDeadline = t0 + BridgeContract.BLE_VERIFY_LOCK_BUDGET_MS;
        final long powerDeadline = t0 + BridgeContract.BLE_VERIFY_POWER_BUDGET_MS;

        int lastDoorLock = -1;
        int lastPowerGear = -1;
        int rounds = 0;
        boolean lockOk = false;
        boolean powerOk = !wantPowerOff;
        // 5.0.18（docs/67 §4 / U1）：命令后 +5 s 补一发唤醒 —— **兜底，不是首催**。
        // 前 5 s 复核基本全是 null / code=29（docs/65 §7：命令后首帧 3~10 s 才上来），
        // 所以复核必须下发即开跑，唤醒只负责在"手里一直没数据"时补一脚。
        boolean woke = false;

        while (true) {
            rounds++;
            if (!woke && System.currentTimeMillis() - t0 >= BridgeContract.WAKE_LOCK_VERIFY_MS) {
                woke = true;
                WakeGate.INSTANCE.awake(cred, "落锁/下电复核兜底（命令后 "
                        + (BridgeContract.WAKE_LOCK_VERIFY_MS / 1000) + "s）");
            }
            com.bydhooker.autostart.model.StatusFrame f = null;
            try {
                f = WatchRequest.INSTANCE.fetchFreshStatus(cred, 2, 800L, 2500L);
            } catch (Throwable t) {
                EventLog.INSTANCE.debug("BLE_AUTOLOCK",
                        "复核第 " + rounds + " 次异常：" + t.getClass().getSimpleName());
            }
            if (f != null) {
                lastDoorLock = f.getDoorLockFL() == null ? -1 : f.getDoorLockFL();
                lastPowerGear = f.getPowerGear() == null ? -1 : f.getPowerGear();
                // 【2026-12-05】time=0 ⇒ 没有时间锚点，算出来的 age 会是 17 亿秒（日志噪音），
                // 也没有任何字段可采信（12-05 10:17 就是这样打了一行 age=1796437023s）。
                if (f.getTimeSec() <= 0L) {
                    EventLog.INSTANCE.debug("BLE_AUTOLOCK", "复核第 " + rounds
                            + " 次：车况无时间戳（time=0，车机未上报）→ 不采信");
                } else {
                    long age = System.currentTimeMillis() / 1000 - f.getTimeSec();
                    EventLog.INSTANCE.debug("BLE_AUTOLOCK", "复核第 " + rounds + " 次：age=" + age
                            + "s，doorLock=" + lastDoorLock + "，powerGear=" + lastPowerGear);
                    // ★ 2026-12-05：取帧层已不再按年龄重试，所以这里**必须**自己卡帧龄
                    //   （否则会拿一份被重试凑出来的旧帧当"刚发生的变化"）。两个判据分档：
                    //   锁是快变量（车端 1~2 s 回写）用 30 s；下电是慢变量也用 30 s，
                    //   但语义不同——见 BridgeContract 的字段级帧龄表。
                    if (age <= BridgeContract.FRAME_MAX_AGE_LOCK_SEC && lastDoorLock == 2) {
                        lockOk = true;
                    }
                    if (age <= BridgeContract.FRAME_MAX_AGE_POWER_SEC
                            && lastPowerGear >= 0 && lastPowerGear != 3) {
                        powerOk = true;
                    }
                }
            }

            long now = System.currentTimeMillis();
            boolean lockDone = lockOk || now >= lockDeadline;
            boolean powerDone = powerOk || now >= powerDeadline;
            if ((lockDone && powerDone) || rounds >= 8) break;
            try {
                Thread.sleep(BridgeContract.BLE_VERIFY_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;   // 线程池关闭：放弃复核，不影响任何已下发的指令
            }
        }

        final long cost = System.currentTimeMillis() - t0;
        final String lockTxt = lockOk ? "已锁" : "未确认(" + lastDoorLock + ")";
        final String powerTxt = !wantPowerOff ? "未请求"
                : powerOk ? "已下电(powerGear=" + lastPowerGear + ")"
                : (lastPowerGear < 0 ? "未知" : "仍未下电(powerGear=" + lastPowerGear + ")");
        final String tail = "（" + cost + " ms，" + rounds + " 次查询）";

        if (!lockOk) {
            // 真问题：锁没锁上，人回来可能拉得开车门
            EventLog.INSTANCE.warn("BLE_AUTOLOCK",
                    "复核未达成：锁=" + lockTxt + "，电=" + powerTxt + tail);
        } else if (!powerOk) {
            // 不是失败：锁已经确认；下电只是慢于窗口。别再用"未达成"吓人。
            EventLog.INSTANCE.info("BLE_AUTOLOCK",
                    "复核：锁=已锁，电=" + powerTxt + "（下电可能仍滞后于复核窗口，不视为失败）" + tail);
        } else {
            EventLog.INSTANCE.info("BLE_AUTOLOCK",
                    "复核通过：锁=已锁，电=" + powerTxt + tail);
        }

        publishLockOutcome(lockOk, wantPowerOff, powerDesired, powerOk);
    }

    /**
     * 把复核结论变成岛 + 留存通知（4.9.0，`docs/53`）。
     *
     * 跑在 `VERIFY` 线程上，且**整段吞异常** —— 展示链绝不能反过来影响落锁，
     * 更不能因为通知失败把复核线程打死。
     *
     * 【成功判定不看云端 code==0】只看复核字段：锁 = `doorLockFL==2`，
     * 下电 = `powerGear!=3`。这是项目铁律（`docs/45` §3、`docs/50` §5ter）。
     */
    private static void publishLockOutcome(boolean lockOk, boolean wantPowerOff,
                                           boolean powerDesired, boolean powerOk) {
        try {
            // 失败种类（docs/53 §7 矩阵）：title 与正文都由它决定，
            // 让"车其实锁上了、只是下电慢"不会被说成"没锁上"。
            String failKind = "";
            if (!lockOk) {
                if (!wantPowerOff) {
                    failKind = com.bydhooker.autostart.island.IslandEvent.FK_LOCK;
                } else if (powerOk) {
                    failKind = com.bydhooker.autostart.island.IslandEvent.FK_LOCK_POWER_OK;
                } else {
                    failKind = com.bydhooker.autostart.island.IslandEvent.FK_BOTH;
                }
            } else if (!wantPowerOff && powerDesired) {
                // 用户开了下电，但被"速度未知"挡下没发 —— 必须告知，否则以为下了电
                failKind = com.bydhooker.autostart.island.IslandEvent.FK_POWER_SKIPPED;
            } else if (!powerOk) {
                failKind = com.bydhooker.autostart.island.IslandEvent.FK_POWER;
            }

            final boolean ok = failKind.isEmpty();
            final String lockMode = wantPowerOff
                    ? com.bydhooker.autostart.island.IslandEvent.LM_LOCK_POWER
                    : com.bydhooker.autostart.island.IslandEvent.LM_LOCK;
            final long now = System.currentTimeMillis();

            // ① 岛终态：成功 → 勾（1 s 动画 + 1 s 停留后自消）；失败 → 叉
            com.bydhooker.autostart.island.IslandReporter.report(
                    ok ? com.bydhooker.autostart.island.IslandEvent.TYPE_LOCK_OK
                       : com.bydhooker.autostart.island.IslandEvent.TYPE_LOCK_FAIL,
                    now, 0L, "ble", 0L, lockMode, ok ? null : failKind);

            // ② 留存通知（成功也发："已锁车"）
            com.bydhooker.autostart.island.IslandReporter.report(
                    com.bydhooker.autostart.island.IslandEvent.TYPE_LOCK_REPORT,
                    now, 0L, "ble", 0L, lockMode, failKind);

            EventLog.INSTANCE.info("BLE_NOTIFY", "LOCK_"
                    + (ok ? "OK" : "FAIL") + "|mode=" + lockMode
                    + "|failKind=" + (ok ? "-" : failKind)
                    + "|lockOk=" + lockOk + "|powerOk=" + powerOk
                    + "|wantPowerOff=" + wantPowerOff + "|powerDesired=" + powerDesired);
        } catch (Throwable t) {
            EventLog.INSTANCE.warn("BLE_NOTIFY",
                    "落锁通知发送失败：" + t.getClass().getSimpleName());
        }
    }

    private static void runFlow(long ts) {
        // 下发前再拉一次配置：阈值/模式可能刚被改过（本进程无实时推送）
        refreshNow();
        if (!sReady) {
            EventLog.INSTANCE.warn("BLE_NOT_READY",
                    "装配未就绪（凭据/白盒 so 缺），本次只记录不下发");
            return;
        }
        com.bydhooker.autostart.model.Credential cred =
                CredentialVault.INSTANCE.current();
        if (cred == null) {
            EventLog.INSTANCE.warn("BLE_NOT_READY",
                    "无可用凭据：请先打开一次比亚迪官方 App 完成授权");
            return;
        }

        // ⓪ 车机蓝牙闸门（5.0.23，`docs/79 §3.1`）
        //
        // 【只在「解锁校验车况」打开时生效】用户口径：开关关着 = 完全不做修改。
        // 【为什么放在车速校验**之前**】已连接 ⇒ 车机在通电 ⇒ 大概率上电/在行驶，
        // 这一趟无论如何都不该解锁；因此可以直接跳过"唤醒 + 等 12 s 车况"（用户明确要求
        // "不需要获取车况来判断"），红绿灯等灯时那段 12 s 是最容易取不到帧的时段。
        // 【为什么不担心"车没上电却连着"】那种情况车不会动，跳过车速校验不会放过危险场景；
        // 代价是可能"不解锁"（用户已知悉并接受，`docs/79` 决策 3）。
        if (ConfigStore.INSTANCE.getBleUnlockPowerCheck() && BleCarBt.connected()) {
            EventLog.INSTANCE.warn("BLE_CARBT_SKIP",
                    "车机蓝牙仍连接（" + BleCarBt.configuredMac() + "）→ 视为车仍在上电，"
                            + "本次不解锁（跳过车况校验）；状态机推进 TRIGGERED");
            try {
                com.bydhooker.autostart.core.BleHitDetector.INSTANCE
                        .onUnlockDeclined(System.currentTimeMillis());
            } catch (Throwable ignored) {
            }
            // 会话照留（与 pg 拦下同口径）：车停着上电、人靠近被拦，人真走开后仍要能落锁
            BleAutoLock.onUnlockWithheld();
            return;
        }

        // ⓪ 车速校验（**2026-12-06 按 docs/67 段二重写**）
        //
        // 【判据】speed <= 2 km/h 视为静止（与车控 App `CarStateGate` 同字段同阈值）。
        // 用户 2026-12-06 明确：**车速判据只看车速，不看 powerGear**（docs/67 §5.1）。
        // ⚠️ 2026-12-07 起本层之上多了**可选**的 pg 校验（见下面 ⓪b 与
        //    `BridgeContract.KEY_BLE_UNLOCK_POWER_CHECK`）：它是独立的第二个闸门，
        //    不是把 pg 塞进车速判据 —— 车速判据本身仍然只看 speed。
        // 车速 > 2 说明人在开车，这时解锁既多余又可能危险 → 放弃本次（D5，不原地等归零）。
        //
        // 【两步，不看数据龄】
        //   · 有基线（预热拿到、且没被消费过）⇒ 直接判，**零额外延迟**；
        //   · 没有/已消费 ⇒ **打一发唤醒**，再等一帧新的（≤ WAKE_AWAIT_MS = 12 s）。
        //     实测唤醒后首帧要 3~10 s 才上来（docs/65 §7），所以这 12 s 是必要的；
        //     等不到 ⇒ 车速未知 ⇒ **放行**（D4/U4：没网也要能进车）。
        int speedVerdict = BleStatusCache.baselineVerdict();
        final boolean fromBaseline = speedVerdict != BleStatusCache.SPEED_UNKNOWN;
        if (!fromBaseline) {
            EventLog.INSTANCE.info("BLE_SPEED_CHECK", "命中时无可用基线 → 唤醒后等一帧判车速"
                    // 累计预热调用 0 次 ⇒ 本次接近期间连一帧「rssi < enter」都没收到（人快速走近、
                    // 首帧即达标），预热分支压根没进 —— 与「调了但被早退」是两回事（docs/103）。
                    + "｜累计预热调用 " + BleStatusCache.prewarmCalls() + " 次");
            speedVerdict = BleStatusCache.wakeAndAwait(
                    cred, BridgeContract.WAKE_AWAIT_MS, "解锁前");
        }
        if (speedVerdict == BleStatusCache.SPEED_MOVING) {
            EventLog.INSTANCE.info("BLE_SKIP",
                    "车辆行驶中（speed > " + BridgeContract.BLE_SPEED_LIMIT_KMH
                            + " km/h）→ 本次不解锁（基线未消费，留给下一次）");
            return;
        }
        // ★ 2026-12-09（5.1.16）：「唤醒后取到新帧」是**错文案** —— `accept()` 只看字段齐不齐，
        // 从不看帧龄，实到的那份可能是几分钟前的旧快照（18:23 窗就是 age=144 s，`docs/103` ①）。
        // 改成直接打真实帧龄，排查时不用再反推。
        long vTimeSec = BleStatusCache.lastTimeSec();
        long vAge = vTimeSec > 0 ? System.currentTimeMillis() / 1000L - vTimeSec : -1L;
        EventLog.INSTANCE.info("BLE_SPEED_CHECK", speedVerdict == BleStatusCache.SPEED_STILL
                ? (fromBaseline ? "静止（用预热基线，帧龄 " + vAge + "s，零延迟）→ 继续解锁"
                                : "静止（唤醒后取到一帧，帧龄 " + vAge + "s）→ 继续解锁")
                : "速度未知（12 s 内没取到可用车况）→ 按用户口径放行");

        // ⓪b 解锁校验车况（2026-12-07 用户要求：「优化解锁体验」下面的开关）
        //
        // 【判据】`powerGear == 3`（= 已上电，全项目唯一实测确认的值）⇒ **不解锁**。
        // 车速校验拦的是"车在动"，这一层拦的是"车已上电但静止"（人还坐在车里、
        // 或车在原地通电），那种时候再发一次解锁既多余、又可能和官方 App/钥匙正在
        // 做的操作打架。取不到 pg 时按 `docs/67` U4 的老口径**放行**（进不了车更糟）。
        //
        // 【为什么要推进状态机】见 `BleHitDetector.onUnlockDeclined`：不推进的话，
        // 每一帧达标都会重走一遍"唤醒 + 等 12 s"，纯耗流量。
        if (ConfigStore.INSTANCE.getBleUnlockPowerCheck()) {
            final int pg = BleStatusCache.lastPowerGear();
            if (pg == 3) {
                EventLog.INSTANCE.warn("BLE_POWERED_SKIP",
                        "车辆已上电（powerGear=3）→ 本次不解锁；状态机推进到 TRIGGERED，"
                                + "不再逐帧重试");
                try {
                    com.bydhooker.autostart.core.BleHitDetector.INSTANCE
                            .onUnlockDeclined(System.currentTimeMillis());
                } catch (Throwable ignored) {
                }
                // 【会话保留，不 reset】（2026-12-07 用户拍板改口径）
                //
                // 早先这里是 `BleAutoLock.reset()`：理由是"没解锁 ⇒ 不该去锁一台没解过的车"。
                // 但那会带来一个更糟的缺口 —— 用户把车停着上电（人在车里充气/听歌/等孩子），
                // 靠近命中被 pg 拦下后**本会话永久失去落锁能力**，人真下车走了也不锁，
                // 车就那样通电过夜。所以改为：**命中即算开启了本会话**，落锁照常允许，
                // 到落锁那一刻再由落锁侧的 pg 门禁复核（见 runLockFlow ⓪b：落锁下电关着时
                // 上电不锁车、只留通知；开着时锁车 + 下电，正是这种场景想要的）。
                //
                // 用 `onUnlockWithheld` 而不是什么都不做：它顺手复位 `sAttempted`
                // （本会话此前若已尝试过落锁被挡，得让它还能再试），且**不后移**
                // `sUnlockedAtMs`（抑制窗口起点由 BleScanHook 命中那一刻定，别被 12 s 唤醒拖后）。
                BleAutoLock.onUnlockWithheld();
                return;
            }
            EventLog.INSTANCE.info("BLE_POWER_CHECK", pg < 0
                    ? "解锁校验车况：powerGear 未知 → 按 U4 放行解锁"
                    : "解锁校验车况：powerGear=" + pg + "（非上电）→ 放行解锁");
        }

        // ① 解锁（BLE 触发的本质动作，必须我们自己发）
        boolean autoPower = ConfigStore.INSTANCE.getBleAutoPower();
        // 岛「正在解锁」（3.4.11）：仅自动上电**关闭**时发——开着时由 M1/M2 的
        // OPEN→SEND→VERIFY_OK 序列接管，这里插一脚会把"等待开门上电"的岛顶掉。
        // 展示链原则：report 内部全吞异常，绝不影响下发。
        if (!autoPower) {
            com.bydhooker.autostart.island.IslandReporter.report(
                    com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_SEND,
                    ts, 0L, "ble", 0L);
        }
        boolean ok = false;
        try {
            ok = CommandSender.INSTANCE.sendUnlock(cred);
        } catch (Throwable t) {
            EventLog.INSTANCE.error("BLE_SEND_FAIL",
                    "解锁异常：" + t.getClass().getName() + "|" + t.getMessage());
        }
        if (!ok) {
            if (!autoPower) {
                com.bydhooker.autostart.island.IslandReporter.report(
                        com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_FAIL,
                        System.currentTimeMillis(), 0L, "ble", 0L);
            }
            EventLog.INSTANCE.warn("BLE_SEND_FAIL", "解锁下发失败（云端未受理），本次不重试");
            return;
        }
        EventLog.INSTANCE.info("BLE_SEND_OK", "解锁已下发（BLE 接近）");
        // D2：基线**在真下发成功之后**才算用掉。上面 "行驶中→return" 的分支不消费，
        // 所以人再贴近一次还能拿同一帧判 —— 那帧并没有被"用在放行"上。
        BleStatusCache.consumeBaseline();

        // ② 自动上电（可选）：这里只"接着走"，上电由既有 M1/M2 链负责
        if (!autoPower) {
            // 3.4.11（用户拍板方案 B）：岛「解锁成功」的判据 = **车端真实执行**，
            // 复用 M2 上电前的等待（UnlockAwait：回执 ~1 s / 门锁 2→1 ~4-5 s，上限 8 s），
            // 而不是"云端受理"——冷车受理≠执行（UNLOCK_NO_EFFECT），不能谎报成功。
            // 阻塞本线程最多 8 s：IN_FLIGHT 已防重入 + 命中 30 s 限频，无并发风险。
            boolean done = UnlockAwait.INSTANCE.awaitDone(cred, ts);
            long elapsed = System.currentTimeMillis() - ts;
            com.bydhooker.autostart.island.IslandReporter.report(
                    done ? com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_OK
                         : com.bydhooker.autostart.island.IslandEvent.TYPE_UNLOCK_PENDING,
                    System.currentTimeMillis(), 0L, "ble", elapsed);
            EventLog.INSTANCE.info("BLE_DONE", "自动上电关闭，仅解锁（"
                    + (done ? "已确认车端执行，命中→确认 " + elapsed + " ms"
                            : "8 s 内未确认车端执行，不谎报成功") + "）");
            return;
        }
        boolean m2 = "M2".equalsIgnoreCase(ConfigStore.INSTANCE.getBlePowerMode());
        UnlockEvent event = new UnlockEvent("ble", ts);
        try {
            if (m2) {
                EventLog.INSTANCE.info("BLE_POWER", "按「解锁上电」立即上电（M2）");
                M2Runner.INSTANCE.onUnlock(event);
            } else {
                // 2026-12-09（5.1.12）：文案修正 —— 5 s 固定节拍在 5.1.6 就删了，
                // 现在是「一轮 = 换号 + 一发唤醒」，轮间隔由设置页「轮询间隔」决定。
                EventLog.INSTANCE.info("BLE_POWER", "按「开门上电」开窗等待拉门（M1，"
                        + "每轮换号 + 一发唤醒，轮间隔见设置页「轮询间隔」）");
                // 2026-12-08 用户拍板：四条链（App / NFC / 三击 / BLE）的开门上电统一带唤醒节拍，
                // 旧口径「只有 BLE 带」已作废 —— 见 `WindowManager.onUnlock` 的 wakeCadenceMs 注释。
                // 这里保留显式传参，是为了让 BLE 这条链的调用点自解释。
                WindowManager.INSTANCE.onUnlock(event, BridgeContract.WAKE_CADENCE_PERIOD_MS);
            }
        } catch (Throwable t) {
            EventLog.INSTANCE.error("BLE_POWER", "上电链异常：" + t.getClass().getSimpleName());
        }
    }

    /** 日志里只留后 4 位，避免整串 MAC 到处飞。 */
    private static String maskMac(String mac) {
        if (mac == null || mac.isEmpty()) return "<未绑定>";
        if (mac.length() <= 5) return "***";
        return "***" + mac.substring(mac.length() - 5);
    }
}
