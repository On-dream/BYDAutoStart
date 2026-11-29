package com.bydhooker.autostart.hook.ble;

import android.content.SharedPreferences;

import com.bydhooker.autostart.bridge.BridgeContract;
import com.bydhooker.autostart.bridge.ConfigStore;
import com.bydhooker.autostart.core.CommandSender;
import com.bydhooker.autostart.core.CredentialVault;
import com.bydhooker.autostart.core.EventLog;
import com.bydhooker.autostart.core.M2Runner;
import com.bydhooker.autostart.core.UnlockAwait;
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
     * 必须重启手机才生效 —— 表现为「息屏可用打开了但功能没变」「改了阈值没反应」。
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
     * 打印的是**生效值**（进阈值/口袋开关/口袋阈值/息屏开关/MAC 是否绑定），
     * 不是「收到了什么 key」—— 旧实现只在 listener 里打 key，僵死时看起来一切正常。
     */
    private static boolean logCfgIfChanged(String src, long rev) {
        String sig = ConfigStore.INSTANCE.getBleEnabled()
                + "|so=" + ConfigStore.INSTANCE.getBleScreenOff()
                + "|frames=" + ConfigStore.INSTANCE.getBleFrameMode()
                + "|boost=" + ConfigStore.INSTANCE.getBleBoost()
                + "|pkt=" + ConfigStore.INSTANCE.getBlePocket()
                + "|night=" + ConfigStore.INSTANCE.getBleNight()
                + "|enter=" + ConfigStore.INSTANCE.getBleScreenThreshold()
                + "|pktEnter=" + ConfigStore.INSTANCE.getBlePocketThreshold()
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
                    // 绑定车辆 = filter 的"是否启用"变了，必须让系统重算一次
                    BleScanPolicyHook.requestRescan();
                }
                if (BridgeContract.KEY_BLE_ENABLED.equals(key)) {
                    com.bydhooker.autostart.core.BleHitDetector.INSTANCE.reset();
                    // 开：系统那次扫描里还没有 BYD filter，不重算就等于没开；
                    // 关：同样要重算，把那一条 filter 摘掉（否则继续替我们收 BYD 帧，白唤醒）。
                    BleScanPolicyHook.requestRescan();
                }
                if (BridgeContract.KEY_BLE_BOOST.equals(key)) {
                    // 3.5.1：扫描参数由 **模块 App 侧用 root 直写**（`BleScanTune`），
                    // 蓝牙进程不再参与 —— 这条 prefs 监听在本进程实测从不回调，
                    // 留在这里也只会在"下一次亮灭屏"才生效，做不到"打开的瞬间"。
                    EventLog.INSTANCE.debug("BLE_CFG", "优化解锁体验变更，参数由 App 侧写入");
                }
                if (BridgeContract.KEY_BLE_SCREEN_OFF.equals(key)
                        || BridgeContract.KEY_BLE_FRAME_MODE.equals(key)
                        || BridgeContract.KEY_BLE_NIGHT.equals(key)
                        || BridgeContract.KEY_BLE_SCREEN_THRESHOLD.equals(key)
                        || BridgeContract.KEY_BLE_POCKET.equals(key)
                        || BridgeContract.KEY_BLE_POCKET_THRESHOLD.equals(key)) {
                    // 这些只改判定口径，不动扫描参数（避免触发扫描配额）。
                    // ⚠️ 只清窗口、**不清"已解锁"状态**：否则在车里调一下阈值 → 下一帧
                    // 立刻又解锁（与 2026-11-26 屏幕切换那个 bug 同源）。
                    com.bydhooker.autostart.core.BleHitDetector.INSTANCE.onScopeChanged();
                }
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
                        + "|screenOff=" + ConfigStore.INSTANCE.getBleScreenOff()
                        + "|pocket=" + ConfigStore.INSTANCE.getBlePocket()
                        + "|night=" + ConfigStore.INSTANCE.getBleNight()
                        + "|mac=" + maskMac(ConfigStore.INSTANCE.getBleMac())
                        + "|enter=" + ConfigStore.INSTANCE.getBleScreenThreshold()
                        + "|pocketEnter=" + ConfigStore.INSTANCE.getBlePocketThreshold());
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
    public static void onHit(final long ts) {
        onHit(ts, false);
    }

    /**
     * 命中入口（带"命中前需车况确认"标记）。
     *
     * @param confirmPower true = 这次命中**没有任何接近证据**（本次亮屏会话里没有「连续 ≥2 帧
     *                     低于 enter」，第一帧就已经在近场）。这种情形下"人从外面走过来"和
     *                     "人本来就在车里"在 RSSI 上完全一样，必须查一次车况才能决定：
     *                     车仍通电说明人在用车（不下发），已熄火说明人离过车（下发）。
     */
    public static void onHit(final long ts, final boolean confirmPower) {
        if (!ConfigStore.INSTANCE.getBleEnabled()) {
            EventLog.INSTANCE.debug("BLE_SKIP", "总开关关闭，忽略本次命中");
            return;
        }
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            EventLog.INSTANCE.debug("BLE_SKIP", "上一次下发还在跑，忽略本次命中");
            return;
        }
        try {
            EXEC.execute(() -> {
                try {
                    runFlow(ts, confirmPower);
                } catch (Throwable t) {
                    EventLog.INSTANCE.error("BLE_SEND_FAIL",
                            "下发流程异常：" + t.getClass().getName() + "|" + t.getMessage());
                } finally {
                    IN_FLIGHT.set(false);
                }
            });
        } catch (Throwable t) {
            IN_FLIGHT.set(false);
            EventLog.INSTANCE.error("BLE_SEND_FAIL", "投递失败：" + t.getClass().getSimpleName());
        }
    }

    private static void runFlow(long ts, boolean confirmPower) {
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

        // ⓪ 无接近证据的命中 → 车况兜底（3.4.3 方案 A 起；3.4.5 降为"兜底"）
        //
        // 【这一层现在只兜"车况能确定"的那一半】
        // 3.4.5 起，亮屏时先按"息屏期间最后一帧"判断人走没走（`BleHitDetector.onScreenOn`），
        // 那个判据才是主力：人一直在旁边 → 根本不会走到这里。只有"失联够久、状态机已按
        // 新会话复位"之后又命中，才会带 `confirmPower` 进来。
        //
        // 【powerGear 的边界，别再弄错】`Models.kt` 写明：`3`=已上电是实测确认的，
        // **`0/1` 语义未知**。实车日志 11:10:35「解锁指令刚下发、主驾门还没开」时就是
        // `powerGear=1`，14:50:24「人在车内、熄火锁车」也是 `1` —— 所以
        // **`powerGear != 3` 不能当作"人已离开"**，只能当作"不是正在用车"。
        // 因此这里只做单向拦截：`==3` 拒绝（人在用车，解锁多余），其余放行。
        if (confirmPower) {
            int pg = queryPowerGear(cred);
            if (pg == 3) {
                EventLog.INSTANCE.info("BLE_SKIP",
                        "无接近证据且车仍在通电（powerGear=3）→ 判定人在用车，本次不下发解锁");
                try {
                    com.bydhooker.autostart.core.BleHitDetector.INSTANCE.onConfirmedInUse();
                } catch (Throwable ignored) {
                }
                return;
            }
            EventLog.INSTANCE.info("BLE_POWER_CHECK",
                    "无接近证据，车况 powerGear=" + (pg < 0 ? "未知（放行）" : pg)
                            + "（仅 3=已上电 有实测含义）→ 继续解锁");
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
                EventLog.INSTANCE.info("BLE_POWER", "按「开门上电」开窗等待拉门（M1）");
                WindowManager.INSTANCE.onUnlock(event);
            }
        } catch (Throwable t) {
            EventLog.INSTANCE.error("BLE_POWER", "上电链异常：" + t.getClass().getSimpleName());
        }
    }

    /**
     * 取一次车况里的 `powerGear`（3=仍通电）。**只在失联恢复的命中路径调用**，
     * 且带 2.5 s 总预算 —— 不能为了这个问题把解锁无限期拖住。
     *
     * @return 3=通电；0/1=未通电；-1=查不到（放行）
     */
    private static int queryPowerGear(com.bydhooker.autostart.model.Credential cred) {
        try {
            if (WatchRequest.INSTANCE.getStatusSource() == null) {
                // 装配期 initStatusSource 失败（BLE_INIT 里 src=false），此时不必再试
                return -1;
            }
            com.bydhooker.autostart.model.StatusFrame f =
                    WatchRequest.INSTANCE.fetchFreshStatus(
                            cred, BridgeContract.M2_STATUS_MAX_AGE_SEC, 200L, 3, 2500L);
            if (f == null) return -1;
            Integer pg = f.getPowerGear();
            return pg == null ? -1 : pg;
        } catch (Throwable t) {
            EventLog.INSTANCE.warn("BLE_POWER_CHECK",
                    "车况查询异常：" + t.getClass().getSimpleName());
            return -1;
        }
    }

    /** 日志里只留后 4 位，避免整串 MAC 到处飞。 */
    private static String maskMac(String mac) {
        if (mac == null || mac.isEmpty()) return "<未绑定>";
        if (mac.length() <= 5) return "***";
        return "***" + mac.substring(mac.length() - 5);
    }
}
