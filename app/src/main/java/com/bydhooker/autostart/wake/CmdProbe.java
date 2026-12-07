package com.bydhooker.autostart.wake;

import android.content.Context;
import android.os.Binder;
import android.os.Bundle;

import com.bydhooker.autostart.core.CommandSender;
import com.bydhooker.autostart.core.EventLog;
import com.bydhooker.autostart.core.Whitebox;
import com.bydhooker.autostart.crypto.WatchRequest;
import com.bydhooker.autostart.data.XposedServiceGate;
import com.bydhooker.autostart.model.Credential;

/**
 * **车控命令的 adb 试验入口**（5.0.15，2026-12-05）。
 *
 * 【为什么单独一个类，而不是塞进 {@link StatusSampler}】
 * `StatusSampler` 的 KDoc 与 `NfcWakeProvider` 的安全结论都写死了「只发两个只读 GET、
 * 不产生任何车控指令」。把会**真的开车门**的代码混进去，那条结论就变成谎话了。
 * 这里单列，并在 Provider 里对调用方 uid 做白名单，让「谁能开这个口子」一眼可查。
 *
 * 【安全边界（硬）】只接受 **root(0) / shell(2000)** 调用（`adb shell content call` 的 uid）。
 * 普通应用即便知道 authority 也调不动 —— `NfcWakeProvider` 是 exported 的，
 * 不加这道闸就等于把「远程开车门」的能力发给了手机里所有 App。
 *
 * 【语义】与生产路径完全一致：`CommandSender.sendUnlock/sendLock/...` ——
 * 同一条 watch 通道、同样 10 个字段、**只看受理**（`code==0`）、**不重试**、
 * 判定成功与否仍要靠车况复核。这里不回显任何凭据。
 */
public final class CmdProbe {

    private CmdProbe() {
    }

    /** 允许的 uid：root / shell。 */
    public static boolean callerAllowed() {
        int uid = Binder.getCallingUid();
        return uid == 0 || uid == 2000;
    }

    /**
     * @param action `unlock` / `lock` / `start` / `closeair`
     * @return 单行摘要：`动作=unlock 受理=true 响应=code=0 ...`（响应已脱敏截断）
     */
    public static Bundle run(Context ctx, String action) {
        Bundle out = new Bundle();
        String a = action == null ? "" : action.trim().toLowerCase();
        if (!callerAllowed()) {
            out.putBoolean(NfcChannel.RESULT_OK, false);
            out.putString(NfcChannel.RESULT_TEXT, "拒绝：调用方 uid=" + Binder.getCallingUid()
                    + "（仅允许 root/shell）");
            return out;
        }

        // 装配与 StatusSampler.prepare 同款：Provider 拉起的进程没有 Activity，
        // 不补 Whitebox 会直接 WHITEBOX_FAIL；不 awaitPrefs 会读到 null 凭据。
        try {
            EventLog.INSTANCE.ensureInit(ctx.getFilesDir());
        } catch (Throwable ignored) {
        }
        try {
            Whitebox.INSTANCE.ensureLoaded(ctx.getPackageCodePath(), ctx.getFilesDir().getParent());
        } catch (Throwable ignored) {
        }
        try {
            XposedServiceGate.INSTANCE.register();
            XposedServiceGate.INSTANCE.awaitPrefs(5_000L);
        } catch (Throwable ignored) {
        }

        Credential cred;
        try {
            cred = XposedServiceGate.INSTANCE.readCredential();
        } catch (Throwable t) {
            cred = null;
        }
        if (cred == null) {
            out.putBoolean(NfcChannel.RESULT_OK, false);
            out.putString(NfcChannel.RESULT_TEXT, "凭据未就绪（vault 与 remote prefs 都没有）");
            return out;
        }

        long t0 = System.currentTimeMillis();
        boolean accepted;
        try {
            switch (a) {
                case "unlock":
                    accepted = CommandSender.INSTANCE.sendUnlock(cred);
                    break;
                case "lock":
                    accepted = CommandSender.INSTANCE.sendLock(cred);
                    break;
                case "start":
                    accepted = CommandSender.INSTANCE.sendStart(cred);
                    break;
                case "closeair":
                    accepted = CommandSender.INSTANCE.sendCloseAir(cred);
                    break;
                default:
                    out.putBoolean(NfcChannel.RESULT_OK, false);
                    out.putString(NfcChannel.RESULT_TEXT,
                            "未知动作：" + a + "（只认 unlock/lock/start/closeair）");
                    return out;
            }
        } catch (Throwable t) {
            accepted = false;
            EventLog.INSTANCE.warn("CMD_PROBE", "动作=" + a + " 抛异常：" + t.getClass().getSimpleName());
        }
        long cost = System.currentTimeMillis() - t0;

        // 响应体原文（已脱敏、截断）由 WatchRequest 自己记过一份；这里只要单行结论。
        String text = "动作=" + a + " 受理=" + accepted + " 耗时=" + cost + "ms";
        EventLog.INSTANCE.info("CMD_PROBE", text);
        out.putBoolean(NfcChannel.RESULT_OK, accepted);
        out.putString(NfcChannel.RESULT_TEXT, text);
        out.putString("raw", accepted ? "accepted" : "rejected");
        return out;
    }

    /**
     * 只读暴露「当前会话里最近一次 remoteControl 的响应」，便于 adb 侧核对
     * `code=0` 之外还返回了什么（例如 `code=45` 的失败原因）。
     */
    public static String lastReply() {
        try {
            String s = WatchRequest.INSTANCE.getLastCtrlReply();
            return s == null || s.isEmpty() ? "(无)" : s;
        } catch (Throwable t) {
            return "(读取失败：" + t.getClass().getSimpleName() + ")";
        }
    }
}
