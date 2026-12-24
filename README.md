# BYDAutoStart

比亚迪「靠近解锁 / 解锁自动上电 / 离车自动落锁」的 LSPosed 模块。**不需要额外常驻后台 App、不需要保活进程**。

> 非官方项目，与比亚迪、小米均无关联。修改车辆控制行为有风险，使用该模块意味着你已知晓相关风险。

## 触发方式

| 触发源 | 实现位置 | 说明 |
|---|---|---|
| **三击电源键** | `system_server` | Hook HyperOS 的多击计数触发解锁；上电开关与模式独立，在首页「三击电源键解锁自动上电」卡设置 |
| **官方 App 解锁** | 官方 App 进程 | Hook 车控指令收口，捕获解锁指令；取消该作用域时其余链路照常工作 |
| **NFC 刷卡** | 小米智能卡进程 | 监听车钥匙卡刷卡事件，按选定的卡匹配 |
| **BLE 接近解锁** | 小米系统蓝牙进程 | 本地直连 + 云端兜底：配对后以连接态信号、门位与车机蓝牙状态判定，支持靠近解锁、离车自动落锁与「落锁下电关窗」 |


## 两种上电模式

| 模式 | 触发条件 | 适用 |
|---|---|---|
| **开门上电**（默认，`M1`） | 解锁后窗口期内**拉开主驾门** | 误触发少 |
| **解锁上电**（`M2`） | 捕获解锁指令后**立即下发** | 更快，但解锁取个东西也会启动 |

四条触发链的上电开关与模式各自独立，可分别选择。


## 环境要求

- 小米 / HyperOS 手机（实测：小米 17 Pro，HyperOS 4.0，Android 17 / API 37；已支持 HyperOS 3 与 4）
- **root + LSPosed**（libxposed API 102）
- 比亚迪官方 App `com.byd.aeri.caranywhere` 已安装并登录（用于扫码授权；不 Hook 官方 App 时其余链路仍可用）
- 小米智能卡 `com.miui.tsmclient`（NFC 触发需要）
- 小米系统蓝牙 `com.xiaomi.bluetooth`（BLE 触发需要）
- ABI：arm64-v8a

## Need help

我手上只有小米手机，所以这个模块**只适配并在小米设备上验证过**，
其他品牌（一加、OPPO、vivo、原生 Android 等）没有测试条件，也不敢保证能跑。

需要说明的是，下面几块都贴着小米系统的实现走，换品牌基本要重做：

| 功能 | 依赖的系统钩子 / 组件 |
|---|---|
| 三击电源键 | HyperOS 的多击计数（`getMiuiMaxMultiPressCount` / `triggerMultiPress`） |
| NFC 刷卡 | 小米智能卡 `com.miui.tsmclient` 的刷卡事件与 `CardInfoManager` |
| BLE 接近解锁 | 小米系统蓝牙 `com.xiaomi.bluetooth` 的扫描回调与 ACL 连接态，以及原厂造帧库 `libJniBtLib.so` / `com/byd` JNI 声明类 |
| 状态提示 | 小米超级岛（HyperOS3 / 4 两代焦点通知实现不同） |

**欢迎有能力的开发者把它适配到别的机型**，提 PR 就行。
提交时请附上这些信息，能省很多来回：

- 机型、系统版本、Android API level、LSPosed 版本
- 目标 Hook 点的类名/方法名（反编译结果或实测日志）
- 失败时的 logcat / 模块日志片段

同样欢迎提供**其他车型**的云端字段口径（`powerGear`、`leftFrontDoor`、`doorLock` 的取值含义），
车型适配往往只是判据不同，逻辑不用重写。

## 构建

需要 JDK 21 或更高（`miuix-nav` 的 class 目标字节码是 21），Android SDK 含 **API 37.2** 平台。

```bash
git clone https://github.com/On-dream/BYDAutoStart.git
cd BYDAutoStart

# 指向本机 Android SDK（该文件不入库）
echo "sdk.dir=/path/to/Android/Sdk" > local.properties

./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

构建链：Gradle 9.7.0 + AGP 9.4.0 + Kotlin 2.5.0 + libxposed API 102 + miuix 0.9.5-rc06 + Compose。
依赖解析顺序为阿里云 google 镜像 → `google()` → 阿里云 public → `mavenCentral()`（见 `settings.gradle.kts`）。

`assembleRelease` 默认沿用 debug 签名，方便装机自测；**自行分发请配置自己的 keystore**。

## 首次使用

1. 安装 APK，在 LSPosed 中启用模块。
2. 作用域勾选五项：比亚迪官方 App（可取消勾选）、小米智能卡、小米系统蓝牙、**系统（`system`）**——不是 `android`，填错会静默失效；以及**系统界面（`com.android.systemui`）**（超级岛状态提示需要）。BLE 触发必须勾上小米系统蓝牙。
3. **重启手机**。三击、BLE、超级岛的 Hook 分别在 `system_server` / 蓝牙进程 / SystemUI 中，覆盖安装不会替换已加载的 dex；改过 BLE 配置也要重启或关开一次蓝牙才生效。
4. 打开官方 App，在模块内完成扫码授权（凭据只存在本机）。
5. 设置页选择触发方式、模式；NFC 触发需先选一张钥匙卡，BLE 触发需先在 BLE 页按「使用须知」选车、选车机蓝牙并调阈值。

## 目录结构

```
app/src/main/kotlin/com/bydhooker/autostart/
├── ble/      BLE 本地直连与云端兜底（android / direct / flow / legacy）
├── core/     状态机、窗口、车况轮询、指令下发
├── crypto/   内外层加密、白盒表、watch 请求构造
├── bridge/   跨进程契约与 Remote Preferences
├── data/     日志读取、root shell、蓝牙扫描与导出
├── model/    数据模型
└── ui/       Miuix/Compose 界面（首页 / BLE / 设置 / 日志 / 授权）
app/src/main/java/com/bydhooker/autostart/
├── XposedModuleEntry.java   入口
├── hook/                    官方 App、system_server、tsmclient、蓝牙、三击、SystemUI 等 Hook
├── island/                  小米超级岛通知链路
├── exec/                    在宿主进程就地执行所需的最小运行时
└── wake/                    ContentProvider 通道
app/src/main/java/com/byd/   原厂蓝牙造帧 so 所需的 JNI 声明与完整性校验类
app/src/main/assets/         白盒密钥表、自检样本、收款码
app/src/main/jniLibs/        白盒与蓝牙造帧 JNI so（arm64-v8a）
```


## 许可证

[GPL-3.0](LICENSE)。`main` 分支设有保护规则：禁止强推、禁止删除分支；外部贡献请走 Pull Request。第三方组件与原厂材料的权利归属见 [NOTICE](NOTICE)。
