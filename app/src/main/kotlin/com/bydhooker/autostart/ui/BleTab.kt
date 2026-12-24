package com.bydhooker.autostart.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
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
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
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
 * 【页面结构（4.8.0 用户改版）】
 *  ① 总开关 → ② 使用须知 → ③ 选车 + 优化 + 解锁阈值
 *  → ④ 夜间可用 / 口袋模式（合并卡；4.5.0 起息屏恒判）
 *  → ⑤ 自动上电（含 M1/M2 子项）→ ⑥ 离车落锁
 *  → ⑦ 信号强度（两个测量按钮）→ ⑧ 扫描参数（只读诊断，3.5.1 起占空比并入这一行）
 *
 * 【2026-12-01 两处改版】
 *  · 删掉「帧粒度（单帧 / 双帧）」控件，判定恒为单帧 —— 双帧要连中两帧，而实测帧间隔
 *    中位 6 s、最大 16 s，等第二帧常常要多花 5~10 s，收益远不抵延迟。
 *  · 「自动上电」卡挪到「离车落锁」上方：两者一个管来、一个管走，先来后走更顺。
 *
 * 【为什么"选车 + 优化 + 阈值"在同一张卡】
 * 设计图里它们共用一组边线，且都属于"怎么判这一帧"：
 * 选车决定"看谁"，优化决定"扫多勤"，阈值决定"多近"。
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
        item { BleScreenCard() }
        item { BleAutoPowerCard() }
        item { BleLockCard() }
        item { BleSignalCard() }
        item { BleDutyCard() }
        item { Spacer(Modifier.height(72.dp)) }
    }
}

/** BLE 页内的临时状态（扫描结果 / 测量中）。放 object 里以便切页后不丢。 */
object BleUiState {
    var devices: List<BleScanner.Dev> by mutableStateOf(emptyList())
    var scanning: Boolean by mutableStateOf(false)
    /** 选车弹窗是否可见（点「选择车辆BLE」即打开，列表里实时填扫描结果）。 */
    var showPicker: Boolean by mutableStateOf(false)
    /**
     * 「选择车机蓝牙」的已配对列表（`docs/79`；与上面的 BLE 选车是两回事）。
     *
     * 2026-12-07 23:5x 起该行改为原生下拉（`GlassDropdownPreference`），
     * 不再有 `showCarBtPicker` 弹窗状态 —— 下拉的展开态由 miuix 组件自己管。
     */
    var carBtList: List<BleScanner.Bonded> by mutableStateOf(emptyList())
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
    SettingsState.bleMac.isEmpty() -> "服务已就绪，还没选择车辆 BLE（见下方「选择车辆BLE」）"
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

// ---------------- ③ 选车 + 优化 + 解锁阈值 ----------------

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
            title = "选择车辆BLE",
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

        // ---- 选择车机蓝牙（2026-12-07，`docs/79`）----
        // 与上面「选择车辆BLE」**不是同一个东西**：那个是车旁 BLE 广播（`BYD BLE3`，
        // 近距离判据）；这个选的是**车机 BR/EDR**（`元Pro` 这类已配对设备），
        // 用在"车机是否仍在通电"的三条门禁上。两个地址不同，不能互相替代。
        //
        // 【2026-12-07 23:5x 用户要求：改成真·原生下拉（参照设置页「NFC 触发卡」）】
        // 选的是**已配对列表**，点开之前就有 items（不像上面那个要现场扫描才有），
        // 所以能用 `GlassDropdownPreference`（miuix-glass 原生玻璃下拉，非弹窗）。
        BleCarBtDropdown()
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

        // ---- 解锁校验车况（2026-12-07 用户要求，紧挨「优化解锁体验」之下）----
        // 车速校验拦"车在动"，这一项拦"车已上电但静止"：上电状态下靠近车边再发一次解锁
        // 既多余又可能与官方 App / 钥匙正在进行的操作打架。
        // 只有明确 `powerGear == 3` 才算上电 ⇒ 取不到车况时仍放行（docs/67 U4 同口径）。
        SwitchPreference(
            checked = SettingsState.bleUnlockPowerCheck,
            onCheckedChange = { XposedServiceGate.writeBleUnlockPowerCheck(it) },
            title = "解锁校验车况",
            summary = "开启后仅下电状态才会解锁",
            enabled = SettingsState.bleEnabled,
        )
        CardDivider()

