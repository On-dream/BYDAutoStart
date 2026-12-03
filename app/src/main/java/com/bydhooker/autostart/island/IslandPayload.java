package com.bydhooker.autostart.island;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * 超级岛 {@code miui.focus.param} JSON 构造（纯 JVM，零第三方依赖）。
 *
 * 【动画】全部复用系统内置 Lottie 资源名（本机反编译 LottieResUtils.smali
 * 实测存在），不用自画 Bitmap、不引 Lottie 库、不受 100KB/HTTPS 图片限制：
 *   S0 hourglass（循环） / S1 car_loading（循环）
 *   S2 face_recognition_success（带动画的勾，只播一次）
 *   S3 face_recognition_failed
 *
 * 【存活时长】
 *   S0 islandTimeout = windowSeconds（随设置页可调）
 *   S1 islandTimeout = 90 s —— 只作事件丢失的 watchdog，正常路径由
 *      VERIFY_OK / VERIFY_PENDING 事件立即 cancel（用户拍板「严格按复核时长走」）
 *   S2 / S3 15 s，且由 SystemUI 侧 Handler 定时 cancel 兜底
 *   param_v2.timeout 单位【分钟】（官方默认 720 必须显式改小）
 */
public final class IslandPayload {

    public static final int NOTIF_ID = 4242;
    public static final String CHANNEL_ID = "bydhk_island";

    private static final String ANIM_WAIT = "hourglass";
    private static final String ANIM_SENDING = "car_loading";
    // 用 `_small` 版：非 small 的 success/failed 画布是 456×456，图形只占画布一部分，
    // 系统按画布等比缩放 ⇒ 真机上勾/叉只有约 10dp，显得极小。_small 画布 104×104，
    // 与 hourglass(66)/car_loading(42) 同一量级，图形能填满图标框。
    private static final String ANIM_OK = "face_recognition_success_small";
    private static final String ANIM_FAIL = "face_recognition_failed_small";

    /** S1 watchdog：复核上限 60 s + 30 s 余量（docs/37 §8.10）。 */
    private static final int S1_WATCHDOG_SEC = 90;

    /** 仅解锁：UNLOCK_SEND 的 watchdog（解锁确认判据上限 8 s + 余量）。 */
    private static final int UNLOCK_WATCHDOG_SEC = 20;

    /**
     * 落锁（4.9.0）：LOCK_SEND 的 watchdog。
     *
     * 最坏路径 = 上锁 ~2 s + 间隔 1.5 s + 下电 ~2 s + 下电复核 12 s ≈ 18 s，取 25 s 兜底。
     * 正常路径由 LOCK_OK / LOCK_FAIL 立即 cancel，这个值只在事件丢失时生效。
     */
    private static final int LOCK_WATCHDOG_SEC = 25;

    private IslandPayload() {
    }

    /**
     * @param type          IslandEvent.TYPE_*
     * @param ts            事件时间（ms）
     * @param deadline      窗口截止（ms，仅 S0 用）
     * @param elapsed       VERIFY_OK 的下发→确认耗时（ms）
     * @param windowSeconds 当前开窗时长（秒，S0 用）
     */
    public static String build(String type, long ts, long deadline, long elapsed,
                               int windowSeconds) throws JSONException {
        return build(type, ts, deadline, elapsed, windowSeconds, null, null);
    }

