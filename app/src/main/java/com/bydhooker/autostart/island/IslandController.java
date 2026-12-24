package com.bydhooker.autostart.island;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * SystemUI 进程内的超级岛状态机（乙-B 升级版，单实例）。
 *
 * 【四态】S0 等待开门（仅 M1，倒计时）→ S1 上电中（严格按复核时长）→
 * S2 上电成功（带动画的勾，停留 1 s）→ 退出；失败/未确认 → S3。
 * M2 没有窗口期，直接由 SEND 事件进 S1。
 *
 * 【S1 严格按复核时长】S1 的结束完全由 VERIFY_OK / VERIFY_PENDING 事件驱动；
 * 这里设的 90 s 只是「事件丢失」的 watchdog，正常路径会被终态事件提前 cancel。
 *
 * 【归属包名】本通知由 SystemUI 自己 notify ⇒ 归属 com.android.systemui，
 * 由 FocusWhitelistHook 放行 canShowFocusState*。
 *
 * 【小图标】SystemUI 进程拿不到模块 APK 的资源 id，所以纯代码生成 alpha 白点，
 * 用 Icon.createWithBitmap 传入，不依赖任何模块资源。
 */
public final class IslandController {

    /**
     * 成功/失败动画时长已由真机实测校准（原估 700 ms 偏短，勾只显示 0.7 s 就被 cancel）：
     * `res/5X7.json`（face_recognition_success）与 `res/J40.json`（face_recognition_failed）
     * 均为 fr=60 / op=60 ⇒ 恰好 1.00 s。成功态再叠加用户拍板的 1 s 停留。
     */
    private static final long SUCCESS_ANIM_MS = 1000L;
    private static final long SUCCESS_HOLD_MS = 1000L;
    private static final long FAIL_HOLD_MS = 1800L;      // 1.0 s 动画播完 + 0.8 s 停留
    private static final long S1_WATCHDOG_MS = 90_000L;
    /** 仅解锁：UNLOCK_SEND 的 watchdog（解锁确认判据上限 8 s + 余量）。 */
    private static final long UNLOCK_WATCHDOG_MS = 20_000L;
    /** 仅解锁：「解锁未确认」要多留一会儿 —— 它承载"其实没解开"的信息，1.8 s 读不完。 */
    private static final long UNLOCK_PENDING_HOLD_MS = 5000L;

    /**
     * 「解锁未锁车」提醒：**与岛完全分离**的独立 channel / 独立 id。
     * 岛是过程动画（最长 90 s 自消、同 id 覆盖），这条要求留存到用户手动清除，
     * 混用 4242 会被下一次岛事件直接覆盖，等于没留（docs/45 §4）。
     */
    private static final int NOTIF_ID_WARN = 4243;
    private static final String CHANNEL_ID_WARN = "bydhk_unlock_warn";

    /**
     * 落锁结果留存通知（4.9.0，docs/53）。
     *
     * 成功与失败**分开 id、分开渠道**：成功是"知道了就行"的信息（静音 LOW），
     * 失败要能惊动人（复用「车辆安全提醒」HIGH，会响）。共用同一个 id 会让
     * "上一次成功"把"这一次失败"顶掉，或者反过来 —— 两种都不能接受。
     */
    private static final int NOTIF_ID_LOCK_OK = 4246;
    private static final int NOTIF_ID_LOCK_FAIL = 4247;
    /**
     * 「未落锁」通知（2026-12-07）：车还上电着，按配置不锁车。独立 id，
     * 既不能被"已锁车"（4246）覆盖，也不能顶掉"锁车失败"（4247）—— 三者的语义完全不同。
     */
    private static final int NOTIF_ID_LOCK_SKIP = 4248;
    private static final String CHANNEL_ID_LOCK_OK = "bydhk_lock_done";

    /** 落锁岛 S1 的兜底时长，与 `IslandPayload.LOCK_WATCHDOG_SEC` 保持一致（25 s）。 */
    private static final long LOCK_WATCHDOG_MS = 25_000L;

    private static final Handler H = new Handler(Looper.getMainLooper());