        SliderPreference(
            value = SettingsState.bleScreenThreshold.toFloat(),
            onValueChange = { SettingsState.bleScreenThreshold = it.toInt() },
            // 亮屏时用的解锁阈值（息屏走口袋阈值，见 ⑤ 卡）。4.8.0 删掉帧粒度后不再有"亮屏专用"的说法
            title = "解锁阈值",
            // 2026-11-26 用户：不再显示退出阈值，只留一句易懂的阈值方向说明。
            // 旧文案很长，会把行内右对齐的 valueText（-79 dBm）顶到小字末尾，看着很挤；
            // 缩成短句后与右侧数值拉开自然间距（与设置页 slider 同一观感）。
            summary = "数值越负越容易触发",
            valueText = "${SettingsState.bleScreenThreshold} dBm",
            // 2026-11-30：上界由 -40 收到 -60；2026-12-24（6.3.13）用户拍板放宽到 **-50**，
            // 让贴车近距场景（实测贴车 -44~-52）也能设到合适门槛。
            valueRange = -90f..-50f,
            // Compose 的 steps = 中间刻度数（不含两端）。-90..-50 跨 40、步长 1 ⇒ 40 段 ⇒ 39
            steps = 39,
            onValueChangeFinished = {
                XposedServiceGate.writeBleScreenThreshold(SettingsState.bleScreenThreshold)
            },
            enabled = SettingsState.bleEnabled,
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
        )
    }
}

/**
 * 「选择车机蓝牙」原生下拉（`docs/79`）。
 *
 * 【为什么这个能用下拉、上面那个不能】上面选的是**车旁 BLE 广播**，items 只能靠现场扫描
 * 产生（点之前是空的）；这里选的是**已配对设备**，`getBondedDevices()` 同步就能给全量，
 * 点开前 items 已经在手 ⇒ 可以直接用 miuix 原生 `GlassDropdownPreference`。
 *
 * 【为什么不是弹窗】2026-12-07 用户要求「参照设置页的 NFC 触发卡选择」改成下拉，
 * 即 `NfcCardPicker.kt` 同一套组件（真机已验证该组件在本 Scaffold 下可用）。
 *
 * 【每行只显示「名称 · MAC」】用户要求参照「选择车辆BLE」的副行格式，
 * 不再出现「…尾号 · 车机 · 未连接」这类附加信息。
 */
@Composable
private fun BleCarBtDropdown() {
    val ctx = LocalContext.current
    // 下拉要求"点开之前就有 items" ⇒ 进入本卡先加载一次（切页回来会重新组合，顺带刷新）。
    // 没权限时不查（`refreshBonded` 会弹 Toast，进页面就弹太吵），由行内 summary 提示授权。
    LaunchedEffect(Unit) {
        if (BleScanner.hasPermission(ctx)) refreshBonded(ctx)
    }
    val list = BleUiState.carBtList
    val hasPerm = BleScanner.hasPermission(ctx)
    val picked = list.firstOrNull {
        it.mac.equals(SettingsState.bleCarBtMac, ignoreCase = true)
    }
    GlassDropdownPreference(
        onSelectedIndexChange = { index ->
            // 越界（理论上不会）时静默不写，与 `NfcCardPicker` 同口径
            list.getOrNull(index)?.let { d -> XposedServiceGate.writeBleCarBtTarget(d.mac) }
        },
        items = list.map { "${it.name} · ${it.mac}" },
        selectedIndex = list.indexOfFirst {
            it.mac.equals(SettingsState.bleCarBtMac, ignoreCase = true)
        },
        title = "选择车机蓝牙",
        // 选中时右侧已经显示「名称 · MAC」，这里不再重复；未选/找不到时才给一句说明。
        summary = when {
            !hasPerm -> "缺少蓝牙权限，请先在本页授权"
            SettingsState.bleCarBtMac.isEmpty() -> "请选择车机媒体蓝牙"
            picked == null -> "所选设备已不在已配对列表（可能已解绑或换了车）"
            else -> null
        },
        backdrop = LocalBhBackdrop.current,
        // 弹层宽默认上限 288 dp，名称较长的设备会把 MAC 省略成「3C:AF:…」。
        // 用户 2026-12-07 明确"MAC 被省略也没关系"（选中的那台在行内 summary 里是完整的），
        // 因此不为显示更全去改 `GlassPopupSizing` 默认值。
        enabled = SettingsState.bleEnabled && hasPerm,
    )
}

