package com.byd.ble.channel.utils;

/**
 * 原厂 so 在造帧前会 `FindClass("com.byd.ble.channel.utils.SignCheck")` 并调用它 ——
 * 这是唯一一道**运行期**的签名/完整性门。
 *
 * 【为什么必须有这个类】`libJniBtLib.so` 的造帧函数（createKaFrame / createAuthPwdFrame /
 * createAuthUserIdFrame / createCtrlCmdFrameWithUserInfo）第一步就找这个类；找不到直接抛
 * `ClassNotFoundException`，一帧也造不出来（实测：crc32 能算、造帧全抛）。
 *
 * 【字段与行为】逐行对照 `research/车控逆向/evidence/jadx/.../SignCheck.java`：
 * 一个 `realCer` 字符串 + `check()` 恒真。**这里保持原样**（含那段证书摘要常量），
 * 因为不知道 so 是读字段还是调方法；照抄最不容易踩空。
 *
 * ⚠ 这个类只服务于"让原厂造帧库跑起来"，不参与任何判据，也不代表我们绕过了什么校验：
 * 原厂 App 里它本来就恒返回 true。
 */
public class SignCheck {

    private static final String TAG = "BYD.SignCheck";

    /** 原厂值（证书摘要）。so 若比较它，这里与原厂一致才不会被判非官方。 */
    public String realCer = "03:E9:5B:3E:E3:53:6E:55:18:BE:E8:68:35:A2:8A:C8:B3:06:7F:D3";

    public boolean check() {
        android.util.Log.i(TAG, "SignCheck.check() invoked by native -> true");
        return true;
    }
}
