package com.byd.aeri.projectCore.bluetooth.btkey.codec;

/**
 * 原厂造帧库（`libJniBtLib.so`）的 JNI 声明**复刻**。
 *
 * 【为什么需要这个类】so 里的方法是通过 `RegisterNatives` 动态注册到
 * `com.byd.aeri.projectCore.bluetooth.btkey.codec.BtJniUtils` 这个**类名**上的
 * （符号表被剥+加壳，只剩字符串池里能找到方法名）。
 * 所以要调用它，必须在自己的 APK 里放一个**同名、同签名**的类 —— JNI 只认名字，
 * 不认是谁的 APK。这也解释了为什么车控类 App 能直接用官方库。
 *
 * ⚠ 只声明**确定会用到**的重载，且签名必须与 so 注册的完全一致；
 * 多声明一个不存在的签名不会报错（只是调不通），但写错已有签名会让该重载失效。
 * 签名来源：`research/车控逆向/evidence/jadx/.../BtJniUtils.java`（逐行对照）。
 *
 * ⚠ 这个类**不参与任何判据**，只在自检/legacy 握手链路里被调用。
 * 加载失败必须静默降级（见 `ble/legacy/LegacyJni.kt`）。
 *
 * ⚠ **调用是有代价的**：实测 `createCtrlCmdFrameWithUserInfo(byte[], int, String)`
 * 这个重载在库里实现错误，会把 int 当 jstring 传给 `GetStringUTFChars`，
 * CheckJNI 直接 abort 整个进程。所以任何"第一次调用"都必须放在独立进程里试
 * （原独立进程探针服务 `JniProbeService` 已随 6.2.4 探针清理删除，恢复探测时须重建隔离进程）。
 */
public final class BtJniUtils {

    private BtJniUtils() {
    }

    // ───────────── 校验 ─────────────

    /** CRC-8。2 参版实测结果**不稳定**（同一输入两次运行不同），不要用；用 3 参版。 */
    public static native int crc8(byte[] b, int n);

    public static native int crc8(byte[] b, int start, int n);

    public static native int crc32(byte[] b, int n);

    /** 本地自检：老钥匙链路**只记日志不拦截**（真实扫码钥匙恒返回 0）。 */
    public static native int checkIkeyValid(String phone, String pwd, int verifyCode);

    // ───────────── 握手帧（legacy 老钥匙） ─────────────

    public static native byte[] createWakeUpFrame();

    public static native byte[] createVersionFrame();

    /** KA 帧，无参版（探测重载之一）。 */
    public static native byte[] createKaFrame();

    /**
     * ★ 2026-12-10（qinl 源码 3.14.79 实证）：老钥匙握手链路用的是**三参版**
     * `createKaFrame(0,0,0)` —— 注释原文「KA 帧：`createKaFrame(0,0,0)` 即老钥匙
     * 握手链路那份」。无参版只是探测用的备胎。
     */
    public static native byte[] createKaFrame(int a, int b, int c);

    /**
     * ★ 2026-12-10（qinl 源码 3.14.79/3.15.116 实证）：老钥匙握手**第一步**是
     * `setBluetoothVersion(...) + clearVerifyCode()`，然后才造帧。
     * legacy → `setBluetoothVersion(getBleProtocol())`（标准协议）；
     * DK → `setBluetoothVersion(getBleTransitionProtocol())`（过渡协议）。
     * 硬编码错版本会污染车机会话，后续帧全被拒。
     */
    public static native int setBluetoothVersion(int version);

    public static native int getBleProtocol();

    public static native int getBleTransitionProtocol();

    /** 认证结果解析（DK 族用；legacy 不走它）。 */
    public static native int parseAuthResultFrame(byte[] recvData);

    public static native byte[] createUserIdFrame(String phone);

    /**
     * UserId 帧的其它重载。
     *
     * ⚠ 实测：qinl 那份 so **没有**注册 1 参的 `createUserIdFrame(String)` ——
     * 调用报 `UnsatisfiedLinkError`（方法名没注册，不是参数不对）。
     * 所以同一个语义要用多个重载名去撞，直到某个能调通。
     */
    public static native byte[] createUserIdFrame(String phone, int i);

    public static native byte[] createUserIdFrame(byte[] bArr);

    public static native byte[] createUserIdFrame(byte[] bArr, int i);

    public static native byte[] createAuthUserIdFrame(String phone, int i);

    public static native byte[] createAuthUserIdFrame(byte[] bArr);

    public static native byte[] createAuthUserIdFrame(byte[] bArr, int i);

    public static native byte[] createPwdFrame(String pwd);

