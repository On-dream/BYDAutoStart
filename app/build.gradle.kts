// BYDHooker 正式模块 · 单 APK 构建脚本（T01 骨架）
//
// 版本全部来自 gradle/libs.versions.toml；AGP / Kotlin / Compose 插件版本为
// <version> 占位【不知道】—— 本轮不执行 assemble，待回拍板锁定后再跑。
// 仅声明依赖与打包配置，不含任何业务 / UI 源码（P1 六项闸门未全绿，01 §6）。
plugins {
    alias(libs.plugins.androidApplication)
    // KGP 2.4.21：android.builtInKotlin=false 时恢复（见 gradle.properties 注记），
    // 由 KGP 负责 Java↔Kotlin 混编 classpath（内置 Kotlin 混编断的替代路径）
    alias(libs.plugins.kotlinAndroid)
    // Compose Compiler 插件（Kotlin 2.x 起 compose 编译器随 Kotlin 插件分发，id 已核实：
    // org.jetbrains.kotlin.plugin.compose，版本与 Kotlin 对齐 2.4.21）
    alias(libs.plugins.kotlinCompose)
    // kotlinx.serialization 编译器插件：miuix-nav 的路由 key 必须 @Serializable
    // （官方 muiix-nav.md 硬性要求），否则 rememberNavBackStack 无法持久化路由栈。
    alias(libs.plugins.kotlinSerialization)
}

