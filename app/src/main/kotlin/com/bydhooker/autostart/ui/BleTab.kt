package com.bydhooker.autostart.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.bydhooker.autostart.data.BleScanner
import com.bydhooker.autostart.data.XposedServiceGate
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.SliderDefaults
import top.yukonga.miuix.kmp.basic.TabRow
import top.yukonga.miuix.kmp.basic.TabRowDefaults
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.RadioButtonLocation
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.preference.RadioButtonPreferenceDefaults
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * BLE 解锁页（`docs/46` §8；UI 按用户 2026-11-25 提供的设计图逐行实现）。
 *
 * 【页面结构（3.5.0 用户改版）】
 *  ① 总开关 → ② 使用须知 → ③ 选车 + 帧粒度 + 优化 + 解锁阈值
 *  → ④ 自动上电（含 M1/M2 子项）→ ⑤ 息屏解锁 / 夜间可用 / 口袋模式（合并卡）
 *  → ⑥ 信号强度（两个测量按钮）→ ⑦ 扫描参数（只读诊断，3.5.1 起占空比并入这一行）
 *
 * 【为什么"选车 + 帧粒度 + 优化 + 阈值"在同一张卡】
 * 设计图里它们共用一组边线，且都属于"怎么判这一帧"：
 * 选车决定"看谁"，帧粒度决定"要几帧"，优化决定"扫多勤"，阈值决定"多近"。
 * 2026-11-27 用户要求把它们收进一张卡，并把阈值标题简化为「解锁阈值」。
 *
 * 【扫描与权限】
 * 选车/测强度都要 App 自己开一次扫描 ⇒ 需要 API 31+ 的 `BLUETOOTH_SCAN`/`BLUETOOTH_CONNECT`。
 * 权限申请交给 `SettingsActivity`（本工程没有 activity-compose，launcher 只能在 Activity 注册），
 * 通过 [SettingsState.requestBlePermission] 回调注入。
 */
@Composable
fun BleTab(topInset: Dp = 0.dp) {
    LaunchedEffect(Unit) {
        SettingsState.reloadBleHookState()
    }
    LazyColumn(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            top = topInset + 12.dp,
            bottom = 24.dp,
        ),
    ) {
        item { BleMasterCard() }
        item { BleGuideCard() }
        item { BlePickCard() }
        item { BleAutoPowerCard() }
        item { BleScreenCard() }
        item { BleSignalCard() }
        item { BleDutyCard() }
        item { Spacer(Modifier.height(72.dp)) }
    }
}

/** BLE 页内的临时状态（扫描结果 / 测量中）。放 object 里以便切页后不丢。 */
object BleUiState {
    var devices: List<BleScanner.Dev> by mutableStateOf(emptyList())
    var scanning: Boolean by mutableStateOf(false)
    /** 选车弹窗是否可见（点「选择车机BLE蓝牙」即打开，列表里实时填扫描结果）。 */
    var showPicker: Boolean by mutableStateOf(false)
    /** 最近一次测量结果（dBm）；null = 未测 / 无信号。 */
    var lastRssi: Int? by mutableStateOf(null)
    /** 最近一次测量的标签（"手持" / "口袋"）。 */
    var lastTag: String by mutableStateOf("")
    var measuring: Boolean by mutableStateOf(false)
    /** 口袋测量的倒计时（3→2→1，0 = 未在倒计时）。 */
    var pocketCountdown: Int by mutableStateOf(0)
    /** 扫描提示（无权限 / 蓝牙关闭 / 没扫到）。 */
    var hint: String by mutableStateOf("")
    /** 进入页面时是否已自动扫过一次（避免每次切页都扫、也避免用户点了还等扫描）。 */
    var autoScanned: Boolean by mutableStateOf(false)
}

// ---------------- ① 总开关 ----------------

@Composable
private fun BleMasterCard() {
    val canEdit = SettingsState.bridgeAvailable && SettingsState.credPresent
    BhCard {
        SwitchPreference(
            checked = canEdit && SettingsState.bleEnabled,
            onCheckedChange = { XposedServiceGate.writeBleEnabled(it) },
            title = "BLE解锁",
            summary = bleMasterSummary(),
            enabled = canEdit,
        )
    }
}