    /**
     * 同名方法的**旧命名**（qinl 的 3.26.116 包里注册的是这套名字）。
     *
     * 实测：qinl 那份 so 对 `createAuthPwdFrame(pwd)` 能返回合法 20B 帧（`5B B5 C0 F3 … F5 FA`），
     * 而新版 APK 的声明里写的是 `createPwdFrame`。两个构建**方法名不同**，
     * 所以两套都声明 —— 多声明一个没注册的名字只是调不通，不会影响另一个。
     * 运行期由 [LegacyJni] 按"先新名、失败再旧名"试。
     */
    public static native byte[] createAuthPwdFrame(String pwd);

    public static native byte[] createAuthUserIdFrame(String phone);

    public static native byte[] createAuthKaFrame(byte[] key, int seq, byte[] extra);

    // ───────────── 应答解析 ─────────────

    public static native byte getBtResponseCodeVersion();

    public static native byte getBtResponseCodeKA();

    public static native byte getBtResponseCodeBtKeyUserInfo();

    /**
     * PwdCheck 请求码（legacy 认证应答里 ctrl 字段的期望值）。
     * so 符号池里有此名；若未注册则我们的调用方兜底 0x07（qinl 记录值）。
     */
    public static native byte getBtReqCodePwdCheck();

    public static native byte getBtResponseCodeExchangeRandom();

    public static native byte getBtResponseCodeNewBtKeyAuth();

    public static native byte parseRespTypeCodeResult(byte[] payload);

    public static native byte parseRespCtrlCodeResult(byte[] payload);

    /**
     * ★ 2026-12-10（qinl onCtrlReply 同款三件套）——**控车回执的官方解析**。
     *
     * 此前我们按字节位置猜（payload[2]=回显 / payload[3]=结果），而 qinl 是用这三个
     * 函数解的。其中 [parseDoorStates] 尤其关键：回执里带**门锁状态位**，
     * 它是"车机到底执行没执行"的硬证据（比"结果=1"硬得多）。
     */
    public static native byte parseCmdType(byte[] payload);

    public static native byte parseCtrlCmdResult(byte[] payload);

    public static native byte parseDoorStates(byte[] payload);

    public static native int parseVersion(byte[] payload);

    public static native int parseG2(byte[] payload);

    public static native int parseVerifyCode(byte[] payload);

    public static native int isUserInfoAuthPass(byte[] payload);

    /** 把 KA 应答里的 g2 喂进会话（**UserId/Pwd 帧的密文靠它派生**，不调用会造出错误帧）。 */
    public static native void setSocG2(int g2);

    public static native void clearVerifyCode();

    // ───────────── 指令码（控车 cmd 的权威取值；不连车就能问） ─────────────
    //
    // ★ 2026-12-10 21:10（qinl 3.21.26 APK + 3.26.116 源码双证）：
    //   so 里静态注册了整整一族 `Java_..._getCtrlCodeXxx` —— 在
    //   arm64-v8a/libJniBtLib.so 的字符串池里数得出 **44 个**（含遥控行驶 VOT、
    //   UWB、云辇等），qinl 的 dex 里只取了其中最常用的 8 个。
    //
    //   结论：**控车 cmd 码不是猜的、也不是硬编码的，是向库要的**。
    //   qinl 自己就走这条（dex 能看到 getCtrlCode* 调用 + `BLE_CMD_UNLOCK/LOCK/
    //   LOCATE/TRUNK_OPEN/TRUNK_CLOSE` 常量），它从不写死 0x05/0x04 ——
    //   这也解释了为什么我们之前靠日志反推的那几个常量一直对不齐。
    //
    //   这些 getter 只返回常量、不碰会话状态，**不需要连车、不需要 pwd/g2**，
    //   所以这是"离线拿指令表"的正路。第一次调用仍走独立进程探针确认不致命。

    public static native int getCtrlCodeLock();

    public static native int getCtrlCodeUnlockFourDoors();

    public static native int getCtrlCodeOpenEleRearDoor();

    public static native int getCtrlCodeCloseEleRearDoor();

    public static native int getCtrlCodeRiseAutoWindow();

    public static native int getCtrlCodeSearchAuto();

    public static native int getCtrlCodeFlashLight();

    public static native int getCtrlCodeStartEngineNotToDrive();

    // ───────────── 状态帧订阅（老钥匙走 so 密封，2026-12-13） ─────────────
    //
    // ★★★ 为什么必须有这一步：车机**不会**主动推车况帧。
    //   qinl 源码（AdvancedConfig `ble.stateSubEnable`）原文：
    //   「认证通过后自动订阅车况帧，车机按 interval 连推 —— 档位、启动熄火、车门、锁态全在帧里。
    //     这是车况实时反馈的根。」
    //   订阅面（老钥匙）：**0x23 + 0x28 + 0x32 + 0x36**，全部走 so 密封（与原厂链路同一条路）。
    //
    //   这解释了我们探针历次 report 的「0x23/0x28/0x32/0x36 一帧都没来」——
    //   不是车机不推，是我们从来没订阅过。
    //
    // 签名来源：arm64 so 的 mangled 名 `_Z26createAutoStateUploadFrameP7_JNIEnvhiPhm`
    //   → (JNIEnv*, **unsigned char**, int, byte*, size_t) = Java `(boolean, int)` → byte[]。
    //   第一个参数 true=订阅 / false=退订；第二个是车机上报周期（秒。
    //   qinl 官方在 4/5 之间交替，我们固定 5（0x28 最慢 5s/帧）。