android {
    namespace = "com.bydhooker.autostart"
    // compileSdk 锁定 37（本地 android-37.0 平台存在；miuix→androidx.core 1.16.0 要求 ≥35，满足）；
    // minSdk 26 / targetSdk 35 按设备（Android 17 / API 37）与模块需求设定
    //
    // 【2026-11-21 升到 37.2】miuix 0.9.5-beta02 的 AAR metadata 实读要求：
    //   "requires libraries and applications that depend on it to compile against
    //    version 37.2 or later of the Android APIs"（13 个 miuix 构件全部如此）。
    // 项目原为 37.0，直接报 checkDebugAarMetadata 失败。AGP 9 支持 minor API level，
    // 用 compileSdkMinor 表达 37.2（不是把 compileSdk 写成 37.2 这种非法写法）。
    compileSdk = 37
    compileSdkMinor = 2
    defaultConfig {
        // 2026-11-10 20:4x（用户拍板）：包名 com.bydhooker.module → com.bydhooker.autostart，
        // 应用名 BYDHooker → BYDAutoStart，版本 0.9.x → 1.0.0。
        // **注意**：包名变更后系统视为全新应用 —— 远程配置（Remote Preferences 按包名归属）
        // 回到默认值；但授权凭据存在**官方 App 私有目录** files/bydhooker/ 下（用户拍板不改目录），
        // 因此凭据仍然有效，无需重新扫码。
        applicationId = "com.bydhooker.autostart"
        minSdk = 26
        targetSdk = 35
        // 版本管理（2026-11-09 起）：每次发布递增 versionCode / versionName，
        // 同步更新仓库根目录 CHANGELOG.md 并打 git tag（vX.Y.Z）。
        // 1.0.0 起 versionCode 与版本名对齐：1.0.0 → 100（1.0.1 → 101、1.1.0 → 110）。
        // 2.0.0：NFC 解锁自动上电（方案 B）。versionCode 与版本名对齐规则：
        // 1.0.0 → 100（1.0.1 → 101、1.1.0 → 110）⇒ 2.0.0 → 200。
        // 之后统一按「每次发布 +1」递增（实测：3.1.6 → 266、3.1.7 → 267），
        // 故 3.2.0 → **268**。
        // 3.2.0（2026-11-21）：miuix 0.9.5-beta02 + 全局玻璃 UI（详见 CHANGELOG）。
        // 3.2.1（2026-11-21）：底栏指示器滑动跟手 + 「了解本APP」对齐官方 About 页。
        // 3.2.2（2026-11-21）：指示器同步改用官方 MainPagerState 机制（3.2.1 那版无效）。
        // 3.2.3（2026-11-21）：修底部弹窗被悬浮底栏遮挡（绘制层级）。
        // 3.2.4（2026-11-22）：等待窗口/数据龄上限步长改 10s + 数据龄滑块带点。
        // 3.2.5（2026-11-22）：等待窗口滑块也带点。
        // 3.2.6（2026-11-22）：等待窗口上限 180s → 120s。
        // 3.2.7（2026-11-23）：修「首页有 NFC 卡、设置页无触发卡」（UI 不刷新）。
        // 3.2.8（2026-11-23）：注入时自动采集卡列表（修「重启也不恢复」）。
        // 3.2.9（2026-11-23）：未激活时禁用关键开关 + 激活引导文案改写。
        // 3.3.0（2026-11-23）：release 体积优化 −8.3%（二维码二值化 / 锁 arm64 / 只留 zh+en 资源）。
        // 3.3.1（2026-11-25）：修 HyperOS3（SDK 36）三击电源键失效 —— triggerTripleClick 被 ART
        //   内联，Hook 静默失效；动作落点上移到 triggerMultiPress(3) 就地接管（HOOK_VER 19）。
        // 3.3.2（2026-11-25）：① 设置页改模式后立即重发 config.txt（修「三击不跟模式变」）；
        //   ② 超级岛日志入导出 + OS3 `canShowFocus` boolean 形态兼容。
        // 3.3.3（2026-11-25）：修 3.3.2 的取值来源错误 —— 发布文本改由调用方用 SettingsState 生成
        //   （ConfigStore 在模块进程只是启动快照，实测把 mode=M1 发成了 M2）。
        // 3.3.4（2026-11-25）：岛通知补焦点身份位 `miui.focus.isFocus=true`
        //   （OS3 的 FocusUtils.isFocusNotification 只认这个键或 miui.focus.rv，
        //   否则通知只当普通通知显示 —— 状态栏有、岛上没有）。
        // 3.3.5（2026-11-25）：① 三击日志追加失败自愈（重建文件，修「日志永久停摆」）；
        //   ② 振动获取三路径 + 分级诊断（区分 svc=null / no-vibrator / 异常）。HOOK_VER 20。
        // 3.3.6（2026-11-25）：作废（振动乌龙，未发布、产物已删），版本号不复用。
        // 3.3.7（2026-11-25）：解锁未锁车提醒 —— M1 三击解锁后窗口超时未开门、且车仍未锁
        //   时留一条普通通知（id 4243，与岛 4242 分离）。不改任何判据。见 docs/45。
        // 3.4.0（2026-11-25）：BLE 接近解锁（架构 C 第四执行源，见 docs/46）——
        //   注入 com.xiaomi.bluetooth，往系统扫描追加 BYD filter，按 MAC+双阈值判定后就地解锁；
        //   可选继续走 M1/M2 上电；新增 BLE 一级页（底栏 3 → 4 项）与使用须知页。
        // 3.4.1（2026-11-26）：实车第一轮修复（屏幕切换不再复位 + 离开确认 6 s + 上岛白名单）。
        // 3.4.2（2026-11-26）：实车第二轮 —— 「车内亮屏仍会重复解锁」根因是**失联自愈**
        //   把"收不到帧"当"车已离开"（30 s 无帧无条件复位），亮屏后的帧突发立刻再命中。
        //   改为：失联先转 LOST 保持「已解锁」，需 <exit 持续 6 s 或 30 min 几乎无帧才复位；
        //   息屏不判进入但仍做离开判定；新增"车已上电 10 min 内不再重复解锁"闸门。
        // 3.4.3（2026-11-26）：按用户口径重定会话语义 —— 「息屏可用」关着时，息屏接近本就
        //   不该解锁，所以**亮屏即复位**（状态机新会话）。为避免车内亮屏重复解锁，
        //   复位后若第一帧就在近场（无接近证据），命中前查一次 powerGear 裁决：
        //   仍通电=人在用车→不下发；已熄火=人离过车→下发。有接近过程时零查询零延迟。
        // 3.4.4（2026-11-26）：修 3.4.3 的证据判据太宽 —— 单帧弱信号就置 sawApproach，
        //   车内偶发一帧跌落（塞座椅下/遮挡/亮屏首帧射频未稳）会让整场会话跳过车况裁决。
        //   改为与进入对称：连续 ≥2 帧且跨度 ≥BLE_WINDOW_MS(1 s) 才算接近证据（BLE_APPROACH）。
        // 3.4.5（2026-11-26）：修「车内锁车后亮屏又解锁」—— 亮屏不再无条件复位。
        //   根因：powerGear 的 0/1 语义未知（Models.kt），实测「解锁后门没开」就是 1，
        //   所以「!=3 视为已离车」分不清"熄火在车内"与"熄火锁车走人"。
        //   改为亮屏时看"息屏期间最后一帧"：≤120 s 且 RSSI≥enter ⇒ 人一直在旁边，
        //   保持「已解锁」本轮不触发（BLE_SCREEN 亮屏｜…）；失联够久才算新会话。
        //   powerGear 降为兜底（仅 ==3 拒绝）。同时纠正 3.4.2 的错误结论：
        //   "息屏零帧"是 3.4.1 直接 return 不打日志造成的假象，车一直在播。
        // 3.4.11（2026-11-26）：仅解锁时的岛反馈（用户拍板方案 B）——
        //   bleAutoPower 关闭时：命中 →「正在解锁」→ 按车端真实执行（回执/门锁 2→1，
        //   判据抽为 UnlockAwait 与 M2 共用）→「解锁成功」/「解锁未确认」/「解锁失败」。
        //   自动上电开启时维持 OPEN→SEND→VERIFY_OK 原序列不变。
        // 3.4.12（2026-11-27）：BLE 配置改走「文件全量」通道 ——
        //   蓝牙进程的 remote prefs 是「只读镜像 + 增量 diff」，漏一次推送就永久落后
        //   （实测僵死 15 小时，改阈值/口袋模式全不生效）。设置页改为 su 写
        //   `/data/user_de/0/com.xiaomi.bluetooth/files/bydhooker/ble_cfg.txt`，
        //   BT 侧 refresh 时读文件；两侧都带 rev，取大者，通道互不覆盖。
        // 3.4.13（2026-11-27）：修解锁岛文字 —— 3.4.11 的 UNLOCK_* 分支只设了
        //   通知标题/正文，岛胶囊右侧仍由 s0/s1/s2 推导 ⇒ 解锁时一律显示「未确认」。
        //   真机现象：注入 UNLOCK_SEND 看到的岛是「未确认」+ 加载圈（20:32 截图）。
        //   改为每分支各自给 right 赋值。
        // 3.5.0（2026-11-27）：UI 与判定重构 ——
        //   ① 帧粒度提成独立选项「单帧 / 双帧」（与屏幕无关，默认单帧，双帧不再要求 1 s 跨度）；
        //   ② 「优化解锁体验」= 锁定 66/660（10%）并被改写后重写（替代旧的「优化息屏解锁体验」）；
        //   ③ 「亮屏解锁阈值」→「解锁阈值」；息屏/夜间/口袋合并为一张卡；
        //   ④ 新增「扫描占空比」只读诊断卡（读 Settings.Global，零权限）。
        // 3.5.1（2026-11-27）：① 帧粒度改用 miuix 官方 TabRow；
        //   ② 提档只在「开开关 / 启动 App / 屏幕切换之后」写，删掉 60 s 定时对账与帧回调对账
        //      （App 侧 root 直写，`BleScanTune`）；③ 占空比并入「扫描参数」一行，
        //      删掉「当前占空比」「与优化解锁体验对比」两行与读取时间。
        // 4.0.0（2026-11-27）：BLE 判定链路定型（单帧/双帧、息屏/夜间/口袋、提档三瞬间写入）
        //   + 使用须知改为四节（它怎么工作 / 第一次使用 / 开关的作用 / 风险告知，无序号），
        //   文案源文件 docs/ble-guide-copy.txt。作为稳定大版本发布。
        // 4.0.1（2026-11-29）：① BLE 离开确认从「<exit 持续 6 s」改为「连续 2 帧 <exit」
        //   （6 s 跨度实测几乎不可达，见 BleHitDetector.EXIT_CONFIRM_FRAMES 注释）；
        //   ② 日志误报修复：UNLOCK_NO_EFFECT 加「本窗内见过锁=1」否定条件（车会自动回锁）；
        //   StatusPoller 窗口剩余 <2 s 不再发注定超时的取帧请求，NET_TIMEOUT 文案改准确。
        // 4.0.2（2026-11-29）：LOST 失联计时起点回退到「最后听到车」的时刻（lostSince = now - gap）。
        //   原来记成"沉默后首帧"的时刻 ⇒ 沉默 2 h 39 min 后进门那一帧 lostMs=0，
        //   出口 b(≥120 s)/c(≥30 min) 都不满足，既不触发也不复位，要解锁还得再等 2 分钟。
        // 4.0.3（2026-11-29）：BLE 注入点改为**候选名表 + 顺序探测**（BleTargets），支持 HyperOS 3。
        //   OS3 把 ble.app 包重新混淆了一遍且是重写：o0→R5、$e→顶层 h6、MiuiScanManagerV2 整个类
        //   拆进 MiuiFastConnectService、屏幕接收器变成独立 O4、isAllowScan 取消。原来 5 个点全 MISS
        //   ⇒ 收不到任何车广播（绝对静默）。新增 BLE_LOCATOR 一行日志记录本机实际命中的类名；
        //   ble.ready 同步扩写；OS3 缺 restartThirdPartAppScan / isAllowScan 按降级处理（不假装成功）。
        // 4.0.4（2026-11-29）：BLE_LOCATOR 行内字段重排 —— fingerprint 从行首挪到行尾。
        //   原因：fingerprint 以 `sdk=` 开头，EventLog.SENSITIVE 的 `dk` 关键字无边界，
        //   命中后把值一路掩到行尾 ⇒ 4.0.3 装机实测整行只剩「命中|sdk=***」，定位信息全丢。
        //   只动日志顺序，判定与 hook 行为零变化。
        // 4.0.5（2026-11-29）：版本指纹字段名 sdk= → api=。
        //   `EventLog.SENSITIVE` 的 `dk` 关键字无边界 ⇒ 命中 `sdk=` 后把值吃到行尾，
        //   连带后面的 `os=` 一起消失（4.0.3 整行只剩「命中|sdk=***」，4.0.4 只救回前半段）。
        //   改名后掩码不再命中，`api=37|os=CP2A...` 完整可见。
        // 4.1.0（2026-11-30）：方案乙 —— 框架锚点定位（BleAnchorHook），不再依赖混淆名。
        //   背景：用户机 25019PNF3C（OS3 / BP2A.250605.031.A3）上甲的三个候选名全 MISS，
        //   5 个点只挂上 MiuiFastConnectService ⇒ 零帧、绝对静默。已出现三套互不相同的
        //   R8 混淆代号（OS4 / xuanyuan OS3 / 该机 OS3），候选表追不完。
        //   做法：甲的 filter/scan 任一 MISS 时，挂框架公有 API
        //   `BluetoothLeScanner#startScan(List,ScanSettings,ScanCallback)`：
        //   ① filter 从入参改写（比原地改小米的集合更干净，不污染别家）；
        //   ② 回调取 arg2 运行时类挂 onScanResult（与甲共用去重表，绝不重复挂）；
        //   ③ 会话身份靠"类型形状"判定（`(Z)List` 或「无参 List + 无参 ScanSettings」），
        //      判不出就不加 filter，宁可不工作也不污染别家扫描。
        //   另加 `MiuiFastConnectService` 生命周期 hook 取 Context（OS3 上屏幕接收器 MISS 时
        //   就绪标记写不出来，BLE 页一直显示未就绪），以及 `anchor.force` 排障开关。
        //
        // 4.1.1：Context 改为「沿宿主对象引用找」+ 自持亮灭屏广播，不再依赖任何混淆名。
        //   背景：用户机 `25019PNF3C`（OS3）上生命周期 hook 全挂上了但**一次都没被调用**
        //   （进程早已跑起来），`BLE_READY` 恒为 `hookReady=false|raw=null`、
        //   屏幕广播两个候选（`O4`/`MiuiScanManagerV2$d`）也不存在。
        // 4.7.2（2026-12-01）：离开确认改单帧（EXIT_CONFIRM_FRAMES 2 → 1）。
        // 4.7.3（2026-12-01）：离车落锁断帧门槛 20 s → 15 s（BLE_LOCK_GAP_MS）。
        // 4.7.5（2026-12-01）：断帧回调 18 s；计时器加 BLE_LOCK_TICK / BLE_LOCK_SCHED_FAIL；
        //   修「自定义落锁阈值只改日志、不参与判定」（BleHitDetector 改走 BleConfig.exitFor）；
        //   buildBleConfigText 补 bleLockCustom / bleLockThreshold 两个键。
        // 4.8.0（2026-12-01）：删除「双帧解锁」（判定恒单帧，配套 UI / 配置键一并移除）；
        //   「BLE解锁自动上电」卡挪到离车落锁卡上方；「落锁时关闭空调」改名「落锁下电」。
        // 4.8.1（2026-12-01）：落锁复核拆成「门锁 6 s / 下电 12 s」两个预算、间隔 2 s，
        //   并挪到独立线程 BYDHK-BLE-VERIFY（原来同步跑在 EXEC 上会占着 IN_FLIGHT 丢解锁）。
        // 4.9.0（2026-12-01）：落锁 / 落锁下电的超级岛 + 留存通知（docs/53）。
        // 4.9.1（2026-12-01）：失败态岛的胶囊右侧改为具体失败种类（原来只写"失败"）。
        // 4.9.2（2026-12-01）：使用须知页刷新（补离车落锁/落锁下电/岛与通知，并同步文案源文件）。
        // 4.9.3（2026-12-01）：使用须知文案按用户手改的 ble-guide-copy.txt 回填（文案精简）。
        // 4.9.4（2026-12-02）：解锁后窗口期内禁止落锁（A）；onUnlocked 只在投递成功时调用（G）。
        // 4.9.5（2026-12-02）：安静期内 exit 不作数（下沉到状态机，保留 TRIGGERED）；gap 不抑制。
        // 4.9.6/4.9.7（2026-12-02~03）：车况卡片加 EPB / forehold 两行 —— **已于 4.9.8 回退**
        //   （实测这两个字段不随驻车状态变化，恒为 0，无信息量）。
        // 4.9.8（2026-12-03）：回退上述两版，代码 == v4.9.5。
        // 5.0.0（2026-12-03）：日志瘦身（docs/55 §6；用户指定进大版本）——
        //   ① 单文件上限 512 → 256 KB，触顶裁剪保留 128 KB；
        //   ② DEBUG/INFO 改由专属 IO 线程串行落盘，触顶裁剪不再压蓝牙扫描回调线程；
        //      WARN/ERROR 过同一队列但等落盘（保顺序 + 保住崩溃前最后一条）；
        //   ③ 装配期探针成功日志按 `hook.sig` 跨启动去重（内容没变就不再写）；
        //   ④ 配置回显 20 行/次冷启动合并成 1 行；
        //   ⑤ boost 关闭时 `enforce()` 稳态直接返回，不再每次亮灭屏查 settings + 写 SKIP。
        // 5.0.1（2026-12-05）：车况响应体落盘（docs/56 §5 的「补日志」诉求）——
        //   `core/StatusDump`：**只允许模块 App 自身进程**（/proc/self/cmdline 校验）在
        //   首页「获取车况」按钮的抓取窗口内落盘；`WatchRequest.rtRequest/rtResult` 的
        //   每个失败出口 + 成功帧都记一条（原始响应体 + 解密 JSON + 字段摘要，敏感值打码）。
        //   蓝牙/宿主/tsmclient 里调用一律立即返回 —— 不落盘、不探测目录。
        // 5.0.2（2026-12-05）：**取帧/用帧分离**（用户拍板：超龄帧也要收，避免短时多次请求被限流）——
        //   ① `rtResult` 判业务错误信封（code 非空且非 "0"，如 code=29「暂无车况数据」）
        //      ⇒ WARN + 返回 null，不再造出「全 null + time=当前秒」的假新鲜帧；
        //   ② `time` 缺失一律置 0（rtResult / getStatusNow 两处），不再回落当前秒；
        //   ③ `fetchFreshStatus` 不再为「不够新鲜」重试：拿到任何帧立即返回，只在 null 时
        //      重试一次、间隔 800 ms（原来 600 ms 内可连发 3~8 次，踩服务端限流）；
        //   ④ 新鲜度改由消费侧按字段判（BridgeContract 字段级帧龄表）：门值走
        //      dataAgeLimitSec、门锁/上电 30 s、车速 10 s（上电）/ 不限（下电）；
        //   ⑤ StatusPoller 不再整帧丢弃超龄帧，只降级超龄字段（门/电置 null，G-5/G-6 拦下），
        //      时间戳不可信（≤0 或 >1 天）才整帧丢；
        //   ⑥ UnlockAwait 补帧龄闸门 —— 否则旧帧的 doorLock=1 会立刻判「解锁成功」。
        // 5.0.3（2026-12-05）：落锁复核的**门锁预算 6 s → 12 s**（用户拍板，与下电同档）——
        //   6 s 内只剩 1~2 次有效查询（B 通道取帧 1~2 s 延迟 + 夜间车端睡眠），
        //   12-04/05 出现过「判未确认、实际已锁上」的误报；复核在独立线程、只写日志，
        //   拉长无代价。`BLE_VERIFY_LOCK_BUDGET_MS` / `BLE_VERIFY_POWER_BUDGET_MS` 都 12 s，
        //   复核总耗时上限仍是 12 s（两个 deadline 同起点）。
        // 5.0.4（2026-12-05）：**车况取帧会话 + 唤醒接通**（用户拍板 A+B，docs/57）——
        //   A ① `WatchRequest` 新增进程级取帧会话：一次触发拿云端回的 serial，之后只打
        //       `vehicleRealTimeResult`（serial 不变），10 s 才重新触发；result 请求 1.5 s 节流；
        //     ② `pollStatus` 返回 `FetchOutcome`（Frame/NoData/Rejected/Failed），
        //       `fetchFreshStatus` 保留为兼容包装；③ 关窗清会话。
        //   B ① 接通 `WatchClient.awake → WatchRequest.awake`（此前只有一行假日志，从未发过
        //       唤醒请求）；② 唤醒 30 s 全局地板 + 本窗一次；③ `connectState/onlineState`
        //       落到 StatusFrame，离线记 WARN；④ 云端 224/2 单独成 `Rejected` 如实记码。
        //   配套：「暂无数据」宽限 10 s 内不计陈旧（否则旧的「5 次陈旧关窗」会把 A 的修复
        //   提前打断 —— 12-05 09:38「上电未确认」就是这么来的）。
        // 5.0.5（2026-12-05）：**还是不修陈旧就关窗**（12-05 10:15 实测后，docs/58）——
        //   ① 关窗权只留给「超时 / 命中 / 云端拒绝」；陈旧只驱动唤醒节奏，`staleStreak`
        //      不再有阈値语义（10:15:55 开窗、10:16:07 就被「数据持续陈旧」关掉，人正站在车边）；
        //   ② 门值超龄时**只对「0→1 沿」放行**（`DOOR_EDGE_ON_STALE`）：实测 `time` 冻在
        //      09:51:18 而 `doorLockFL` 从 2 变 1，说明记录在刷新、`time` 不跟；边沿是活证据，
        //      「首帧即开」仍要求新鲜；同帧锁位为 2（已锁）则不认（云端没刷新）；
        //   ③ 陈旧/无时间戳快照 ⇒ 作废 serial 下一轮重触发（同串号只会回同一份快照，
        //      第三方 3.20.38 实测 42 s 里只采样 1 次）；
        //   ④ 唤醒改「本窗最多 2 次、每次间隔 ≥30 s、开窗后 ≥6 s 才叫第一次」；
        //   ⑤ `time=0` 帧在 BLE 侧不再参与判据、不写车速缓存（此前日志打出 age=1796437023s）；
        //   ⑥ 关窗补一行 `WINDOW_STATS`（共几帧 / 门值可用几帧 / 最后一次可用门值多久前）。
        // 5.0.6（2026-12-05）：**只加证据、不改判定**（11:13 那次 60 s 里 19 帧新鲜门值
        //   全是 `门=0`，人却站在车边 rssi=-47，要靠下一份日志区分「真没开门」和「云端冻结快照」）——
        //   ① `STATUS` 行补 `time=`，并标 `同内容+N`：这一帧与上一帧参与判定的字段完全相同；
        //   ② `WINDOW_STATS` 补「不同时间戳数 / 内容变体数 / 最长连续同内容帧数」，时间在走而
        //      内容不动时直接打 `⚠云端冻结快照，门值不可信`；
        //   ③ 勘误 `connectState=-1` 的 WARN：同帧 `onlineStatus=1` 说明它更像蓝牙链路态，
        //      改为只有 `onlineStatus==2` 才报「车机离线」，其余降 DEBUG 如实记原值。
        // 5.0.7（2026-12-05 11:52）：**取帧会话的串号 TTL 10 s → 2 s**（用户拍板「先做 1」，
        //   docs/57 §8、docs/59）——
        //   ① 11:13 窗口 58 s 只有 6 份快照、同一份被连读 8 次内容不变 ⇒ 加密 result 查询
        //      不产生新数据，采样密度只能由**触发频率**决定（3 s 开门 vs 10 s 快照 = 上限 30%）；
        //   ② 配套 `RT_TRIGGER_MIN_GAP_MS` 3 s → 1.5 s（必须 < TTL，否则地板把 TTL 抬回去）；
        //   ③ 配套 `pollStatus` 遇 `NoData` 不再 sleep 800 ms 重试同串号（只会回空壳 + 被
        //      1.5 s 节流挡回缓存；而 tick 是 fixed-delay，白等会把采样节奏拖慢）。
        //   请求量 46 → ~60 次/窗（仍只有旧版 ~120 的一半）。真出现 `Rejected 224` 把 TTL 回调。
        // 5.0.8（2026-12-05 12:20）：**2 s TTL 实测证伪，回退 10 s + 地板回 3 s**（docs/59）——
        //   12:13:52 那窗（TTL 2 s）60 s 内触发 30 次，**一份新快照都没拿到**：唯一一帧是
        //   11:57:43 的旧快照（age 971 s），其余全是 `code=29` / `time=0`。
        //   同期对照 11:51:16 窗（TTL 10 s）拿到 **4 份新鲜帧**（11:51:16/33/43/54，age 0~9 s）。
        //   机理：触发会让车机重走「采数 → 加密 → 上传」（3~10 s），2 s 换号等于在传完之前
        //   再踢一脚 ⇒ 永远传不完。**TTL 必须 ≥ 上传耗时，快照频率是车端硬上限。**
        //   保留：`pollStatus` 遇 `NoData` 不 sleep 重试（净减少空转）。
        // 5.0.9（2026-12-05 14:10）：**修夜间亮屏误解锁** —— `BleConfig.shouldJudge` 原先
        //   `if (screenOn) return true` 把「夜间可用」整个绕过，夜里亮屏走到车边照样解锁。
        //   改为夜间开关**先于**屏态判定：未开夜间可用时，22:00~6:00 不论亮灭屏都不判进入、
        //   不下发解锁（离开判定与存活性记账照旧，状态机不会因此挂住）。
        //   顺带：`judge=false` 的帧不再预取车况（这一帧不可能命中，别为不存在的解锁发请求）。
        //   文案同步：BLE 页「夜间可用」摘要 + BLE 说明页 §3。
        // 5.0.9 追加（15:0x，版本号不变）：**去掉 5.0.1 的车况响应体落盘**（用户要求）——
        //   删 `core/StatusDump.kt`，`WatchRequest.rtRequest/rtResult` 的 record 调用全部移除
        //   （失败出口回到静默 `return null`），`VehicleStatus` 去掉 arm/disarm 与 STATUS_DUMP 行。
        // 5.0.10（2026-12-05 22:3x）：**给 Provider 加取车况的 adb 入口**（实验工具，不改判据）。
        //   `--method sample --arg "间隔ms:时长s:fresh|reuse"` 后台连续取帧、每 tick 一行 `SAMPLE`
        //   写 events.log，结束一行 `SAMPLE_DONE`（不同 time 数 + 步进 + 门=1 次数）；
        //   `--method fetch` 同步取一帧、字段直接回显在 `content call` 的 stdout。
        //   动机：`RT_SERIAL_TTL_MS` 是编译期常量，靠「改常量 → 重打包 → 装机」测不了
        //   3/5/8/10 s 四档；有了入口一次装机即可跑完全部档位。只发两个只读 GET，不下发车控。
        //   新增 `wake/StatusSampler.java`、`NfcChannel.METHOD_SAMPLE/METHOD_FETCH`。
        // 5.0.11（2026-12-05 22:4x）：**加唤醒探针** `--method wake [--arg 秒数]`（默认 20 s）。
        //   动机：用户拍板「不要人在车边做实验，真实场景就是车在休眠、人走近」。休眠车上一
        //   唯一的因果实验就是「我们的请求能不能把车叫醒」：主动打一发 `remoteAwakeRequest`，
        //   然后每秒读一次 `rtResult`，看冻结的 `time` 什么时候变、变了几份。
        //   能 ⇒ 观测粒度由我们控制；不能 ⇒ 粒度完全由车端心跳决定（M1 的捕获率就封顶）。
        //   只唤醒 + 只读，不下发车控，不改 TTL、不改判据。
        //   新增 `StatusSampler.wakeOnce()`、`NfcChannel.METHOD_WAKE`。
        // 5.0.12（2026-12-05 23:0x）：**唤醒响应体解密**。原先 `awake()` 把 body 直接丢了，
        //   只看 HTTP 码 ⇒「云受理」与「车端真醒」分不开（冷却期也回 200）。现在按全接口统一
        //   信封 `{code,response,message}` 解密并写日志（脱敏 + 700 B 截断），`wake` 探针把
        //   它一并回显。只加日志、不改任何判据与阈值。
        // 5.0.13（2026-12-05 23:1x）：**唤醒报文形态对照**。5.0.12 解出响应体后发现
        //   `awake` 每次都回 `code=226 网络繁忙`（HTTP 200）；而同一路径族的 `getStatusNow`
        //   实测「内层只能是 {vin} 单字段，塞 commandType 全家必 226」。故加 `--method awakeshape`
        //   同一时刻连发 A（commandType 全家）/ B（{vin} 单字段），纯诊断，不改生产路径。
        // 5.0.14（2026-12-05 23:2x）：**唤醒报文形态修正 + respondData 解密**。
        //   实测：A(commandType 全家)=226 / B(vin 不带 appChannel)=9003 / C(vin 带 appChannel)=code=0。
        //   第三方 SDK `remoteAwake(vin)` → `loginBody({vin})` 的真实形态就是 C ⇒ 生产 `awake()`
        //   改走 C。此前每次唤醒都是 226（HTTP 200），即**从未真正发出过有效的唤醒请求**。
        //   另外解密 `respondData`（hex / AES-256-CBC / key=encryToken / IV 全零）写日志。
        // 5.0.15（2026-12-05 23:3x）：**车控命令的 adb 试验入口**（`--method cmd --arg unlock|lock|
        //   start|closeair`）。为回答「单次唤醒换来的新鲜车况能撑多久」必须由脚本卡准时序：
        //   唤醒 → 3 s 轮询 → 中途下发解锁 → 继续轮询，人手点 App 卡不准。
        //   ⚠️ 这是**唯一会真的动车**的入口，`CmdProbe.callerAllowed()` 强制 uid 白名单
        //   （仅 root 0 / shell 2000）；语义与生产 `CommandSender` 完全一致（只看受理、不重试）。
        //   `StatusSampler` 仍是纯只读，没有混入车控代码。
        // 5.0.16（2026-12-06 00:3x）：**不阻塞的唤醒入口**（`--method nudge`）。开窗期
        //   「补唤醒频率」对照实验（A 不补 / B 每 25 s / C 每 10 s）要求唤醒不侵占读节拍，
        //   而 `wakeOnce` 至少有 5 s 观测循环（会吃掉 2~3 个 2 s 读点）。`nudge` 只发不读，
        //   也不读 `rtResult` ⇒ 不会置 `rtNeedNewSerial` ⇒ 不会在下一发偷换号污染对照组。
        // 5.0.17（2026-12-06 01:3x）：**纯读入口**（`--method read`）。`pollStatus` 每次都
        //   走 `ensureSerial`，分不清「新帧是唤醒带来的」还是「换号带来的」；
        //   `WatchRequest.peek` 只查当前 serial，不触发/不换号/不作废串号。
        //   仅 adb 实验用，生产路径不得使用（serial 用满后会一直回放同一份旧帧）。
        // 5.0.18（2026-12-06 01:5x）：**落地 docs/67 的取帧方案**（用户拍板，共三处 + 复核）。
        //   ① 预热（段一）：`BleStatusCache` 重写 —— 拿到第一帧"可用"即停，**完全不看数据龄**；
        //      预算 30 s / 换号 ≤3 次，超限退回唤醒分支。基线**用一次即失效**（下发成功后才消费）。
        //   ② 命中（段二）：有基线直接判车速（零延迟）；没有则**打一发唤醒**+等帧 ≤12 s；
        //      **只看 speed**（用户二次确认不看 powerGear，docs/67 §5.1 记录了已知风险）。
        //   ③ 开窗（段三）：命令 +3 s 起**每 10 s 一发唤醒**（≤6 发），抓到门=1 立即停。
        //   ④ 复核：上电 +3 s、落锁/下电 +5 s 各补一发（兜底，复核仍下发即开跑）；
        //      落锁/下电的车速门禁改为「先唤醒再取帧」。全部唤醒收归 `WakeGate`（3 s 去重地板）。
        // 5.0.19（2026-12-06 13:5x）：**开窗期唤醒节拍 10 s → 5 s**（上限 6 发 → 12 发）。
        //   依据：docs/71 对真车开门上电的逐帧分解显示端到端 28 s 里我方只占 1 s，
        //   其余全在等车端产帧；同窗 4 发唤醒→4 份新快照（延迟 1/2/5/7 s）。
        //   ⚠️ 知情选择：docs/66 的「无剂量-反应」尚未调和，用户要求先改后验。
        // 5.0.20（2026-12-06 13:5x）：发数上限**改为按窗口长度动态算**（用户要求）。
        //   删 `WAKE_CADENCE_MAX` 常量，改 `WindowManager.wakeCadenceMaxIdx()`：
        //   floor((窗口跨度 − 3 s)/5 s)+1 ⇒ 60 s 窗口 12 发、180 s 36 发、10 s 2 发。
        //   原固定值在 180 s 窗口下只覆盖命令后 ~60 s（docs/71 §7.1 记过该缺陷）。
        // 5.0.21（2026-12-07）：① 新增「解锁校验车况」开关（上电状态不解锁，状态机推进
        //   TRIGGERED）；② 落锁下电**关闭**时落锁前加 pg 门禁（上电不锁车 + 留「未落锁」通知）；
        //   ③ 落锁下电**开启**时离开确认收紧到 ≥2 帧且 ≥3 s（docs/72 C1 的误判对策）。
        // 5.0.22（2026-12-07 19:0x）：① 口径改「被 pg 拦下仍保留落锁会话」——删掉 5.0.21 里
        //   那把 `BleAutoLock.reset()`，改 `onUnlockWithheld()`：只复位"已尝试"、不后移窗口起点。
        //   否则车停着上电时靠近一次被拦，本会话永久失去落锁能力，人走了车通电过夜。
        //   上电到底锁不锁，交给落锁那一刻的 pg 门禁复核（落锁下电关 ⇒ 只通知不锁）。
        // 5.1.8（2026-12-08 21:5x）：① 换号地板 RT_TRIGGER_MIN_GAP_MS 3 s → 2.5 s；
        //   ② 两轮最小间隔 POLL_CYCLE_MIN_MS 3.5 s → 3.0 s（必须同步，否则只降地板等于没改）；
        //   ③ StatusPoller 里 stage=="trigger" 的失败日志从 WARN/NET_TIMEOUT 降为 DEBUG。
        // 5.1.9（2026-12-08 22:4x）：A4 上电复核改周期制（用户拍板选项 A）——
        //   一轮 = 换新号 + 一发唤醒(force) → 每 1 s 只读不催 → 新鲜帧(age≤30s)或满 10 s 结束；
        //   60 s 总预算不变；「本轮有效」判据要求新鲜（与开窗侧「不要求新鲜」有意不同）；
        //   删掉 verifyRetry 形态的「唯一一发 +3 s 兜底唤醒」。
        // 5.1.10（2026-12-08 23:2x）：设置页两个滑块收拾干净（用户要求）——
        //   ① 「轮询间隔」文案不变，语义改为**两轮之间隔多久**，直连 POLL_CYCLE_MIN_MS
        //      （滑块 3/4/5 s；tick 固定 1 s = RT_POLL_GAP_MS，不再由它驱动）；
        //   ② 「数据龄上限」滑块**删除**，门值帧龄改固定常量 FRAME_DOOR_MAX_AGE_SEC(30 s)。
        // 5.1.11（2026-12-09 08:4x）：针对「开门上电反应慢」的三处空转（用户点名做 F1/F2/F3）——
        //   F1 本窗有效车况加时间下限（ROUND_FRAME_SKEW_SEC=2 s）：窗口头的旧快照不再能
        //      结束本轮（07:24 实测 0.4 s 就被 19 分钟旧帧结束，白烧 3~4 s）；
        //   F2 轮间空档只读不换号（pollStatus 新增 allowTrigger）：消掉轮外多余换号
        //      与「换号被地板挡、那一轮白打唤醒」；
        //   F3 两轮地板改从「上一次成功触发」算（lastTriggerAtMs），不再从轮起点算，
        //      唤醒耗时不再吃掉 MIN 与换号地板之间的 0.5 s 余量。
        // 5.1.12（2026-12-09 11:0x）：实车核验后的收尾（用户要求 A + 两个小尾巴）——
        //   ① 「轮询间隔」档位 3/4/5 s → **2.5/3.5/4.5 s**（滑块单位改 0.1 s，存量值一次性迁移）：
        //      F3 多出的 0.35 s 唤醒偏移落到 1 s tick 网格上会整整多等一格（实测 4 s 一轮），
        //      MIN 取 2.5 s 后 tick 3 即可开门 ⇒ 回到 3 s 一格；
        //   ② 「time=0 空壳帧」从 WARN「时间戳不可信（age=天文数字）」改为 DEBUG
        //      「车况无时间戳（车机未上报）」，与复核侧同口径；
        //   ③ BLE_POWER 日志去掉过时的「每 5s 打一发唤醒」（5.1.6 已删该节拍）。
        // 5.1.13（2026-12-09 11:4x）：轮询 tick 改**自排程对齐**（用户拍板 A）——
        //   旧写法 `NetExecutor.scheduleWithDelay` = `scheduleWithFixedDelay(…,1000)`，1 s 从
        //   「上一次跑完」起算，叠加每次取帧 0.5~2 s ⇒ 真实周期 1.78 s（docs/96 实测），
        //   把 2.5 s 的轮间地板量化成 4 s 一轮。现在 tick 末尾用
        //   `delay = max(0, 起点+1000−现在)` 排下一次（新增 `NetExecutor.scheduleOnce`），
        //   耗时只吃掉自己那一格；`running` 标志替代「future.isDone」判重，避免开出第二条链。
        //   与 `WindowSim` 的 `sleep(1000−cost)` 同款写法，模拟与生产从此同源。
        // 5.1.14（2026-12-09 12:2x）：预热「基线超龄就补一发唤醒」（用户口径：不动拿基线的逻辑，
        //   不重复取基线）——`BleStatusCache.prewarmSession` 拿到可用帧后若 age > 30 s
        //   （PREWARM_STALE_WAKE_SEC，说明车在睡）就调一次 WakeGate.awake：把「唤醒→首采样
        // 5.1.15（2026-12-09 16:1x）：预热之后**保温**（用户拍板方案 A）——
        //   超龄基线（车在睡）时不再只打一发唤醒就走，改为按 3 s 节拍持续「唤醒+换号+读」，
        //   不判门、不下发，命中/基线被消费/窗口已开/满 60 s 即停。依据 docs/101：一次唤醒只
        //   换来 1 份采样（11 s 后）且车随后又睡，预热在 rssi=-96 触发时距命中 36 s，
        //   解锁后 3 s 开门必然漏；而持续催时车端采样稳定在 1~3 s 一份。
        // 5.1.16（2026-12-09 18:3x）：观测口径收拾（用户拍板 A，docs/103 三个小尾巴）——
        //   ① `BleStatusCache.startPrewarm` 四条早退路径全部落节流日志（同原因 30 s 一行），
        //      并加 `prewarmCalls` 累计计数：0 次 = 本次接近压根没收到「rssi<enter」的帧
        //      （人快速走近、首帧即达标），与「调了但被早退」从此可区分；
        //   ② 「静止（唤醒后取到新帧）」是错文案（accept() 从不看帧龄，18:23 实到 age=144 s）
        //      → 改打真实帧龄；
        //   ③ `WINDOW_STATS` 口径矛盾（「共读 12 次：可用 2、超龄 14」，2+14≠12）：
        //      新增 `noFrameTicks` 承接空壳/坏时间戳/无数据/被拒，`freshN+staleN==frames` 恒成立。
        // 5.1.17（2026-12-09 18:4x）：日志页「清空」改为**清空全部进程日志 + 二次确认**
        //   （用户要求）。旧实现只调 `EventLog.clear()`（模块 App 本进程），宿主端 / 蓝牙 /
        //   system 侧的旧记录一条不少，看起来像没生效。新增 `data/LogCleaner`：
        //   本进程走 EventLog.clear()，其余 5 个进程（官方 App / 小米智能卡 / 蓝牙扩展 /
        //   system 侧 / 三击 Hook / 超级岛）用一次 `su` 原地截断（`: > file`）+ 删各自
        //   `hook.sig`（否则重启后装配明细不会重新打）；无 root 时如实提示「其余未清」。
        // 5.1.18（2026-12-09 19:1x）：保温改**周期制**（用户口径：「保温的时候逻辑应该像开窗
        //   的时候一样，获取到有效车况再换号。但不必刷新基线」）——
        //   旧写法「换号 → 立刻读一次 → 3 s 后再换号」的读永远落在换号后的空壳期，
        //   18:56 那窗保温 4 轮全 time=0（docs/106 ①）。现在一轮 = 换号 + 唤醒 → 每 1 s
        //   只读不催 → 拿到有效车况（time>0 且门/锁不缺，与开窗同口径）或满 10 s → 轮间
        //   地板（设置页「轮询间隔」2.5 s，从**上一次真实触发**算，F3 同源）→ 下一轮。
        //   基线**不刷新**（用户明确）；车端沉默时满 10 s 换号重来，不会卡死。
        // 6.0.0（docs/109）：BLE 本地直连 + 探针。versionCode 与版本名对齐（6.0.0 → 600）。
        // 提号的原因很实际：设备上已装 5.1.19（549），若仍用 548 只能 -d 降级安装，
        // 会让设备版本号倒退；改到 600 后是正常覆盖，prefs/凭据全部保留。
        // 6.1.0（docs/110 + docs/111）：靠近解锁改「预热建连 + 连接态判据」，
        // 含门窗口上电、连接态三帧递减落锁、20 s 云端兜底、会话内夜豁免。
        // 6.1.1（docs/111 §8）：本分支不再保留云端解锁链（只留落锁兜底）；
        // 探针卡默认隐藏（连点「重新读取」5 次揭示）；关直连开关时拆会话。
        // 6.1.2（docs/111 §9）：删掉「启用本地直连」开关 —— 本地直连就是 BLE 的实现，
        // 随「BLE解锁」总开关生效，探针不得影响基础功能。
        // 6.1.3（docs/111 §10）：命中守卫前置（防"状态已 TRIGGERED 但什么都不做"）；
        // 日志瘦身 + 省略自报，关键帧全留（07:53 通勤因日志被裁而查不到现场）。
        // 6.1.4（docs/111 §11）：20s 兜底计时器自续命 + 断开时重武装；A 缺省 enter-2；
        // 回执只认 0x24。上电 0x02 经 qinl 源码确认 legacy 车机不支持（待用户定口径）。
        // 6.1.5（docs/111 §12）：拉门后发送改成「上电 0x02 / 开空调 getCtrlTurnOnAC」二选一，
        // legacy 默认开空调（0x02 车机不认；开空调 = 上电+开空调）；码表运行时取并落日志。
        // 6.1.6（docs/111 §13）：上电只走云端 RUNENGINENODRIVE（qinl 对 legacy 也强制云端）；
        // 删开空调选项；复核改本地 powerGear=3（超时对标 DEF_VERIFY_TIMEOUT_MS_M2）；
        // 超级岛补齐直连链路（解锁三件套 + OPEN/SEND/VERIFY 序列）；bleAutoPower 成为真闸门。
        // 6.1.7（docs/111 §14）：自动上电未开时解锁确认后立即断连（门窗口无意义）；探针豁免。
        // 6.1.8（docs/111 §15）：so 解包加载的 W^X 修复（解出后 setReadOnly 再 load）——
        // Android 10+ 拒载可写文件，此前恒失败、全靠 loadLibrary 兜底（装完不重启蓝牙即碎）。
        // 6.1.9（docs/111 §16）：岛 ts 改墙钟（探针事件曾全被守卫丢弃）；软件兜底帧改原厂
        // 格式（唤醒 7B 5A A5）；解锁未发出回滚 TRIGGERED；so 加载顺序 loadLibrary 优先。
        // 6.1.10（docs/111 §17）：僵尸连接治理——认证失败/挂起指令作废即拆链；
        // 建连→认证 90s 硬上限（18:51 会话活了 39 分钟的根治）。
        // 6.1.11（docs/111 §18）：常驻离开检查（链路 RSSI 跌破 B 拉起 LEAVE_CHECK，
        // 解锁真下发过才接）；趋势判据改「末帧<B + 3 帧递减 + 跨度≥2s」；环形缓冲常驻滚动。
        // 6.1.12（docs/111 §19）：「落锁下电」→「落锁下电关窗」——下电指令发出 1s 后
        // 接关窗（本地 0x0c / 云端 CLOSEWINDOW 双通道）。
        // 6.1.13（docs/111 §20，12-15 早晨复盘）：release 缺 SignCheck（R8 裁剪）→ so 造帧全挂；
        // proguard keep 两个桩类 + 造帧异常打 message + 认证重试用尽回滚 TRIGGERED + 删除软件兜底帧。
        // 6.1.14（docs/111 §21，12-15 上午复盘）：状态订阅按 qinl 节拍续订（0.8/12/45/150/300s，
        // interval 4/5 交替）修「开门在盲区没上电」；岛对齐云端（OPEN 带 deadline、仅解锁三件套
        // 在自动上电开启时静默、VERIFY_OK/UNLOCK_OK 传真实 elapsed）；状态帧变化全字段可观测。
        // 6.1.15（docs/111 §22）：日志清理——首帧门位改「初始门位」；0x24 回执去掉不适用的门位解析噪声。
        // 6.1.16（docs/111 §23）：解锁后等待开门窗口接设置页「等待窗口」滑块（windowSeconds）。
        // 6.1.17（docs/111 §24）：握手超时走 tick 路径时也消费 FSM outcome（此前只有 onNotify 读 result，
        // 超时失败不重试、干等 12s/90s 才收尾）；抽出 handleAuthOutcome 供两条路径共用。
        // 6.1.18（docs/111 §25）：写回调失败带 status 日志 + 失败计数；认证期提连接优先级 HIGH、
        // 认证通过降回 BALANCED（qinl 3.20.44 同款）。
        // 6.1.19（docs/111 §26，12-15 晚复盘）：状态帧按语义签名去重（0x23 滚动尾巴不再每帧刷日志，
        // 恢复 256KB events.log 留存量）；已解锁态（TRIGGERED）跳过预热建连，只由广播 RSSI < A
        // 的离开确认拉起 LEAVE 建连（修「行驶中每 2 分钟预热 + 窗口到期断开后冷却挡住本地离开建连」）。
        // 6.1.20（docs/111 §27）：删除硬编码手机号 uid11 兜底（LegacyNear / BleProbeRunner 不再有
        // FALLBACK_UID11；三处来源都缺时直接判材料不足/报错）；探针 userId 矩阵的真号换占位号。
        // 6.1.21（docs/111 §28）：BLE 页新增「蓝牙进程」卡 + 一键重启蓝牙进程按钮
        // （RootShell 执行 killall com.xiaomi.bluetooth，系统自行拉起，无需 adb/整机重启）。
        // 6.1.22（docs/111 §29，12-16 早晨通勤复盘）：
        //  1) 离开趋势判据：RSSI 缓冲 10 帧(5s)，在缓冲里抽 3 帧（含末帧、容差 1dB、跨度 ≥2s），
        //     修「只留 3 帧 → 跨度恒 1s < 2s → 本地落锁永不成立」；
        //  2) LEAVE_CHECK 主动断开（Normal）不再触发云端兜底（只有真断链才兜）；
        //  3) 本地落锁 / 云端兜底登记 BleAutoLock 已尝试，消除断帧 20s 再补发一次的重复落锁。
        // 6.1.23（docs/111 §30，12-16 15:14 再次 0 通知复盘）：
        //  1) 解锁未发出回滚命中时同步 BleAutoLock.reset()（不再走远后幽灵云端 LOCKDOOR）；
        //  2) REAUTH_WAIT_MS 12s→24s（让 3 次握手重试跑满，不再第 2 次跑到一半被作废）；
        //  3) 预热建连前异步打一发云端唤醒 remoteAwakeRequest（休眠车机认证不应答，车醒即应答）。
        // 6.1.31（docs/113 方案B）：DK / legacy 业务编排统一到 BleFlow + FamilyPort；
        //  legacy 行为零变化（LegacyPort 转发 LegacyNear/探针）；DK 复用同一份闸门/云端兜底/
        //  重连闭环/门窗口上电/离车落锁链/岛，并启用 DK 预热会话与 0x24 回执官方解析。
        // 6.1.32（docs/113 Phase 4）：门窗口/上电/本地复核、离车落锁链、云端兜底 pending 闭环
        //  整体抽成共享控制器（DoorPowerFlow/LeaveLockFlow/BleIslands），legacy 探针与 DK 共用
        //  同一份；LegacyDirectProbe/LegacyNear 不再保留重复业务实现；落锁门禁决策统一 lockVerdict。
        // 6.1.33（docs/116）：DK 接入连接态 RSSI 三帧递减离开确认 —— BleSessionManager 默认按
        //  legacy 同口径（tick 500ms 节流 requestRssi + onRssi 每 4 条一行 + 常驻滚动喂帧）；
        //  LeaveTrend/LeaveCheckFlow 从探针抽出与 DK 共用；DK 已解锁且跌破 B 自动拉起 LEAVE_CHECK。
        // 6.1.34（docs/117）：修复本地落锁成功却留存「锁车下电失败」通知 —— LOCK_REPORT 成功时
        //  failKind 必须显式写空串（BleIslands 传 ""、IslandEvent.bundle 补写、IslandController
        //  缺省值仅 LOCK_FAIL 用 FK_BOTH，LOCK_REPORT 缺省空串）。
        // 6.2.0（docs/118）：模块 UI 迁移 miuix 0.9.5-rc06（Kotlin 2.5.0）+ 图标换 miuix-icons-symbol
        //  （旧 miuix-icons / miuix-glass-icons 在 rc06 已删除）；AboutPage backdrop 改 backgroundColor。
        // 6.2.1（docs/118 §6，真机回归修复）：切页后顶栏模糊丢失 —— 4 个 Tab 原来共用一份
        //  MiuixScrollBehavior，改按页独立（每页一份 behavior + 自己的 nestedScroll，顶栏跟随 targetPage）。
        // 6.2.2（docs/119，性能）：冷启动后首次点底栏掉帧 —— ①设置页首次组合从「首次翻页动画中途」
        //  挪到冷启动（beyondViewportPageCount 2→3）；②targetPage 包 derivedStateOf 且只在 topBar
        //  重组作用域读（原来每帧重组整个 MainEntry）；③isContentScrolled 包 derivedStateOf。
        // 6.2.3（docs/120，连点修复）：连点底栏（首页/设置来回点）选择球异常跳动 —— 旧
        //  springAnimateToPage 被新 scroll 取消后其 finally 仍写 isNavigating=false/barIndex=旧
        //  settledPage → 中间页逐页带偏指示球。改 navJob 显式取消 + finally isActive 才收尾。
        // 6.2.4（docs/121，方案 B）：删除 BLE 直连探针（卡/引擎/导出/离线校验），
        //  钥匙材料缺失改由 BleMaterialSync 在启动/回前台/开开关/授权完成时后台自动补齐。
        // 6.2.5（docs/122，体积）：META-INF 下 5 份完全相同的 androidx LICENSE.txt 只保留 1 份，
        //  去重 4 份（release 压缩后约省 14 KB）。
        // 6.2.6（docs/123，握手等待）：legacy 版本帧单次 6 s → 9 s（3 次尝试 ≈ 30 s，REAUTH_WAIT 24→36 s）；
        //  DK 路径 AuthTuning 单次应答等待统一到 9 s（生产初始值 productionDefaults）。
        // 6.2.7：「选择车辆BLE」默认采用授权材料里的 bluetoothMacAddress（bleMac 为空时自动采纳，不覆盖手选）。
        // 6.2.8（docs/124）：删 BLE 页「蓝牙进程/一键重启蓝牙进程」卡片；设置页顶栏右上角加
        //  KernelSU 同款电源按钮 + GlassIconDropdownMenu：杀死比亚迪APP / 重启系统界面 /
        //  重启小米智能卡 / 重启蓝牙（菜单 UI 在 ui/SystemOpsMenu.kt）。
        // 6.3.0（docs/125）：三击电源键链路的自动上电开关/模式与 APP 方案剥离
        //  （tripleAutoPower / triplePowerMode，config.txt 同步下发；存量首次继承 APP 配置），
        //  首页新增「三击电源键解锁自动上电」卡（仅设置页三击开关打开时可见）；
        //  不 Hook 官方 App 时其余链路（NFC / 三击 / BLE / 授权）照常工作。
        // 6.3.1（docs/126）：BLE 页文案调整 + 去掉「断连冷却」滑块（固定 60 s）；
        //  「选择车机蓝牙」未选时提示「请选择车机媒体蓝牙」；BLE 上电卡去小字、模式文案对齐首页。
        // 6.3.2（docs/127）：「了解本APP」过时文案更新（总开关/云端控车/隐私/耗电/三击卡等），
        //  BLE 部分简略带过并指向使用须知；BLE 主开关摘要术语修正（车辆 BLE）。
        // 6.3.3（docs/128）：设置页三击电源键解锁卡就绪态小字改为用户指定文案。
        // 6.3.4（docs/129）：BLE 页「使用须知」面向普通用户重写（只讲用法/功能/风险，不写原理；
        //  「落锁下电关窗」命名对齐、去离开触发阈值提及）；docs/ble-guide-copy.txt 同步。
        // 6.3.5（docs/130）：云端落锁受理/复核成功后 60 s 内抑制本地 LEAVE_CHECK 建连
        //  （CloudLockGuard；复核失败或重新解锁立即解除）。
        // 6.3.6（docs/131）：车机 BT 保护排障增强：state() 每次判定落 BLE_CARBT 日志（state/reason/
        //  lookup/profiles/pstate），并加两级设备级兜底（getRemoteDevice、反射 isConnected）。
        // 6.3.7（docs/132）：靠近命中解锁改走云端（规避解锁后 30s 未开门自动回锁）；预热握手失败
        //  不重试不断链 → LINK_ONLY 60s 保持连接仅取 RSSI（M1 开窗/M2 复核顺延）；云端受理后
        //  已认证会话直接复用、LINK_ONLY 原连接重启握手、AUTHING 拆旧重建；云端失败回退本地；
        //  落锁恒校验车速。
        // 6.4.1（docs/139）：清除凭据一并清 BLE 钥匙材料（remote prefs 4 键 + 蓝牙侧
        //  ble_cfg.txt 立即重写），并加「未授权拒写材料」闸门防在途请求回灌。
        //  版本名接续主库最新 tag v6.4.0（该 tag 对应源码 6.3.13 / vc 663）；vc +1 = 664。
        // 6.4.2（docs/140）：BLE 页「使用须知」的「第一次使用」「开关的作用」补「选择车机蓝牙」介绍
        //  （已配对车机媒体蓝牙 → 判断车是否仍上电；开关打开后才能选）；docs/ble-guide-copy.txt 同步。
        // 6.4.3（docs/141）：修复落锁基线 ONCE_LOCK 槽卡死——靠近命中（含连接口径/云端）
        //  在 BleFlow.onApproach 清槽、落锁被挡在 onLockBlocked 清槽、beginOnceNoWake 槽位占用补日志。
        // 6.4.4（docs/145）：夜间 Doze 框架锚点——com.xiaomi.bluetooth 进程内 hook
        //  PowerManager.isDeviceIdleMode/isLightDeviceIdleMode，夜间且(夜间可用||会话)时返回 false；
        //  覆盖 OS4 o0#A()/OS3 R5#A() 混淆名导致的 isAllowScan 命名 hook 失效（docs/143/144）。
        // 6.4.5（docs/146）：打开模块时检查 GitHub 最新 release；有新版时设置页「追踪更新」
        //  小字变蓝字「有新版本 vX.Y.Z」，点击下载最新 APK（无更新照旧）。
        // 6.4.6（docs/147）：点击不走系统 DownloadManager，改弹系统「打开方式」选择器让用户自选下载器/浏览器。
        // 6.4.7（docs/148）：打开模块检测到新版本时弹一次性提醒 dialog（左蓝「更新」=选择器下载 / 右「忽略」）；
        //  每个新 release 版本只弹一次（SP promptedVersion 记录）。
        // 6.4.8（docs/149）：修复「离开确认 / 落锁门禁」在新一轮落锁判定前不清 ONCE_LOCK 槽 ——
        //  上一轮消费成 OS_USED 后（如云端兜底落锁），车速永远未知 → wantOff=false → 只锁不下电
        //  （12-27 13:33 自动熄火未触发）。新增 resetOnceIfConsumed 在三个落锁入口清 USED/FAILED。
        // 6.4.9（docs/150）：① 单次基线加 120 s 有效期（从本地取帧完成时刻算；过期清槽重取，
        //  重取失败按 UNKNOWN 只锁不下电）；② 单帧广播跌破 exit 不再直接落锁，改为建连取连接态
        //  RSSI 走 LEAVE_CHECK（不要求握手成功）；拿不到连接态 RSSI → 回退广播态判定（连续 2 帧 < exit）；
        //  断帧 30 s 复位行为不变。
        // 6.4.13（docs/154）：关闭「离车自动落锁」时，出口二跌破 exit 置 IDLE 收紧为连续 ≥2 帧且跨度 ≥2 s
        //  （打开档维持单帧即 IDLE）；6.4.12 的关闭档 30 s 冷却保留。
        versionCode = 676
        versionName = "6.4.13"


        // 体积（2026-11-23）：只保留 arm64-v8a。
        // 依据：模块唯一的原生库 libwbsk_crypto_tool.so 只有 arm64-v8a 一份，
        // 其余 ABI 里只有 androidx.graphics.path 的 so，合计 25,640 B 纯冗余
        // （实测 4 个 ABI 共 35,592 B，砍掉 3 个后剩 9,952 B）。
        // 撤销：删除本 ndk 块即可，无其他代码依赖 ABI 列表。
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // API 102 入口声明文件放在 src/main/resources/META-INF/xposed/，
    // Gradle 自动打包成 APK 内 META-INF/xposed/{java_init.list, scope.list, module.prop}
    sourceSets {
        getByName("main") {
            resources.srcDirs("src/main/resources")
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }

    // 隐私闸门（2026-11-21）：`byd_keymaterial.json` 含真实 VIN + 蓝牙密码，
    // 业务代码从不读取（grep 全仓零命中）。已从 assets 删除并用 .gitignore 排除。
    // 这里加构建前检查：若该文件被误放回，直接 fail，绝不让它进任何 APK。
    val secretAsset = file("src/main/assets/byd_keymaterial.json")
    tasks.register("checkNoSecretAsset") {
        doLast {
            if (secretAsset.exists()) {
                throw GradleException("隐私闸门：检测到 $secretAsset，禁止打包真实 VIN/密码")
            }
        }
    }
    tasks.matching { it.name.startsWith("merge") && it.name.contains("Assets") }
        .configureEach { dependsOn("checkNoSecretAsset") }

    // 体积（2026-11-23）：只打包中文/英文资源。
    // 依据：miuix + androidx 自带 80+ 语言，release 的 resources.arsc 里每种语言
    // 都复制了一份 type/id 的 typeSpec（实测 88 份 × 372 B ≈ 33 KB 纯冗余）。
    // 本 App 只有中文界面，系统语言非 zh 时回落到 en 即可。
    // 撤销/扩展：改这个列表，加语言只需追加代码，无代码改动。
    androidResources {
        localeFilters += listOf("zh", "en")
    }

    // 体积（6.2.5）：META-INF 下 5 份 LICENSE.txt 内容逐字节相同（sha256 809fa1ed21），
    // 各来自不同 AAR 的 META-INF/<group>/<artifact>/LICENSE.txt，不会自动合并。
    // 只保留 `androidx/annotation/annotation/LICENSE.txt` 一份，其余 4 份在打包时排除。
    // 注意：只排除这 4 条精确路径，META-INF/xposed/* 等入口声明绝不受影响。
    packaging {
        resources {
            excludes += setOf(
                "META-INF/androidx/collection/collection/LICENSE.txt",
                "META-INF/androidx/collection/collection-ktx/LICENSE.txt",
                "META-INF/androidx/lifecycle/lifecycle-common/LICENSE.txt",
                "META-INF/org/jetbrains/androidx/lifecycle/lifecycle-common/LICENSE.txt",
            )
        }
    }

    buildFeatures {
        // T04：miuix/Compose UI（AGP 侧开关；编译器由 kotlinCompose 插件负责）
        compose = true
        // 2026-11-09（Step 2G）：授权状态卡左下角要显示当前模块版本号。
        // AGP 8.0 起 buildConfig 默认关闭 → 需显式开启才能用 BuildConfig.VERSION_NAME。
        buildConfig = true
    }

    buildTypes {
        release {
            // 体积优化（2026-11-09）：debug 包 10.93 MB 中 **94% 是 classes*.dex**，
            // 根因是 R8 未启用（Compose + miuix + androidx 全量进包、11 个 dex 未裁剪）。
            // 开启 R8 + 资源裁剪后预计降到 3~4 MB。
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro")
            // 临时：release 用 debug 签名，便于直接装机验证（正式发布须换正式 keystore）
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        // 2026-11-21：17 → 21。miuix-nav 0.9.5-beta02 的 class 文件是 JVM target 21，
        // kotlinc 无法把 target-21 的 inline 字节码内联进 target-17 产物
        // （报错原文：Cannot inline bytecode built with JVM target 21 into bytecode
        //  that is being built with JVM target 17）。AGP 9.4 + D8 支持 21。
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

// Kotlin JVM target 与 compileOptions 对齐（JVM target 校验：javac 与 kotlinc 必须一致）
kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21
    }
}

dependencies {
    // libxposed api：compileOnly（框架运行时提供，不打进 APK）（15 §3.0.1）
    compileOnly(libs.libxposed.api)

    // libxposed service：裁定 H = 102.0.0（存在性复核 HTTP 200；06 §9.2）。
    // 设置页（架构 A）经 XposedServiceHelper 写 remote prefs → 宿主 Listener 实时收。
    // 102.0.0 上游缺陷：AAR 不含 AIDL 生成类（IXposedService$Stub 等）→ 由
    // app/src/main/java/io/github/libxposed/service/IXposedService.java 精简 Stub 补齐
    // （来源 P1 探针实测版本，事务号与 LSPosed 2.2.1 一致）。
    implementation(libs.libxposed.service)

    // Activity 宿主（设置页 ComponentActivity；1.7.0 本地缓存已有）
    implementation(libs.androidx.activity.ktx)

    // 二维码编码（设置页扫码授权出码；用户拍板 2026-11-08）
    implementation(libs.zxing.core)

    // miuix 0.9.5-rc06（2026-12-18 从 0.9.5-beta02 升级，用户拍板「模块UI迁移至最新版miuix」）
    implementation(libs.miuix.ui.android)
    implementation(libs.miuix.preference.android)

    // 2026-12-18：旧 miuix-icons 在 rc06 已删除 → 官方可变符号图标集 miuix-icons-symbol
    // （MiuixIcons.Symbol.*；底栏「设置」齿轮、日志/车况行图标等全部改走它）。
    implementation(libs.miuix.icons.symbol.android)

    // 2026-11-21（feature/miuix-0.9.5b-glass）：OS4 玻璃材质组件集。
    // 「全局 glass」「悬浮底栏 IOS-LIKE」「原生 dialog」「原生下拉」全部走这个模块，
    // 不自绘玻璃（用户原话「不要自行搭，全部用 miuix 的」）。
    // 传递引入 miuix-blur（minSdk 33）+ miuix-material + miuix-ui。
    implementation(libs.miuix.glass.android)
    // 2026-12-18：原 miuix-glass-icons（MiuixIcons.Glass.*）在 rc06 已 404 → 删除；
    // 玻璃返回箭头改用 miuix-icons-symbol 的 MiuixIcons.Symbol.ChevronBackward。
    // 「了解本APP」二级页改用 miuix-nav 真页面栈（用户 2026-11-21 拍板）。
    implementation(libs.miuix.nav.android)
    // 路由栈序列化（@Serializable 注解编译期可见；版本随 miuix-nav 的 pom 实读值 1.13.0）。
    implementation(libs.kotlinx.serialization.json)
    // 显式注入 NavigationEventDispatcherOwner（R8 会破坏 miuix 的自动注入，见 SettingsActivity 注释）。
    implementation(libs.navigationevent.compose)

    // 图标 / nav / squircle 等可选组件：坐标与版本【不知道·按需，不编造】（15 §3.0.2）
    // miuix-blur 需 minSdk 33（设备 SDK 37 满足）【官方文档】
}

// 源文件统一 UTF-8：javac 默认按系统编码（Windows=GBK）读取，
// 含中文/全角标点的 .java 会报「非法字符」（2026-11-09 ReceiptHooker 命中）。
tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}