    /**
     * 带落锁字段的版本（4.9.0，docs/53）：{@code lockMode} / {@code failKind} 只对 LOCK_* 有意义。
     */
    public static String build(String type, long ts, long deadline, long elapsed,
                               int windowSeconds, String lockMode, String failKind)
            throws JSONException {
        boolean s0 = IslandEvent.TYPE_OPEN.equals(type) || IslandEvent.TYPE_REFRESH.equals(type);
        boolean s1 = IslandEvent.TYPE_SEND.equals(type);
        boolean s2 = IslandEvent.TYPE_VERIFY_OK.equals(type);
        boolean uSend = IslandEvent.TYPE_UNLOCK_SEND.equals(type);
        boolean uOk = IslandEvent.TYPE_UNLOCK_OK.equals(type);
        boolean uPending = IslandEvent.TYPE_UNLOCK_PENDING.equals(type);
        boolean uFail = IslandEvent.TYPE_UNLOCK_FAIL.equals(type);
        boolean lSend = IslandEvent.TYPE_LOCK_SEND.equals(type);
        boolean lOk = IslandEvent.TYPE_LOCK_OK.equals(type);
        boolean lFail = IslandEvent.TYPE_LOCK_FAIL.equals(type);
        boolean lockPower = IslandEvent.LM_LOCK_POWER.equals(lockMode);

        String anim;
        boolean loop;
        /**
         * 岛**胶囊右侧**那行字（bigIslandArea.textInfo.title）。
         *
         * 【为什么必须单独一个变量】3.4.11 加解锁类型时只设了 title/content/ticker
         * （那是通知栏的标题与正文），胶囊右侧仍由 s0/s1/s2 三元表达式推导 ⇒
         * 解锁类型三个 flag 全 false，落到兜底 "未确认"。
         * 真机现象：UNLOCK_SEND 时岛显示「未确认」+ 加载圈，用户以为没在做解锁；
         * UNLOCK_OK 也是「未确认」，看起来像失败。2026-11-27 20:32 截图复现。
         */
        String right;
        String title;
        String content;
        String ticker;
        int islandTimeout;

        if (s0) {
            anim = ANIM_WAIT;
            loop = true;
            title = "等待开门上电";
            content = "打开主驾门即自动上电";
            ticker = "等待开门";
            right = "等待开门";
            islandTimeout = windowSeconds > 0 ? windowSeconds : 60;
        } else if (s1) {
            anim = ANIM_SENDING;
            loop = true;
            title = "正在上电";
            content = "启动指令已下发，等待车况确认";
            ticker = "正在上电";
            right = "上电中";
            islandTimeout = S1_WATCHDOG_SEC;
        } else if (uSend) {
            // 3.4.11：仅解锁（bleAutoPower 关）——解锁指令下发中
            anim = ANIM_SENDING;
            loop = true;
            title = "正在解锁";
            content = "解锁指令下发中";
            ticker = "正在解锁";
            right = "正在解锁";
            islandTimeout = UNLOCK_WATCHDOG_SEC;
        } else if (uOk) {
            // 判据 = 车端真实执行（回执 code=0 或门锁 2→1），不是云端受理
            anim = ANIM_OK;
            loop = false;
            title = "解锁成功";
            content = "命中→确认 " + elapsed + " ms";
            ticker = "解锁成功";
            right = "解锁成功";
            islandTimeout = 15;
        } else if (uPending) {
            // 冷车"云端受理≠车端执行"的已知场景（UNLOCK_NO_EFFECT）：不谎报成功
            anim = ANIM_SENDING;
            loop = false;
            title = "解锁未确认";
            content = "已受理，未确认车端执行";
            ticker = "解锁未确认";
            right = "未确认";
            islandTimeout = 15;
        } else if (uFail) {
            anim = ANIM_FAIL;
            loop = false;
            title = "解锁失败";
            content = "指令未被受理";
            ticker = "解锁失败";
            right = "解锁失败";
            islandTimeout = 15;
        } else if (lSend) {
            // 4.9.0 离车落锁：通过车速闸门、即将下发上锁
            anim = ANIM_SENDING;
            loop = true;
            title = lockPower ? "正在落锁下电" : "正在落锁";
            content = lockPower ? "上锁指令已下发，随后下电" : "上锁指令已下发";
            ticker = title;
            right = lockPower ? "落锁下电中" : "落锁中";
            islandTimeout = LOCK_WATCHDOG_SEC;
        } else if (lOk) {
            // 判据 = 落锁后车况复核（doorLockFL==2；开了下电时还要 powerGear!=3），不看 code==0
            anim = ANIM_OK;
            loop = false;
            title = lockPower ? "锁车下电成功" : "锁车成功";
            content = title;
            ticker = title;
            right = title;
            islandTimeout = 15;
        } else if (lFail) {
            // 失败种类决定文案（docs/53 §7）：锁车失败 / 下电失败 / 锁车下电失败 / 下电未执行
            anim = ANIM_FAIL;
            loop = false;
            title = lockFailTitle(failKind);
            content = lockFailContent(failKind);
            ticker = title;
            // 【右侧必须给具体种类，不能只写"失败"】胶囊右侧是用户第一眼看到的位置，
            // 笼统的"失败"会让人分不清是锁没锁上还是电没下去（真机上就踩到过这个观感问题）。
            right = title;
            islandTimeout = 15;
        } else if (s2) {
            anim = ANIM_OK;
            loop = false;
            title = "车辆已上电";
            content = "复核通过（下发后 " + elapsed + " ms）";
            ticker = "车辆已上电";
            right = "已上电";
            islandTimeout = 15;
        } else {
            anim = ANIM_FAIL;
            loop = false;
            title = "上电未确认";
            content = "指令未被受理或车况未确认上电";
            ticker = "上电未确认";
            right = "未确认";
            islandTimeout = 15;
        }

        JSONObject v2 = new JSONObject();
        v2.put("protocol", 3);
        v2.put("business", "byd_autostart");
        v2.put("updatable", true);
        // 用户拍板：S2 不弹展开态；全过程都不自动展开，避免打扰
        v2.put("islandFirstFloat", false);
        v2.put("enableFloat", false);
        v2.put("timeout", 2);
        v2.put("ticker", ticker);
        v2.put("aodTitle", ticker);
        v2.put("filterWhenNoPermission", false);

        JSONObject base = new JSONObject();
        base.put("type", 1);
        base.put("title", title);
        base.put("content", content);
        v2.put("baseInfo", base);

        JSONObject island = new JSONObject();
        island.put("islandProperty", 1);
        island.put("islandTimeout", islandTimeout);

        JSONObject left = new JSONObject();
        left.put("type", 1);
        left.put("picInfo", pic(anim, loop));

        JSONObject big = new JSONObject();
        // 胶囊宽度是固定的（真机实测：内容再少也不收缩），所以右侧必须始终有内容才平衡。
        // 布局与 S0 同构：左＝图标（+S0 的标题），右＝计时器（S0）/ 状态文字（S1~S3）。
        if (s0) {
            JSONObject leftText = new JSONObject();
            leftText.put("title", "等待开门");
            leftText.put("showHighlightColor", true);
            left.put("textInfo", leftText);
        }
        big.put("imageTextInfoLeft", left);
        if (s0 && deadline > ts) {
            JSONObject timer = new JSONObject();
            timer.put("timerType", -1);
            timer.put("timerSystemCurrent", ts);
            timer.put("timerWhen", deadline);
            JSONObject digit = new JSONObject();
            // `content` 是数字后面的单位文案，留空则只显示系统计时器本身（00:50）。
            // 反编译 IslandSameWidthDigitViewHolder.smali:723-737 / 1550-1580 证实该字段
            // 为 null 时走「无内容」分支（宽度 0、不加间隔），不会崩也不会留空隙。
            // 用户 2026-11-13 23:4x 实机看过后拍板：去掉「秒」。
            digit.put("timerInfo", timer);
            big.put("sameWidthDigitInfo", digit);
        } else {
            // 含「S0 但没拿到 deadline」的兜底，保证右侧永不空白
            JSONObject rightText = new JSONObject();
            rightText.put("title", right);
            rightText.put("showHighlightColor", true);
            big.put("textInfo", rightText);
        }
        island.put("bigIslandArea", big);

        JSONObject small = new JSONObject();
        small.put("picInfo", pic(anim, loop));
        island.put("smallIslandArea", small);
        v2.put("param_island", island);

        JSONObject root = new JSONObject();
        root.put("param_v2", v2);
        return root.toString();
    }