    /**
     * 去重水位：用**事件时间戳 ts**（各进程都取 System.currentTimeMillis()，可直接比较），
     * 不用 seq。原因（2026-11-14 00:3x 真机踩到）：
     * `seq` 是各进程内的自增计数器，只要有一个进程还在跑旧代码（进程级 ClassLoader
     * 在装包前就加载完），它发来的 seq 就必然小于水位 ⇒ 真实事件被长期静默丢弃，
     * 表现为「业务照跑、完全没有岛」，极难排查。ts 不受进程重启/代码版本影响。
     */
    private static volatile long sLastTs = -1L;
    /** 上一次事件是否真被接受（false = 被判为过期丢弃），仅用于 logcat 诊断。 */
    public static volatile boolean lastAccepted;
    private static volatile Context sCtx;
    private static volatile boolean sChannelReady;
    private static volatile boolean sWarnChannelReady;
    private static volatile boolean sLockOkChannelReady;

    private static final Runnable CANCEL = () -> {
        try {
            Context c = sCtx;
            if (c != null) {
                NotificationManager nm =
                        (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
                if (nm != null) {
                    nm.cancel(IslandPayload.NOTIF_ID);
                }
            }
        } catch (Throwable ignored) {
        }
    };

    private IslandController() {
    }

    /** 由 IslandBusHook 在 SystemUI 进程的 binder 线程调用。 */
    public static synchronized void onEvent(Context ctx, Bundle b) {
        if (ctx == null || b == null) {
            return;
        }
        try {
            long ts = b.getLong(IslandEvent.K_TS, System.currentTimeMillis());
            // 只丢「比上一条更旧」的事件；同毫秒重复照收（展示链幂等，最多刷新一次）
            if (ts < sLastTs) {
                lastAccepted = false;
                return;
            }
            sLastTs = ts;
            lastAccepted = true;

            String type = b.getString(IslandEvent.K_TYPE, "");
            String lockMode = b.getString(IslandEvent.K_LOCK_MODE, IslandEvent.LM_LOCK);
            // 6.1.34：缺省值按类型区分 —— 只有 LOCK_FAIL 缺省按 FK_BOTH；LOCK_REPORT 缺省=空串（成功）。
            String failKind = b.getString(IslandEvent.K_FAIL_KIND,
                    IslandEvent.TYPE_LOCK_FAIL.equals(type) ? IslandEvent.FK_BOTH : "");
            if (IslandEvent.TYPE_UNLOCKED_WARN.equals(type)) {
                // 【非岛事件】不进岛管线：既不能走 `IslandPayload.build`（会拼出一条
                // 没有 island 结构的畸形 JSON），也不能碰岛计时器 —— 否则
                // `H.removeCallbacks(CANCEL)` 会把正在播的 S3 岛的自动收岛定时器清掉，
                // 岛就永久挂在状态栏上了（docs/45 §10）。
                postUnlockedWarning(
                        ctx,
                        b.getString(IslandEvent.K_SOURCE, ""),
                        b.getInt(IslandEvent.K_WINDOW, 60));
                return;
            }
            if (IslandEvent.TYPE_LOCK_REPORT.equals(type)) {
                // 同上：落锁结果通知也不进岛管线（docs/53 §4）
                postLockReport(ctx, ts, lockMode, failKind);
                return;
            }
            if (IslandEvent.TYPE_LOCK_SKIP_POWERED.equals(type)) {
                // 2026-12-07：「未落锁（车仍上电）」同样不进岛管线 —— 它不是过程态，
                // 而是"这一次根本没发落锁"的事实，需要留存到用户看见
                postLockSkipped(ctx, ts);
                return;
            }

            sCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;

            H.removeCallbacks(CANCEL);

            if (IslandEvent.TYPE_CLOSE.equals(type)) {
                CANCEL.run();
                return;
            }

            long deadline = b.getLong(IslandEvent.K_DEADLINE, 0L);
            long elapsed = b.getLong(IslandEvent.K_ELAPSED, 0L);
            int window = b.getInt(IslandEvent.K_WINDOW, 60);

            String json = IslandPayload.build(type, ts, deadline, elapsed, window,
                    lockMode, failKind);
            Notification n = buildNotification(ctx, json, type, lockMode, failKind);

            NotificationManager nm =
                    (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            ensureChannel(nm);
            nm.notify(IslandPayload.NOTIF_ID, n);

            // 终态由事件驱动提前 cancel；这里的定时只是兜底
            if (IslandEvent.TYPE_VERIFY_OK.equals(type)) {
                H.postDelayed(CANCEL, SUCCESS_ANIM_MS + SUCCESS_HOLD_MS);
            } else if (IslandEvent.TYPE_SEND.equals(type)) {
                H.postDelayed(CANCEL, S1_WATCHDOG_MS);
            } else if (IslandEvent.TYPE_LOCK_SEND.equals(type)) {
                H.postDelayed(CANCEL, LOCK_WATCHDOG_MS);
            } else if (IslandEvent.TYPE_LOCK_OK.equals(type)) {
                H.postDelayed(CANCEL, SUCCESS_ANIM_MS + SUCCESS_HOLD_MS);
            } else if (IslandEvent.TYPE_UNLOCK_SEND.equals(type)) {
                // 3.4.11：解锁确认判据上限 8 s，watchdog 略放大作兜底
                H.postDelayed(CANCEL, UNLOCK_WATCHDOG_MS);
            } else if (IslandEvent.TYPE_UNLOCK_OK.equals(type)) {
                H.postDelayed(CANCEL, SUCCESS_ANIM_MS + SUCCESS_HOLD_MS);
            } else if (IslandEvent.TYPE_UNLOCK_PENDING.equals(type)) {
                H.postDelayed(CANCEL, UNLOCK_PENDING_HOLD_MS);
            } else if (IslandEvent.TYPE_OPEN.equals(type) || IslandEvent.TYPE_REFRESH.equals(type)) {
                H.postDelayed(CANCEL, window * 1000L + 3000L);
            } else {
                H.postDelayed(CANCEL, FAIL_HOLD_MS);
            }
        } catch (Throwable ignored) {
            // 展示链失败静默：SystemUI 绝不能被岛通知拖崩
            lastAccepted = false;
        }
    }

    private static Notification buildNotification(Context ctx, String json, String type,
                                                  String lockMode, String failKind) {
        Notification.Builder builder = new Notification.Builder(ctx, IslandPayload.CHANNEL_ID)
                .setSmallIcon(Icon.createWithBitmap(dot()))
                .setContentTitle(titleOf(type, lockMode, failKind))
                .setContentText(subjectOf(type))
                .setOngoing(false);
        Notification n = builder.build();
        n.extras.putString("miui.focus.param", json);
        // 【焦点通知身份标记（v3.3.4）】OS3 的判定是
        // `FocusUtils.isFocusNotification = extras.getBoolean("miui.focus.isFocus")
        //   || extras.getParcelable("miui.focus.rv") instanceof RemoteViews`
        // —— 只带 `miui.focus.param` 而没有这两者之一，通知会被当成**普通通知**：
        // 状态栏能看见，但永远进不了焦点/岛管线（2026-11-25 OS3 用户实测：
        // 出现「等待开门上电」通知却无岛）。我们不用 RemoteViews，所以补这个布尔位。
        // 系统侧 `FocusCoordinator` 处理时会 remove 它，属投递期标记，不会被反复消费。
        n.extras.putBoolean("miui.focus.isFocus", true);
        return n;
    }

    /** 岛通知的正文（第二行小字）：按事件族区分，别让落锁的岛写着"解锁自动上电"。 */
    private static String subjectOf(String type) {
        if (IslandEvent.TYPE_LOCK_SEND.equals(type)
                || IslandEvent.TYPE_LOCK_OK.equals(type)
                || IslandEvent.TYPE_LOCK_FAIL.equals(type)) {
            return "比亚迪离车落锁";
        }
        return "比亚迪解锁自动上电";
    }

    private static String titleOf(String type, String lockMode, String failKind) {
        if (IslandEvent.TYPE_LOCK_SEND.equals(type)) {
            return IslandEvent.LM_LOCK_POWER.equals(lockMode) ? "正在落锁下电" : "正在落锁";
        }
        if (IslandEvent.TYPE_LOCK_OK.equals(type)) {
            return IslandEvent.LM_LOCK_POWER.equals(lockMode) ? "锁车下电成功" : "锁车成功";
        }
        if (IslandEvent.TYPE_LOCK_FAIL.equals(type)) {
            return IslandPayload.lockFailTitle(failKind);
        }
        if (IslandEvent.TYPE_VERIFY_OK.equals(type)) {
            return "车辆已上电";
        }
        if (IslandEvent.TYPE_SEND.equals(type)) {
            return "正在上电";
        }
        if (IslandEvent.TYPE_UNLOCK_SEND.equals(type)) {
            return "正在解锁";
        }
        if (IslandEvent.TYPE_UNLOCK_OK.equals(type)) {
            return "解锁成功";
        }
        if (IslandEvent.TYPE_UNLOCK_PENDING.equals(type)) {
            return "解锁未确认";
        }
        if (IslandEvent.TYPE_UNLOCK_FAIL.equals(type)) {
            return "解锁失败";
        }
        if (IslandEvent.TYPE_OPEN.equals(type) || IslandEvent.TYPE_REFRESH.equals(type)) {
            return "等待开门上电";
        }
        return "上电未确认";
    }

    private static void ensureChannel(NotificationManager nm) {
        if (sChannelReady) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
                IslandPayload.CHANNEL_ID, "车辆上电状态", NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription("解锁自动上电的实时状态");
        nm.createNotificationChannel(ch);
        sChannelReady = true;
    }

    /**
     * 「解锁未锁车」提醒（`docs/45`）：普通通知，**不进岛管线**。
     *
     * 只由 `WindowManager.closeWindow` 在五个条件全中时触发（未下发 / 超时 /
     * 三击来源 / 锁值=未锁 / 锁值新鲜），这里只负责展示，不再做任何判定。
     * 不带 `miui.focus.param` / `miui.focus.isFocus` —— 带任何一个它就会变成岛。
     */
    private static void postUnlockedWarning(Context ctx, String source, int windowSeconds) {
        try {
            NotificationManager nm =
                    (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            ensureWarnChannel(nm);
            int win = windowSeconds > 0 ? windowSeconds : 60;
            String text = srcText(source) + "解锁后 " + win
                    + " 秒内未检测到开门，本次未上电。请确认车辆已锁好。";
            Notification n = new Notification.Builder(ctx, CHANNEL_ID_WARN)
                    .setSmallIcon(Icon.createWithBitmap(dot()))
                    .setContentTitle("车辆未上锁")
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setAutoCancel(true)
                    .setOngoing(false)
                    .setShowWhen(true)
                    .build();
            nm.notify(NOTIF_ID_WARN, n);
            android.util.Log.i("BYDHK", "WARN_POSTED|src=" + source + "|window=" + win);
        } catch (Throwable t) {
            // 展示链失败静默：提醒只是附加功能，绝不影响业务
            android.util.Log.w("BYDHK", "WARN_POST_FAIL|" + t.getClass().getSimpleName());
        }
    }

    private static String srcText(String source) {
        if ("triple".equals(source)) {
            return "三击电源键";
        }
        if ("nfc".equals(source)) {
            return "NFC 刷卡";
        }
        // 2026-11-26：BLE 来源（docs/46）此前落到默认分支被写成「App 解锁」，
        // 未锁车提醒的文案会张冠李戴。
        if ("ble".equals(source)) {
            return "靠近车辆";
        }
        return "App 解锁";
    }

    /**
     * 「未落锁」通知（2026-12-07）：车还上电着，按配置**不锁车**。
     *
     * 【为什么不复用 4246/4247】4246 = 已锁车、4247 = 锁车失败，本条是"没锁、
     * 也不打算锁"。共用 id 会让用户看到错误的事实（比如"已锁车"顶掉"未落锁"），
     * 而这恰恰是必须让人看见的那种状态（车还上电着、门可能没锁）。
     *
     * 走「车辆安全提醒」（HIGH）渠道，与 4247 一致 —— 它需要被注意到。
     * 文案按用户 2026-12-07 原话：标题「未落锁」，小字「HH:mm 车辆仍是上电状态，不落锁」。
     */
    private static void postLockSkipped(Context ctx, long ts) {
        try {
            NotificationManager nm =
                    (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            ensureWarnChannel(nm);
            final String time = new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(ts));
            final String body = time + " 车辆仍是上电状态，不落锁";
            Notification n = new Notification.Builder(ctx, CHANNEL_ID_WARN)
                    .setSmallIcon(Icon.createWithBitmap(dot()))
                    .setContentTitle("未落锁")
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setAutoCancel(true)
                    .setOngoing(false)
                    .setShowWhen(false)
                    .build();
            nm.notify(NOTIF_ID_LOCK_SKIP, n);
            android.util.Log.i("BYDHK", "LOCK_SKIP_POWERED_POSTED|ts=" + ts);
        } catch (Throwable t) {
            // 展示链失败静默：通知只是附加功能，绝不影响落锁判定本身
            android.util.Log.w("BYDHK", "LOCK_SKIP_POST_FAIL|" + t.getClass().getSimpleName());
        }
    }

    /**
     * 落锁结果通知（4.9.0，`docs/53` §6）。
     *
     * 【为什么不复用 4243】那是"解锁未锁车"的警告，语义与"已锁车"相反，共用 id 会互相覆盖，
     * 而且成功/失败需要的打扰级别完全不同。这里：成功 → 4246（静音 LOW，可留存）；
     * 失败 → 4247（复用「车辆安全提醒」HIGH，会响）。
     *
     * 【成功时顺手 cancel 4243】否则会出现"车辆未上锁"和"已锁车"两条通知同时挂着。
     *
     * @param lockMode `"lock"` / `"lockpower"`
     * @param failKind 空串 = 成功；否则见 `IslandEvent.FK_*`
     */
    private static void postLockReport(Context ctx, long ts, String lockMode, String failKind) {
        try {
            NotificationManager nm =
                    (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            final boolean lockPower = IslandEvent.LM_LOCK_POWER.equals(lockMode);
            final boolean ok = failKind == null || failKind.isEmpty();
            final String time = new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(ts));

            final String title;
            final String body;
            if (ok) {
                title = lockPower ? "已锁车下电" : "已锁车";
                body = time + (lockPower ? " 锁车下电成功" : " 锁车成功");
            } else if (IslandEvent.FK_POWER.equals(failKind)) {
                title = "下电失败";
                body = time + " 已锁车，下电未确认，请检查车辆状态";
            } else if (IslandEvent.FK_POWER_SKIPPED.equals(failKind)) {
                title = "下电未执行";
                body = time + " 已锁车，速度未知未下发下电";
            } else if (IslandEvent.FK_BOTH.equals(failKind)) {
                title = "锁车下电失败";
                body = time + " 锁车下电失败，请检查车辆状态";
            } else if (IslandEvent.FK_LOCK_POWER_OK.equals(failKind)) {
                title = "锁车失败";
                body = time + " 锁车失败，请检查车辆状态（下电已生效）";
            } else {
                title = "锁车失败";
                body = time + " 锁车失败，请检查车辆状态";
            }

            final String channel = ok ? CHANNEL_ID_LOCK_OK : CHANNEL_ID_WARN;
            if (ok) {
                ensureLockOkChannel(nm);
            } else {
                ensureWarnChannel(nm);
            }
            Notification n = new Notification.Builder(ctx, channel)
                    .setSmallIcon(Icon.createWithBitmap(dot()))
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setCategory(Notification.CATEGORY_STATUS)
                    .setAutoCancel(true)
                    .setOngoing(false)
                    .setShowWhen(false)
                    .setOnlyAlertOnce(false)
                    .build();
            nm.notify(ok ? NOTIF_ID_LOCK_OK : NOTIF_ID_LOCK_FAIL, n);
            if (ok) {
                // 已经锁上了，"车辆未上锁"这条旧警告就不该再挂着
                nm.cancel(NOTIF_ID_WARN);
            }
            android.util.Log.i("BYDHK", "LOCK_REPORT_POSTED|mode=" + lockMode
                    + "|fail=" + failKind + "|ok=" + ok);
        } catch (Throwable t) {
            // 展示链失败静默：通知只是附加功能，绝不影响落锁本身
            android.util.Log.w("BYDHK", "LOCK_REPORT_FAIL|" + t.getClass().getSimpleName());
        }
    }

    /**
     * 成功类落锁通知的渠道：**静音**（IMPORTANCE_LOW，无声音、无横幅）。
     *
     * 人在车边走开的时候锁个车还要"叮"一声会很烦；要惊动人的场景（失败）走
     * 「车辆安全提醒」那条 HIGH 渠道（`docs/53` D3）。
     */
    private static void ensureLockOkChannel(NotificationManager nm) {
        if (sLockOkChannelReady) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID_LOCK_OK, "车辆落锁状态", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("离车自动落锁 / 锁车下电的成功记录");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        sLockOkChannelReady = true;
    }

    private static void ensureWarnChannel(NotificationManager nm) {
        if (sWarnChannelReady) {
            return;
        }
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID_WARN, "车辆安全提醒", NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription("解锁后未上电、车辆仍处于解锁状态时的提醒");
        ch.setShowBadge(true);
        nm.createNotificationChannel(ch);
        sWarnChannelReady = true;
    }

    /** 24x24 alpha 白点；状态栏小图标必须是纯 alpha 形状。 */
    private static Bitmap dot() {
        Bitmap bm = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        c.drawCircle(12f, 12f, 10f, p);
        return bm;
    }
}