private fun bleMasterSummary(): String = when {
    !SettingsState.bridgeAvailable -> "尚未接入系统框架：请在 LSPosed 里勾选本模块并重启"
    !SettingsState.credPresent -> "尚未授权：请先在首页完成扫码授权"
    // Hook 就绪判断必须排在"选车"之前：没注入蓝牙时，先选车也收不到任何广播
    !SettingsState.bleHookReady -> "蓝牙服务未就绪：请在 LSPosed 里给本模块勾选「蓝牙」作用域并重启"
    SettingsState.bleMac.isEmpty() -> "服务已就绪，还没选择车机蓝牙（见下方「选择车机BLE蓝牙」）"
    else -> "靠近车辆自动解锁"
}

// ---------------- ② 使用须知 ----------------

@Composable
private fun BleGuideCard() {
    BhCard {
        // 2026-11-27 用户要求：**不要小字**，做成"矮卡片"。
        // 不传 `summary` 时 miuix 只渲染标题行，高度就是一个标准单行（InsideMargin 16dp）；
        // 之前那句"信号强度、耗电、误触发与重新学习"是自造的卖点罗列，删掉不损失信息
        // —— 点进去第一段就是这些内容。
        ArrowPreference(
            title = "使用须知",
            onClick = { SettingsState.openBleGuide?.invoke() },
        )
    }
}

// ---------------- ③ 选车 + 帧粒度 + 优化 + 解锁阈值 ----------------