    /**
     * 落锁失败的标题（4.9.0，docs/53 §7）。**必须按种类分开** —— 用户要求"能区分是锁车失败
     * 还是下电失败还是全都失败"，笼统写一句"锁车下电失败"会把"车其实锁上了、只是下电慢"
     * 说成没锁上，比不说更糟。
     */
    public static String lockFailTitle(String failKind) {
        if (IslandEvent.FK_POWER.equals(failKind)) {
            return "下电失败";
        }
        if (IslandEvent.FK_POWER_SKIPPED.equals(failKind)) {
            return "下电未执行";
        }
        if (IslandEvent.FK_BOTH.equals(failKind)) {
            return "锁车下电失败";
        }
        // FK_LOCK / FK_LOCK_POWER_OK / 缺省
        return "锁车失败";
    }

    private static String lockFailContent(String failKind) {
        if (IslandEvent.FK_POWER.equals(failKind)) {
            return "已上锁，下电未确认";
        }
        if (IslandEvent.FK_POWER_SKIPPED.equals(failKind)) {
            return "已上锁，速度未知未下发下电";
        }
        if (IslandEvent.FK_LOCK_POWER_OK.equals(failKind)) {
            return "上锁未确认，但下电已生效";
        }
        if (IslandEvent.FK_BOTH.equals(failKind)) {
            return "上锁与下电均未确认";
        }
        return "上锁未确认";
    }

    /** type=2 + 系统动画名：SystemUI 的 getLottieRes() 会解析到 R$raw 的 Lottie JSON。 */
    private static JSONObject pic(String anim, boolean loop) throws JSONException {
        JSONObject p = new JSONObject();
        p.put("type", 2);
        p.put("pic", anim);
        p.put("autoplay", true);
        p.put("loop", loop);
        return p;
    }
}