    /** 0x23 主状态：电源挡位 / 启动态 / 车门 / 刹车位。 */
    public static native byte[] createAutoStateUploadFrame(boolean on, int intervalSec);

    /** 0x28 TCP 状态（老钥匙族）：含 mCarDoorState 车门开合位图。 */
    public static native byte[] createAutoTCPStateUploadFrame(boolean on, int intervalSec);

    /** 0x32 车况帧B（NT 族）：锁态 / 车窗 / p[10] 档位态。 */
    public static native byte[] createNTAutoStateUploadFrame(boolean on, int intervalSec);

    /** 0x36 车身 V3 位域（NT 族）：p[1]&7 电源挡位、p[2]&0xF 档位态（1P/2R/3N/4D）。 */
    public static native byte[] createNTAutoTCPStateUploadFrameV3(boolean on, int intervalSec);

    // ───────────── 车控帧的**原生主路径**（qinl 3.26.116 源码实证，2026-12-11） ─────────────
    //
    // ★★★ qinl 的注释把两条路写得非常清楚：
    //   ```
    //   车控帧（原生链路）：functionId(9001 解锁 / 9002 锁车 …) → 车控命令码 → 车控帧。
    //   实现口径：
    //     byte cmd = getCmdCtrlCode(functionId); if (cmd == -1) return null;
    //     return createCtrlCmdFrameLocal(cmd);
    //   ```
    //   以及它在握手清单里标注：
    //   ```
    //   → createCtrlCmdFrameWithUserInfo(cmd, uid, pwd)   控制帧（备用；主用纯软件 ctrlFrameCrc）
    //   ```
    //
    //   也就是说：**`createCtrlCmdFrameWithUserInfo` 是备用路径**，我们却一直当主路在用，
    //   还为了第 2 参 userId 该传 "10" 还是手机号猜了半天（见 LegacyDirectProbe.Cfg）。
    //   正路是 `createCtrlCmdFrameLocal(cmd)` —— 「走默认用户信息」，即 so 内部由
    //   `setSocG2` + 本次认证建立的会话身份，**根本不需要外部传 userId**。
    //
    //   这同时解释了车机为什么回 0x24 却不动作：备用路径的帧结构它能解开（回显 cmd 都对），
    //   但用户信息是我们硬塞的，与它认的会话身份不一致。

    /** 车控项 functionId(9001 解锁 / 9002 锁车 …) → 车控命令码；返回 -1（=0xFF）表示不支持。 */
    public static native byte getCmdCtrlCode(int functionId);

    // `createCtrlCmdFrameLocal(byte)` 已有声明（在"控车帧"一节内），这里不重复。

    // ───────────── 控车帧（多重重载；哪个能用要实测） ─────────────

    // ★ 2026-12-10：删除重载 (byte[], int, String) —— qinl 源码清单里没有它，
    //   且本类头注释早有记录：该重载在库里把 int 当 jstring 传 GetStringUTFChars，
    //   CheckJNI 直接 abort 整个进程。声明留着就是误调隐患，按 qinl 清单对齐删掉。

    /** 变体（qinl 探测清单同款；第 1 参 byte[]、第 2 参 String、第 3 参 int）。 */
    public static native byte[] createCtrlCmdFrameWithUserInfo(byte[] kaKey, String cmdCode, int userId);

    /** ★ 真机实测官方签名（qinl 3.9.29 实锤）：userId 传**车主 11 位手机号**（uid11），kaKey 传 pwd hex。 */
    public static native byte[] createCtrlCmdFrameWithUserInfo(byte b, String str, String str2);

    public static native byte[] createCtrlCmdFrameWithUserInfo(String str, int cmd, int i2);

    public static native byte[] createCtrlCmdFrameWithUserInfo(String str, int cmd, String str2);

    public static native byte[] createCtrlCmdFrameWithUserInfo(String str, String str2, int cmd);

    public static native byte[] createCtrlCmdFrameWithUserInfo(String str, String str2, String str3);

    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(int cmd, byte[] userInfo);

    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(int cmd, String str);

    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(String str, int cmd);

    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(String str, String str2);

    public static native byte[] createCtrlCmdFrameWithDefaultUserInfo(byte[] userInfo, int cmd);

    public static native byte[] createCtrlCmdFrameLocal(byte b);

    // ───────────── DK 族（保留声明，供对照；当前车辆是 legacy） ─────────────

    public static native byte[] createAppRndFrame(byte keyNo);

    public static native byte[] createAuthenticationFrame(String dk);
}
