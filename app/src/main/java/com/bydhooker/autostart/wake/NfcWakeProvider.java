package com.bydhooker.autostart.wake;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import com.bydhooker.autostart.core.EventLog;
import com.bydhooker.autostart.ui.SettingsState;

import org.json.JSONArray;

/**
 * 架构 C 第三期清理后：模块 App 侧**只收 UI 数据**的 ContentProvider。
 *
 * 【保留的两个 kind】
 *   · `KIND_HOOK`  → `NfcLocalState.setHookLevel()`（设置页 ①-N 卡显示判据）
 *   · `KIND_CARDS` → `NfcLocalState.setCards()`（NFC 触发卡选择弹窗）
 * 两者写模块私有 SP，设置页同进程直读，**不进 remote prefs、不触发任何车控**。
 *
 * 【删掉了什么】原方案 B 枢纽的 7 个 method：`ping` / `window` / `last_event` /
 * `set_exec` / `app_unlock` / `module_wake` / `triple_click`，以及 `KIND_SWIPE` /
 * `KIND_PREWARM` 分流、5 个 daemon 执行线程、`fresh(ts)` 新鲜度校验、
 * `exec.location` 双轨、`HostLauncher` 拉起宿主 / 加白名单、`WindowKeeper` 守护进程。
 * 架构 C 下三条触发链（三击 → system_server、APP → 官方 App、NFC → tsmclient）
 * 各自就地执行，这个 Provider 不再承载任何执行事件。
 *
 * 【安全】exported=true 仍保留（tsmclient 与模块不同签名，signature 级权限会拒绝它）。
 * 5.0.10~5.0.14 期间这条结论是「被任意应用调用，最坏只写两条 UI 数据，不会动车」。
 * ⚠️ **5.0.15 起这句话不再成立**：新增的 `METHOD_CMD` 会真的下发车控指令。
 * 因此 `CmdProbe.callerAllowed()` 强制 uid 白名单（仅 root 0 / shell 2000），
 * 普通应用调用会被直接拒绝。改动这一行之前请先读 `CmdProbe` 的 KDoc。
 *
 * 【5.0.10 追加】`sample` / `fetch` 两个**只读** method（车况采样实验用，见 {@link StatusSampler}）。
 * 它们只发云端两个 GET 接口，**不产生任何车控指令**。
 */
public class NfcWakeProvider extends ContentProvider {

    private static volatile Context sCtx;

    /**
     * 【2026-11-23 修复「首页有 NFC 卡、设置页却没有触发卡」】
     *
     * `call()` 跑在 Binder 线程，而 `SettingsState` 是 Compose 状态，只能在主线程改。
     * 早期版本的注释写着「Provider 写完 HOOK_STATE / CARDS 后（同进程内，直接刷）」，
     * 但**实际没有实现** —— 数据只落了 SP，UI 要等下一次 Activity `onResume` 才重读。
     * 而主界面三个 Tab 是 Pager 内部切页，**不触发 onResume** ⇒
     * tsmclient 在这期间上报的卡列表，用户滑到「设置」页时根本看不到，
     * 表现为「首页的 ①-N 卡已经出来了（只依赖 HOOK 三态），设置页的『NFC 触发卡』却没有」。
     * 这里补上主线程回调。
     */
    private static final Handler UI_HANDLER = new Handler(Looper.getMainLooper());