/**
 * 选车弹窗（`docs/46` §8 的「选择车辆BLE」下拉）。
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
        title = "选择车辆 BLE",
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

/** 读取已配对列表（同步返回，回调在主线程）。 */
private fun refreshBonded(ctx: android.content.Context) {
    if (!BleScanner.hasPermission(ctx)) {
        BleUiState.carBtList = emptyList()
        Toast.makeText(ctx, "缺少蓝牙权限，请先在本页授权", Toast.LENGTH_SHORT).show()
        return
    }
    BleScanner.bonded(ctx) { list -> BleUiState.carBtList = list }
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

// ---------------- ⑥ 离车落锁（4.7.0 从③卡里独立出来；4.8.0 起排在自动上电之后）----------------

/**
 * 离车落锁卡：两个开关 + 「自定义落锁阈值」+ 落锁阈值滑块。
 *
 * 【落锁阈值是什么】信号跌破它即判"人走了"（状态机 `exit`，4.7.2 起单帧即算），
 * 同时也是离车落锁的触发阈值之一。默认 = 解锁阈值 − 10 dB。
 *
 * 【为什么滑块上限是 `解锁阈值 − 1` 而不是 `解锁阈值`】阈值都是负数，
 * "不许大于解锁阈值"= `落锁 <= 解锁`。但**相等时滞回带宽度为 0**：解完锁你绕到后备箱，
 * RSSI 刚跌破解锁阈值，一帧就满足"离开"（4.7.2 起单帧即算）→ 立刻落锁。所以留 1 dB 缓冲。
 */
@Composable
private fun BleLockCard() {
    val on = SettingsState.bleEnabled
    val lockOn = on && SettingsState.bleAutoLock
    // 上限跟着"解锁阈值"走：解锁阈值一改，这里立即跟着收（写盘时还会再夹一次）
    val maxLock = SettingsState.bleScreenThreshold - 1
    // 未设置（<0 才算已设；0 是"未设置"哨兵）时显示默认值，避免滑块停在一个诡异位置
    val shown = if (SettingsState.bleLockThreshold < 0) {
        SettingsState.bleLockThreshold.coerceIn(-100, maxLock)
    } else {
        (SettingsState.bleScreenThreshold - 10).coerceIn(-100, maxLock)
    }
    BhCard {
        SwitchPreference(
            checked = SettingsState.bleAutoLock,
            onCheckedChange = { XposedServiceGate.writeBleAutoLock(it) },
            title = "离车自动落锁",
            summary = "离开车辆后自动上锁",
            enabled = on,
        )
        CardDivider()
        // 「落锁下电关窗」：下发的是 `CLOSEAIR` + 1s 后 `CLOSEWINDOW`，但**实车确认下电确实成立**
        // （2026-12-01 用户两次实测：18:45 与 19:57 落锁后车况均为 powerGear=1，且仪表断电）。
        // 6.1.12 用户口径：开关改名「落锁下电关窗」，小字（实现路径说明）不动。
        SwitchPreference(
            checked = SettingsState.bleAutoLockPowerOff,
            onCheckedChange = { XposedServiceGate.writeBleAutoLockPowerOff(it) },
            title = "落锁下电关窗",
            summary = "通过关闭空调指令实现下电",
            enabled = lockOn,
        )
        CardDivider()
        SwitchPreference(
            checked = SettingsState.bleLockCustom,
            onCheckedChange = { XposedServiceGate.writeBleLockCustom(it) },
            title = "自定义落锁阈值",
            summary = "默认为解锁阈值-10db，可自定义",
            enabled = lockOn,
        )
        CardDivider()
        SliderPreference(
            value = shown.toFloat(),
            onValueChange = { SettingsState.bleLockThreshold = it.toInt() },
            title = "落锁阈值",
            summary = "数值越负越难判成已离开",
            valueText = "$shown dBm",
            valueRange = -100f..maxLock.toFloat(),
            // 步长 1 dB：(上限 - 下限) 段 ⇒ 中间刻度数再减 1
            steps = ((maxLock + 100) - 1).coerceAtLeast(1),
            onValueChangeFinished = {
                XposedServiceGate.writeBleLockThreshold(SettingsState.bleLockThreshold)
            },
            enabled = lockOn && SettingsState.bleLockCustom,
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
        )
        CardDivider()
        // 6.3.10（docs/135）：原「离开触发阈值（广播口径）」滑块已去掉 ——
        // 固定 = 落锁阈值 + 10 dB（`BleConfig.leaveAFor` 由 `exitFor(enter)` 推导，随落锁阈值/自定义联动）。
        // 6.3.1（docs/126）：原「断连冷却」滑块已去掉（固定 60 s，执行层
        // `LegacyNear.cooldownMs()` 直接读 `BridgeContract.DEF_BLE_WARM_COOLDOWN_SEC`），
        // 卡内不再留该项与分隔线。
    }
}

// ---------------- ⑤ 自动上电（4.8.0 挪到离车落锁上方）----------------

@Composable
private fun BleAutoPowerCard() {
    BhCard {
        SwitchPreference(
            checked = SettingsState.bleAutoPower,
            onCheckedChange = { XposedServiceGate.writeBleAutoPower(it) },
            title = "BLE解锁自动上电",
            // 6.1.6：上电只走云端 RUNENGINENODRIVE（本地 0x02 车机不认，qinl 3.24.18）。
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

// ---------------- ④ 夜间可用 / 口袋模式（3.5.0 合并成一张卡；4.5.0 去掉息屏开关）----------------

@Composable
private fun BleScreenCard() {
    // 4.5.0：息屏**恒判**（「息屏BLE解锁」开关已删除，用户 2026-12-01 拍板）。
    // 所以夜间/口袋不再是"附属项"——只要总开关开着就能用，不需要任何前置开关。
    // 息屏侧现在唯一的开关就是「夜间可用」：系统 22:00 停扫，开了才整夜扫。
    val on = SettingsState.bleEnabled
    BhCard {
        SwitchPreference(
            checked = SettingsState.bleNight,
            onCheckedChange = { XposedServiceGate.writeBleNight(it) },
            title = "夜间可用",
            // 2026-11-27 用户定稿；2026-12-05 两用户改口径：夜间不再区分亮/灭屏，一律不判
            // 2026-12-05 14:27 用户给定最终文案（照抄，勿自行改写）
            summary = "关闭时 22:00~6:00 BLE不工作。开启后整夜可用，会增加夜间功耗",
            enabled = on,
        )
        CardDivider()
        SwitchPreference(
            checked = SettingsState.blePocket,
            onCheckedChange = { XposedServiceGate.writeBlePocket(it) },
            title = "口袋模式",
            summary = "息屏时视为在口袋，改用宽松阈值",
            enabled = on,
        )
        CardDivider()
        SliderPreference(
            value = SettingsState.blePocketThreshold.toFloat(),
            onValueChange = { SettingsState.blePocketThreshold = it.toInt() },
            title = "口袋模式解锁阈值",
            summary = "数值越负越容易触发",
            valueText = "${SettingsState.blePocketThreshold} dBm",
            valueRange = -90f..-50f,
            steps = 39,
            onValueChangeFinished = {
                XposedServiceGate.writeBlePocketThreshold(SettingsState.blePocketThreshold)
            },
            enabled = on && SettingsState.blePocket,
            hapticEffect = SliderDefaults.SliderHapticEffect.Step,
        )
    }
}

// ---------------- ⑦ 信号强度 ----------------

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
                SettingsState.bleMac.isEmpty() -> "请先选择车辆BLE"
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

// ---------------- ⑧ 扫描参数（只读诊断，3.5.0 新增；3.5.1 收成一行）----------------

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