@Composable
private fun BlePickCard() {
    val ctx = LocalContext.current
    BhCard {
        // 一行到位：**点它直接弹列表**（2026-11-25 用户反馈：原来点一下只是后台扫 8 s，
        // 扫完才冒出另一个下拉行，等于要连点两次、且点完立刻看不到任何东西）。
        // 现在点击立刻开弹窗，弹窗里"正在扫描 → 列出设备"同一个界面完成。
        // 用 `ArrowPreference`（而不是 `BasicComponent`）：右侧带箭头，视觉上明确"可点"，
        // 与「使用须知」保持一致（2026-11-26 用户要求）。
        ArrowPreference(
            title = "选择车机BLE蓝牙",
            summary = when {
                SettingsState.bleMac.isNotEmpty() ->
                    "${SettingsState.bleName.ifEmpty { "已绑定" }} · ${SettingsState.bleMac}"
                BleUiState.scanning -> "正在扫描附近设备…"
                BleUiState.hint.isNotEmpty() -> BleUiState.hint
                else -> "点此选择（坐到车里或贴近车边时最准）"
            },
            onClick = {
                BleUiState.showPicker = true
                // 每次打开都重扫：停车场里车的位置/信号时刻在变，用旧的列表选车会选错
                startDeviceScan(ctx) { ok ->
                    if (!ok) SettingsState.requestBlePermission?.invoke()
                }
            },
        )
        CardDivider()

        // ---- 帧粒度：单帧 / 双帧（miuix 官方 `TabRow`，3.5.1 取代自拼的两枚 Button）----
        //
        // 【为什么用 TabRow】3.5.0 曾因"选中段贴边圆角被裁、换段时整行横向偏移"改用两枚
        // Button 自拼；实测那两条都不是 TabRow 的固有缺陷，而是**宽度没锁死**：
        // TabRow 按「可用宽度 ÷ 段数」反推每段宽度（`calculateTabWidth`），再按选中项
        // `scrollToItem(index, centerOffset)` 居中。只要两段总宽**恰好等于**可用宽度，
        // 就没有滚动范围、`scrollToItem` 被钳到 0，既不偏移也不裁角。
        // 所以这里用 `BoxWithConstraints` 把 min/max 都锁成 `(宽 - 间距) ÷ 2`，
        // 视觉与官方示例 App 一致：未选 = 1dp 描边 + 次要文字，选中 = 浅色实底 + 加粗。
        Column(Modifier.fillMaxWidth()) {
            BoxWithConstraints(
                Modifier
                    .fillMaxWidth()
                    // 与 miuix preference 行同款留白（`BasicComponentDefaults.InsideMargin`
                    // 就是 16dp 一圈）：上 16dp 拉开与分割线的距离（2026-11-27 用户：
                    // 之前是 0，控件紧贴分割线）。下边不在这里留 —— 交给下面那句小字，
                    // 免得控件与小字之间也出现 16dp 的空隙。
                    .padding(start = 16.dp, end = 16.dp, top = 16.dp),
            ) {
                // 间距 8dp 由 `itemSpacing` 提供，所以每段 = (总宽 - 8) / 2
                val seg = (maxWidth - 8.dp) / 2
                TabRow(
                    tabs = listOf("单帧解锁", "双帧解锁"),
                    selectedTabIndex = if (SettingsState.bleFrameMode == 2) 1 else 0,
                    onTabSelected = { idx ->
                        // TabRow 没有 enabled 参数：BLE 总开关关着时忽略点击（与其它行一致）
                        if (SettingsState.bleEnabled) {
                            XposedServiceGate.writeBleFrameMode(if (idx == 1) 2 else 1)
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = TabRowDefaults.tabRowColors(
                        // 卡底色和 `surfaceContainer`/`surfaceContainerHigh` 在深色主题里
                        // 实测是同一个值（#242424，真机取色确认），用 token 做选中底就等于
                        // 看不见 —— 只剩加粗文字、像禁用。改用 onSurface 10% 叠加：
                        // 深色 → 变亮、浅色 → 变暗，两个主题都成立且不引入主色。
                        backgroundColor = androidx.compose.ui.graphics.Color.Transparent,
                        contentColor = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        selectedBackgroundColor = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.10f),
                        selectedContentColor = MiuixTheme.colorScheme.onSurface,
                    ),
                    minWidth = seg,
                    maxWidth = seg,
                    itemSpacing = 8.dp,
                )
            }
            Spacer(Modifier.height(8.dp))
            BhText(
                // 2026-11-27 用户定稿：只说"怎么判"，不再带"更快/更稳"的评价性尾巴
                if (SettingsState.bleFrameMode == 2) {
                    "连续两帧信号强度都超过阈值时下发解锁指令"
                } else {
                    "只要检测到一次信号强度超过阈值即下发解锁指令"
                },
                slot = BhTextStyle.Footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                // 下 16dp：与上面控件的上 16dp 对称，让这句小字到底部分割线也是标准距离
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            )
        }
        CardDivider()

        // ---- 优化解锁体验：66/660（10% 占空比）----
        // 3.5.1：只在「开开关 / 启动模块 App / 屏幕切换之后」三个瞬间写，
        // 被别的 App 改写后不再实时纠回（用户明确接受）。
        SwitchPreference(
            checked = SettingsState.bleBoost,
            onCheckedChange = { XposedServiceGate.writeBleBoost(it) },
            title = "优化解锁体验",
            summary = "略微提升功耗以优化解锁体验",
            enabled = SettingsState.bleEnabled,
        )
        CardDivider()

        SliderPreference(
            value = SettingsState.bleScreenThreshold.toFloat(),
            onValueChange = { SettingsState.bleScreenThreshold = it.toInt() },
            // 3.5.0：帧粒度不再按屏幕区分 ⇒ 这不再是"亮屏专用"阈值，标题简化
            title = "解锁阈值",
            // 2026-11-26 用户：不再显示退出阈值，只留一句易懂的阈值方向说明。
            // 旧文案很长，会把行内右对齐的 valueText（-79 dBm）顶到小字末尾，看着很挤；
            // 缩成短句后与右侧数值拉开自然间距（与设置页 slider 同一观感）。
            summary = "数值越负越容易触发",
            valueText = "${SettingsState.bleScreenThreshold} dBm",
            valueRange = -90f..-40f,
            // -90..-40 步长 1 ⇒ 中间可取 49 个值
            steps = 49,
            onValueChangeFinished = {
                XposedServiceGate.writeBleScreenThreshold(SettingsState.bleScreenThreshold)
            },
            enabled = SettingsState.bleEnabled,
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
        )
    }
}

/**
 * 选车弹窗（`docs/46` §8 的「选择车机BLE蓝牙」下拉）。
 *
 * 【为什么用弹窗而不是 `GlassDropdownPreference`】
 * 原生下拉必须在**点之前**就有 items；而我们的 items 只能靠现场扫描产生。
 * 用下拉就得"先扫 → 再点 → 才弹"，正是用户不接受的两步操作。
 * 弹窗可以在同一个界面里完成"扫描中 → 列出设备 → 点选"，且能顺带给出重新扫描入口。
 *
 * 【必须挂在 Scaffold 的 MiuixPopupHost 下】（`BhDialogs` 文件头有完整原因），
 * 所以本组件由 `SettingsActivity.MainEntry` 统一挂载。
 */
@Composable
fun BleDeviceDialog() {
    val ctx = LocalContext.current
    BhGlassDialog(
        show = BleUiState.showPicker,
        title = "选择车机 BLE 蓝牙",
        summary = if (BleUiState.scanning) {
            "请在车内主驾进行扫描｜正在扫描附近设备…（约 8 秒）"
        } else {
            "请在车内主驾进行扫描｜列表按信号强度排序，在贴近车辆时，通常第一位就是您的车"
        },
        onDismiss = { BleUiState.showPicker = false },
        backdrop = LocalBhBackdrop.current,
    ) {
        Column(Modifier.fillMaxWidth()) {
            val list = BleUiState.devices
            if (list.isEmpty()) {
                BhText(
                    text = if (BleUiState.scanning) "扫描中…" else
                        (BleUiState.hint.ifEmpty { "没有扫到比亚迪车辆" }),
                    slot = BhTextStyle.Body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 12.dp),
                )
            } else {
                list.forEach { d ->
                    val selected = d.mac.equals(SettingsState.bleMac, ignoreCase = true)
                    BasicComponent(
                        title = d.name + if (selected) "（当前）" else "",
                        summary = "${d.mac} · ${d.rssi} dBm",
                        onClick = {
                            XposedServiceGate.writeBleTarget(d.mac, d.name)
                            BleUiState.showPicker = false
                            Toast.makeText(ctx, "已绑定 ${d.name}", Toast.LENGTH_SHORT).show()
                        },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GlassDialogButton(
                    onClick = {
                        startDeviceScan(ctx) { ok ->
                            if (!ok) SettingsState.requestBlePermission?.invoke()
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    BhText(
                        if (BleUiState.scanning) "扫描中…" else "重新扫描",
                        slot = BhTextStyle.Button,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                }
                GlassDialogButton(
                    onClick = { BleUiState.showPicker = false },
                    modifier = Modifier.weight(1f),
                ) {
                    BhText(
                        "关闭",
                        slot = BhTextStyle.Button,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

private fun startDeviceScan(
    ctx: android.content.Context,
    onNeedPermission: (Boolean) -> Unit,
) {
    if (BleUiState.scanning) return
    if (!BleScanner.hasPermission(ctx)) {
        BleUiState.hint = "缺少蓝牙权限，点此申请"
        onNeedPermission(false)
        return
    }
    if (!BleScanner.isBluetoothOn(ctx)) {
        BleUiState.hint = "蓝牙未开启，请先打开蓝牙"
        return
    }
    BleUiState.scanning = true
    BleUiState.hint = ""
    BleScanner.devices(ctx, 8000L) { list ->
        BleUiState.scanning = false
        BleUiState.devices = list
        BleUiState.hint = if (list.isEmpty()) {
            "没有扫到 BYD 设备：请坐进车里或贴近车边再试"
        } else {
            ""
        }
    }
}

// ---------------- ④ 自动上电 ----------------

@Composable
private fun BleAutoPowerCard() {
    BhCard {
        SwitchPreference(
            checked = SettingsState.bleAutoPower,
            onCheckedChange = { XposedServiceGate.writeBleAutoPower(it) },
            title = "BLE解锁自动上电",
            summary = "解锁成功后按下面选择继续上电；关闭则只解锁",
            enabled = SettingsState.bleEnabled,
        )
        CardDivider()
        // 2026-11-26 用户要求：两项之间**不要分割线**，视觉与文案都照抄首页那张卡
        // （HomeTab 的「APP解锁自动上电」）—— 两个单选本就是一个整体的二选一，
        // 中间再切一条线会读成三行独立设置。
        RadioButtonPreference(
            title = "开门上电",
            summary = "解锁后窗口期内打开主驾门上电",
            selected = SettingsState.blePowerMode.equals("M1", ignoreCase = true),
            onClick = { XposedServiceGate.writeBlePowerMode("M1") },
            colors = RadioButtonPreferenceDefaults.radioButtonPreferenceColors(),
            radioButtonLocation = RadioButtonLocation.Start,
            enabled = SettingsState.bleEnabled && SettingsState.bleAutoPower,
        )
        RadioButtonPreference(
            title = "解锁上电",
            summary = "解锁后自动上电",
            selected = SettingsState.blePowerMode.equals("M2", ignoreCase = true),
            onClick = { XposedServiceGate.writeBlePowerMode("M2") },
            colors = RadioButtonPreferenceDefaults.radioButtonPreferenceColors(),
            radioButtonLocation = RadioButtonLocation.Start,
            enabled = SettingsState.bleEnabled && SettingsState.bleAutoPower,
        )
    }
}

// ---------------- ⑤ 息屏解锁 / 夜间可用 / 口袋模式（3.5.0 合并成一张卡）----------------

@Composable
private fun BleScreenCard() {
    // 依赖链：夜间/口袋只在"息屏也判"的前提下才有意义（亮屏时系统本来就照常扫）。
    val canScreenOff = SettingsState.bleEnabled
    val dependent = canScreenOff && SettingsState.bleScreenOff
    BhCard {
        SwitchPreference(
            checked = SettingsState.bleScreenOff,
            onCheckedChange = { XposedServiceGate.writeBleScreenOff(it) },
            title = "息屏BLE解锁",
            summary = "让息屏状态也能解锁",
            enabled = canScreenOff,
        )
        CardDivider()
        // 夜间限制只发生在"息屏 + 夜间"，所以息屏解锁关着时直接置灰（2026-11-26 用户要求）。
        SwitchPreference(
            checked = SettingsState.bleNight,
            onCheckedChange = { XposedServiceGate.writeBleNight(it) },
            title = "夜间可用",
            summary = if (!SettingsState.bleScreenOff) {
                "需先打开「息屏BLE解锁」：夜间限制只在息屏时才生效"
            } else {
                // 2026-11-27 用户定稿：一句话说清"做什么 + 代价"
                "22:00~6:00息屏时保持扫描，会增加夜间功耗"
            },
            enabled = dependent,
        )
        CardDivider()
        // 口袋模式的语义是"息屏时用更宽松的阈值"，息屏解锁关着时它没有意义 —— 同样置灰。
        SwitchPreference(
            checked = SettingsState.blePocket,
            onCheckedChange = { XposedServiceGate.writeBlePocket(it) },
            title = "口袋模式",
            summary = if (!SettingsState.bleScreenOff) {
                "需先打开「息屏BLE解锁」：口袋模式只在息屏时生效"
            } else {
                "息屏时视为在口袋，改用宽松阈值"
            },
            enabled = dependent,
        )
        CardDivider()
        SliderPreference(
            value = SettingsState.blePocketThreshold.toFloat(),
            onValueChange = { SettingsState.blePocketThreshold = it.toInt() },
            title = "口袋模式解锁阈值",
            summary = "数值越负越容易触发",
            valueText = "${SettingsState.blePocketThreshold} dBm",
            valueRange = -90f..-40f,
            steps = 49,
            onValueChangeFinished = {
                XposedServiceGate.writeBlePocketThreshold(SettingsState.blePocketThreshold)
            },
            enabled = dependent && SettingsState.blePocket,
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
        )
    }
}

// ---------------- ⑧ 信号强度 ----------------

@Composable
private fun BleSignalCard() {
    val ctx = LocalContext.current
    BhCard {
        BasicComponent(
            title = "信号强度",
            summary = when {
                BleUiState.pocketCountdown > 0 ->
                    "${BleUiState.pocketCountdown} 秒后开始取样，请把手机放进口袋"
                BleUiState.measuring -> "测量中…（请保持手机位置不动）"
                BleUiState.lastRssi != null -> "${BleUiState.lastTag} ${BleUiState.lastRssi} dBm"
                SettingsState.bleMac.isEmpty() -> "请先选择车机蓝牙"
                else -> "尚未测量"
            },
            startAction = {
                Icon(
                    imageVector = BhIcons.ble,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MiuixTheme.colorScheme.onSurface,
                )
            },
        )
        // 两枚上下通栏：并排时中文按钮文案会被挤成两行（实测「获取当前信号 / 强度」），
        // 通栏是 miuix 卡片里最常见的按钮形态，也保住了原来的完整文案。
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 用 miuix 官方 Button 的默认配色（主色实底 + 官方圆角/内边距），
            // 不再用项目自绘的 Ink 实底按钮（2026-11-25 用户要求「符合 miuix 标准」）。
            BleMeasureButton(
                text = "获取当前信号强度",
                enabled = !BleUiState.measuring && SettingsState.bleMac.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) { measure(ctx, delayMs = 0L, tag = "手持") }
            BleMeasureButton(
                text = "获取口袋信号强度",
                enabled = !BleUiState.measuring && SettingsState.bleMac.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) { measure(ctx, delayMs = 3000L, tag = "口袋") }
        }
        Spacer(Modifier.height(4.dp))
    }
}

// ---------------- ⑦ 扫描参数（只读诊断，3.5.0 新增；3.5.1 收成一行）----------------

/**
 * 扫描参数卡片读到的系统值。
 *
 * 【为什么 App 侧能读】`Settings.Global` 的**读**不需要任何权限（`BleMarker`/`TripleSwitch`
 * 早就在用这条），只有写才要 `WRITE_SECURE_SETTINGS`。所以这卡零权限、零 root。
 *
 * 【为什么只显示名义占空比】实测帧数要 hook 侧统计再回传，链路长、还得等 30 s；
 * 这里要的是"看一眼当前参数对不对"，窗口÷周期 已经够用。3.5.1 用户要求把它并进
 * 「扫描参数」那一行，并删掉「当前占空比」「与优化解锁体验对比」两行与读取时间。
 */
private object BleDutyState {
    var windowMs: Int by mutableStateOf(-1)
    var intervalMs: Int by mutableStateOf(-1)
    var error: String by mutableStateOf("")

    val valid: Boolean get() = windowMs > 0 && intervalMs > 0
    val dutyPct: Float get() = if (valid) windowMs * 100f / intervalMs else 0f
}

private const val K_SCAN_WINDOW = "ble_scan_low_power_window_ms"
private const val K_SCAN_INTERVAL = "ble_scan_low_power_interval_ms"

/** 读一次系统扫描参数（阻塞调用，务必放在 IO 线程）。 */
private fun readScanParams(ctx: android.content.Context) {
    try {
        val cr = ctx.contentResolver
        val w = android.provider.Settings.Global.getInt(cr, K_SCAN_WINDOW, -1)
        val i = android.provider.Settings.Global.getInt(cr, K_SCAN_INTERVAL, -1)
        BleDutyState.windowMs = w
        BleDutyState.intervalMs = i
        BleDutyState.error = if (w > 0 && i > 0) "" else "读不到这两个键（机型/版本可能不同名）"
    } catch (t: Throwable) {
        BleDutyState.error = "读取失败：" + t.javaClass.simpleName
    }
}

@Composable
private fun BleDutyCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        if (!BleDutyState.valid) withContext(Dispatchers.IO) { readScanParams(ctx) }
    }
    BhCard {
        BasicComponent(
            title = "扫描参数",
            summary = when {
                BleDutyState.error.isNotEmpty() -> BleDutyState.error
                !BleDutyState.valid -> "尚未读取"
                else -> buildString {
                    append("窗口 ").append(BleDutyState.windowMs).append(" ms")
                    append(" · 周期 ").append(BleDutyState.intervalMs).append(" ms")
                    // 占空比 = 窗口 ÷ 周期（平均发现延迟 ∝ 1/占空比，周期本身被约掉）
                    append(" · 占空比 ")
                    append("%.1f%%".format(BleDutyState.dutyPct))
                    // 3.5.1：不再显示 `fast_connect_ble_scan_mode` —— 它的 0/1/2 语义没验证过，
                    // 摆在这里只会让人问"mode 1 是什么意思"，而且会让这一行换行（真机截图）。
                }
            },
            startAction = {
                Icon(
                    imageVector = BhIcons.ble,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MiuixTheme.colorScheme.onSurface,
                )
            },
        )
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // 3.5.1：按钮文案不带读取时刻（用户要求），时间也没有任何判读价值
            BleMeasureButton(
                text = "重新读取",
                enabled = true,
                modifier = Modifier.fillMaxWidth(),
            ) {
                scope.launch { withContext(Dispatchers.IO) { readScanParams(ctx) } }
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

/** miuix 标准按钮（默认配色/圆角/内边距，仅把最小宽度放开以便并排两枚）。 */
@Composable
private fun BleMeasureButton(
    text: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        cornerRadius = ButtonDefaults.CornerRadius,
        minWidth = 0.dp,
        minHeight = ButtonDefaults.MinHeight,
        colors = ButtonDefaults.buttonColors(),
        insideMargin = ButtonDefaults.InsideMargin,
    ) {
        // 必须跟随按钮自己的内容色，**不能写死 onPrimary**：
        // 浅色模式下禁用态容器是浅灰，写死白色 → 文字几乎看不见（2026-11-26 用户截图）。
        // miuix 的组件把 `LocalContentColor` 按 enabled/disabled 设好了，直接取即可。
        BhText(text, slot = BhTextStyle.Button, color = LocalContentColor.current)
    }
}

/**
 * 测量一次强度。
 *
 * @param delayMs 口袋测量传 3000：给人"把手机放回口袋"的时间（用户 2026-11-25 明确要求）。
 *                这段时间在卡片的副标题上做**倒计时**（3→2→1），否则用户会以为按钮没反应。
 * @param tag     结果标签（仅显示）
 *
 * 结论**只显示、不改任何阈值**（`D46-16`）：口袋里差多少因人而异，
 * 自动改写会把用户自己调好的值冲掉。
 */
private fun measure(
    ctx: android.content.Context,
    delayMs: Long,
    tag: String,
) {
    if (!BleScanner.hasPermission(ctx)) {
        SettingsState.requestBlePermission?.invoke()
        Toast.makeText(ctx, "需要蓝牙权限才能测量", Toast.LENGTH_SHORT).show()
        return
    }
    if (!BleScanner.isBluetoothOn(ctx)) {
        Toast.makeText(ctx, "请先打开蓝牙", Toast.LENGTH_SHORT).show()
        return
    }
    BleUiState.measuring = true
    if (delayMs > 0L) startCountdown((delayMs / 1000L).toInt())
    BleScanner.measure(
        ctx = ctx,
        mac = SettingsState.bleMac,
        delayMs = delayMs,
        durationMs = 3000L,
    ) { rssi, frames ->
        BleUiState.measuring = false
        BleUiState.pocketCountdown = 0
        BleUiState.lastTag = tag
        BleUiState.lastRssi = rssi
        if (rssi == null) {
            Toast.makeText(ctx, "没有收到这台车的广播（帧数 0）", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(ctx, "$tag $rssi dBm（${frames} 帧中位）", Toast.LENGTH_SHORT).show()
        }
    }
}

/**
 * 副标题上的倒计时（只在口袋测量前用）。
 *
 * 用一条短命线程 + 主线程回写状态：`BleScanner.measure` 的 delay 是内部 Handler 延时，
 * 拿不到进度回调，而倒计时必须每秒重绘一次。全程≤3 秒，用完即止，不是常驻线程。
 */
private fun startCountdown(seconds: Int) {
    BleUiState.pocketCountdown = seconds
    Thread({
        var left = seconds
        while (left > 0) {
            try {
                Thread.sleep(1000L)
            } catch (_: InterruptedException) {
                return@Thread
            }
            left--
            val v = left
            mainHandler.post { BleUiState.pocketCountdown = v }
        }
    }, "bydhooker-ble-countdown").apply { isDaemon = true }.start()
}

private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

/** 保留给后续「自动选最强」入口（当前 UI 未使用，避免死代码告警）。 */
@Suppress("unused")
private fun pickStrongest(): BleScanner.Dev? =
    BleUiState.devices.maxByOrNull { it.rssi }