    @Override
    public boolean onCreate() {
        sCtx = getContext();
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Context ctx = sCtx != null ? sCtx : getContext();
        Bundle out = new Bundle();
        out.putLong("pid", Process.myPid());
        out.putLong("uid", Process.myUid());

        boolean ok = false;
        if (ctx == null) {
            out.putBoolean(NfcChannel.RESULT_OK, false);
            return out;
        }

        // ---- 5.0.10：取车况的 adb 入口（只读 GET，与车控无关）----
        // `sample` 立刻返回、后台跑；`fetch` 同步取一帧。计划串优先取 arg，其次 extras.plan。
        if (NfcChannel.METHOD_SAMPLE.equals(method)) {
            String plan = arg;
            if (plan == null && extras != null) plan = extras.getString(NfcChannel.EXTRA_PLAN);
            String text = StatusSampler.start(ctx, plan);
            out.putBoolean(NfcChannel.RESULT_OK, !text.startsWith("ERR"));
            out.putString(NfcChannel.RESULT_TEXT, text);
            log("SAMPLE_CMD", "plan=" + plan + " → " + text);
            return out;
        }
        if (NfcChannel.METHOD_FETCH.equals(method)) {
            // arg 形如 `reuse` / `fresh` / `fresh:8000`（后缀是等待预算 ms，默认 2500）
            String a = arg == null ? "" : arg.trim();
            boolean fresh = !a.startsWith("reuse");
            long budget = 2_500L;
            int c = a.indexOf(':');
            if (c >= 0) {
                try {
                    budget = Long.parseLong(a.substring(c + 1).trim());
                } catch (NumberFormatException ignored) {
                }
            }
            if (budget < 500L) budget = 500L;
            if (budget > 30_000L) budget = 30_000L;
            Bundle r = StatusSampler.fetchOnce(ctx, fresh, budget);
            log("FETCH_CMD", String.valueOf(r.getString(NfcChannel.RESULT_TEXT)));
            return r;
        }
        if (NfcChannel.METHOD_WAKE.equals(method)) {
            int hold = 20;
            try {
                if (arg != null && arg.trim().length() > 0) hold = Integer.parseInt(arg.trim());
            } catch (NumberFormatException ignored) {
            }
            Bundle r = StatusSampler.wakeOnce(ctx, hold);
            log("WAKE_CMD", String.valueOf(r.getString(NfcChannel.RESULT_TEXT)));
            return r;
        }
        // 5.0.17：纯读（不触发、不换号），「唤醒后不换号能读到什么」的对照组
        if (NfcChannel.METHOD_READ.equals(method)) {
            long budget = 2_500L;
            try {
                if (arg != null && arg.trim().length() > 0) budget = Long.parseLong(arg.trim());
            } catch (NumberFormatException ignored) {
            }
            if (budget < 500L) budget = 500L;
            if (budget > 30_000L) budget = 30_000L;
            Bundle r = StatusSampler.readOnce(ctx, budget);
            log("READ_CMD", String.valueOf(r.getString(NfcChannel.RESULT_TEXT)));
            return r;
        }
        // 5.0.16：只发一发唤醒、立刻返回（对照实验用，不侵占读节拍）
        if (NfcChannel.METHOD_NUDGE.equals(method)) {
            Bundle r = StatusSampler.nudge(ctx);
            log("NUDGE_CMD", String.valueOf(r.getString(NfcChannel.RESULT_TEXT)));
            return r;
        }
        // 5.0.13：同一时刻连发两种报文形态，分清 226 是「限流」还是「报文写错」
        if (NfcChannel.METHOD_AWAKE_SHAPE.equals(method)) {
            Bundle r = StatusSampler.awakeShape(ctx, arg);
            log("AWAKE_SHAPE", String.valueOf(r.getString(NfcChannel.RESULT_TEXT)));
            return r;
        }
        // 5.0.15：车控命令（**唯一会动车**的入口，uid 白名单在 CmdProbe 里）
        if (NfcChannel.METHOD_CMD.equals(method)) {
            String a = arg;
            if (a == null && extras != null) a = extras.getString("action");
            Bundle r = CmdProbe.run(ctx, a);
            log("CMD_CMD", String.valueOf(r.getString(NfcChannel.RESULT_TEXT)));
            return r;
        }

        // 2026-12-08（5.1.7）：只读的「开窗 60 s」模拟，用来验证周期制（docs/89）。
        // 只走 watch 三条只读接口（换号/唤醒/取帧），**不经过 Gate、不下发任何车控**。
        if ("sim_window".equals(method)) {
            if (!CmdProbe.callerAllowed()) {
                out.putBoolean(NfcChannel.RESULT_OK, false);
                out.putString(NfcChannel.RESULT_TEXT,
                        "拒绝：调用方 uid=" + android.os.Binder.getCallingUid() + "（仅允许 root/shell）");
                return out;
            }
            String text = WindowSim.start(ctx, arg);
            out.putBoolean(NfcChannel.RESULT_OK, !text.startsWith("ERR"));
            out.putString(NfcChannel.RESULT_TEXT, text);
            log("SIM_CMD", text);
            return out;
        }

        if (!NfcChannel.METHOD_NFC.equals(method) || extras == null) {
            out.putBoolean(NfcChannel.RESULT_OK, false);
            return out;
        }

        String kind = extras.getString(NfcChannel.EXTRA_KIND);
        switch (kind == null ? "" : kind) {
            case NfcChannel.KIND_HOOK: {
                String l1 = extras.getString(NfcChannel.EXTRA_L1);
                String l2 = extras.getString(NfcChannel.EXTRA_L2);
                String l3 = extras.getString(NfcChannel.EXTRA_L3);
                NfcLocalState.setHookLevel(ctx, l1, l2, l3);
                log("HOOK_STATE", "l1=" + l1 + "|l2=" + l2 + "|l3=" + l3);
                ok = true;
                break;
            }
            case NfcChannel.KIND_CARDS: {
                String json = extras.getString(NfcChannel.EXTRA_CARDS);
                int count = -1;
                try {
                    if (json != null) {
                        count = new JSONArray(json).length();
                    }
                } catch (Throwable t) {
                    log("CARDS_BAD_JSON", "err=" + t.getClass().getSimpleName());
                    ok = false;
                    break;
                }
                if (count < 0) {
                    log("DROP_NO_CARDS", "");
                    ok = false;
                    break;
                }
                NfcLocalState.setCards(ctx, json);
                log("CARDS", "count=" + count);
                // v3.1.6 默认选卡（方案甲）：重装 App 后 remote prefs 被清空、
                // selectedAid 变空 ⇒ 刷卡被 R-AID-7 直接忽略（用户体感「NFC 失效」）。
                // 卡列表恰好只有一张时自动选中它（写三键原子提交），免去手动选卡；
                // 多卡保持手动（同产品多卡无法自动判定哪张，见 docs/29 Q3）。
                if (count == 1) {
                    autoSelectSingleCard(ctx, json);
                }
                ok = true;
                break;
            }
            default:
                break;
        }

        out.putBoolean(NfcChannel.RESULT_OK, ok);
        if (ok) {
            // 同进程：让 UI 立刻重读 SP（含 HOOK 三态与卡列表），不等 onResume。
            UI_HANDLER.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        SettingsState.INSTANCE.reloadNfcLocal();
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
        return out;
    }

    /** 落进模块 App 自己的 events.log（256 KB 滚动，见 EventLog）。 */
    private static void log(String tag, String fields) {
        try {
            EventLog.INSTANCE.logExternal("INFO", tag, fields);
        } catch (Throwable ignored) {
        }
    }

    // ---- ContentProvider 必需方法（本通道只用 call()）----

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    /**
     * 默认选卡（方案甲，v3.1.6）：未选卡且卡列表恰好一张时自动选中。
     *
     * 【为什么不阻塞 binder 线程】`XposedServiceGate.awaitPrefs` 可能等桥绑定最多 1.5 s，
     * 而 `call()` 跑在 Provider 的 binder 线程上 —— _TX 阻塞会让 tsmclient 侧卡住。
     * 故丢到后台单线程；重复调用会被「selectedAid 已非空」短路，无害。
     */
    private static void autoSelectSingleCard(final Context ctx, final String json) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    android.content.SharedPreferences sp =
                            com.bydhooker.autostart.data.XposedServiceGate.INSTANCE.awaitPrefs(2000L);
                    if (sp == null) {
                        log("CARD_AUTOPICK_SKIP", "桥未绑定");
                        return;
                    }
                    String sel = sp.getString(
                            com.bydhooker.autostart.bridge.BridgeContract.KEY_NFC_SELECTED_AID, "");
                    if (sel != null && !sel.isEmpty()) {
                        return;  // 用户已手动选过，绝不覆盖
                    }
                    JSONArray arr = new JSONArray(json);
                    if (arr.length() != 1) {
                        return;  // 多卡/零卡：保持手动
                    }
                    org.json.JSONObject c = arr.getJSONObject(0);
                    String aid = c.optString("aid", "");
                    if (aid.isEmpty()) {
                        return;
                    }
                    com.bydhooker.autostart.data.XposedServiceGate.INSTANCE.writeNfcCard(
                            aid, c.optString("cid", ""), c.optString("name", ""));
                    log("CARD_AUTOPICK", "aid=" + aid + "|单卡自动选中");
                    EventLog.INSTANCE.info("NFC_CARD", "单卡自动选中（重装后免手动选卡）|aid=" + aid);
                } catch (Throwable t) {
                    log("CARD_AUTOPICK_ERR", t.getClass().getSimpleName());
                }
            }
        }, "bydhk-card-autopick").start();
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
