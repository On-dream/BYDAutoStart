package com.bydhooker.autostart.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Lock
import top.yukonga.miuix.kmp.icon.symbol.Timer
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * miuix rc06：图标从 miuix-icons（`icon.extended.*`）换为 miuix-icons-symbol
 * （`MiuixIcons.Symbol.*`），`IconValueRow` 仍收 ImageVector → lazy 物化一次并缓存。
 *
 * ⚠️ 符号集里没有同名的 `Home`：车况卡「主驾门」先用 `HomeScreen`（房形），
 *    真机核对图形后如不对再换 `HomeButton`。
 */
private val icTimer by lazy { MiuixIcons.Symbol.Timer.toImageVector() }
private val icHome by lazy { MiuixIcons.Symbol.HomeScreen.toImageVector() }
private val icLock by lazy { MiuixIcons.Symbol.Lock.toImageVector() }
private val icInfo by lazy { MiuixIcons.Symbol.Info.toImageVector() }

/**
 * 车况区块（**2026-11-10 从设置页迁到首页**）。
 *
 * **迁移背景**：用户指定「原本设置页的车况卡片和获取按钮挪到首页」。
 * 车况是用户最常看的运行态信息（主驾门开合 / 门锁 / 上下电 / 数据新鲜度），
 * 放在首页合并卡之后可直接看到，不必切到设置页。
 *
 * 本文件承载整块「车况」相关内容：
 *  - [VehicleStatusCard] —— 车况卡片（默认展示）
 *  - [VehicleStatusButton] —— 「获取车况」按钮（**与卡片分离**，独立放在卡片下方）
 *  - [runVehicleStatusQuery] —— 只读查询链路（**零下发**，见文件末尾说明）
 *
 * **既有约定全部保持不变**（迁移只改位置，不改行为）：
 *  ① 卡片**默认展示**，不等到查询成功才出现；
 *  ② 按钮**与卡片分离**，独立放在卡片下方；
 *  ③ 未获取时各行值位写「未获取」，**不再另起灰色横条**；
 *  ④ 失败信息用 `surfaceContainerHighest` 条保留（成功时不显示「查询成功」）；
 *  ⑤ 档位 / 车辆状态**文字化**，原值以括注保留（见 [vehicleStateText]）。
 */
/**
 * 车况卡片（KernelSU InfoCard 式信息行：图标 + 标题 + 副文本）。
 *
 * 行语义来自官方 `BasicComponent` 的 **title / summary 两槽** —— 值在标题下方，
 * 与 KernelSU `HomeMiuix.kt:478-513` 的信息行同构。
 */
@Composable
fun VehicleStatusCard() {
    val f = SettingsState.diagFields
    // 区分「未查询 / 查询中 / 已有结果」三态。
    val hasData = f.isNotEmpty()
    val message = SettingsState.diagMessage
    // 失败文案统一以「查询失败」开头（查询链路内三处失败分支）→ 精确判定。
    val failed = message != null && message.startsWith("查询失败")
    val lfdText = if (!hasData) "未获取" else (f["lfd"]?.let { when (it) {
        "0" -> "关"; "1" -> "开"; else -> "未知（$it）" } } ?: "—")
    val lockText = if (!hasData) "未获取" else (f["lockFL"]?.let { when (it) {
        "2" -> "已锁"; "1" -> "未锁"; else -> "未知（$it）" } } ?: "—")
    BhCard {
        // 结果区：**始终渲染**。未获取到车况时，各行值直接写「未获取」——
        // 原先是值位显示「—」+ 卡片底部另起一条灰色「未获取车况」横条，
        // 真机观感是同一件事说了两遍、且那条灰条把卡片撑高；现改为**只在值位表达**，
        // 灰条删除（失败信息仍需保留，见下）。
        IconValueRow(icTimer, "数据年龄",
            when {
                !hasData -> "未获取"
                // 服务端没给时间戳（time=0）：如实说不知道，不拿 epoch 差值冒充年龄
                f["ageSec"] == "time=0" -> "未知（服务端未返回时间）"
                else -> f["ageSec"]?.let { "${it} 秒" } ?: "—"
            })
        IconValueRow(icHome, "主驾门", lfdText)
        IconValueRow(icLock, "门锁", lockText)
        // 档位 / 车辆状态：原本是两个裸数字行（截图里是「档位 1」「车辆状态 2」），
        // 现**合并为一行「车辆状态」**并文字化，理由：
        //  ① 实测中 `powerGear` 与 `vehicleState` **恒同现**（01:26 上电 = (3, 0)，
        //     02:03 退出上电 = (1, 2)），拆成两行、且都文字化后必然显示同一句话；
        //  ② 原始数值不丢 —— 以括注形式保留在文字后面，排障仍能看到原值。
        // 映射依据（**不编造**）：`powerGear == 3` = 已上电是**实测确认**的上电判据；
        // `1` = 未上电来自上述配对观测；`0` 与 `vehicleState == 1` 的语义项目内
        // 【不知道】（`01` §14 待确认项 #14）→ 一律显示「未知（原值）」。
        IconValueRow(icInfo, "车辆状态", if (hasData) vehicleStateText(f) else "未获取")
        // 状态行：**只在查询失败时渲染**（未查询的「未获取」已在各行值位表达，
        // 不再另起一条灰条重复；成功时同样不显示「查询成功」——用户拍板）。
        if (failed) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(8.dp),
                color = MiuixTheme.colorScheme.surfaceContainerHighest,
            ) {
                BhText(
                    text = message.orEmpty(),
                    slot = BhTextStyle.Footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceSecondary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * 车况查询按钮：**与卡片分离**、独立放在卡片下方；
 * 文案 `获取车况` / `获取中…` / `重新获取`，官方主色（`buttonColorsPrimary()`）。
 */
@Composable
fun VehicleStatusButton() {
    val diagEnabled = SettingsState.bridgeAvailable && SettingsState.enabled &&
        SettingsState.credPresent
    val hasData = SettingsState.diagFields.isNotEmpty()
    val querying = SettingsState.diagMessage == DIAG_QUERYING
    Button(
        onClick = { runVehicleStatusQuery() },
        enabled = diagEnabled && !querying,
        // 卡片自身左右各留 16.dp（`BhCard` 内部），独立按钮同样对齐这条基准线。
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        colors = ButtonDefaults.buttonColorsPrimary(),
    ) {
        BhText(
            text = when {
                querying -> "获取中…"
                hasData -> "重新获取"
                else -> "获取车况"
            },
            slot = BhTextStyle.Button,
            color = MiuixTheme.colorScheme.onPrimary,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * 车辆状态文案：**文字化**表达，不裸显数字。
 *
 * 依据（不编造）：
 *  · `powerGear == 3` → 已上电 —— **实测确认**（也是上电判据 `15` G-1）；
 *  · `powerGear == 1` → 未上电 —— 来自配对观测（01:26 上电时 `powerGear=3`/`vehicleState=0`，
 *    02:03 退出上电态后 `powerGear=1`/`vehicleState=2`，见 `00` §M-2）；
 *  · `powerGear == 0` 与 `vehicleState == 1` 的语义项目内**【不知道】**
 *    （`01` §14 待确认项 #14）→ 显示「未知（原值）」，**不猜测**。
 */
private fun vehicleStateText(f: Map<String, String>): String {
    val gear = f["gear"]
    val state = f["vs"]
    // 只认**实测确认**的 powerGear 映射（Models.kt:13：3=已上电【实测】；1=未上电配对观测）。
    // 2026-11-12 23:0x 修：原实现还会用 vehicleState 兜底猜（`0`→已上电 / `2`→未上电），
    // 真机出现 `gear=0 + vs=0` 时显示「已上电」——但那时车根本没上电，
    // 而 Models 里 `powerGear=0` 的语义本身是【不知道】。按「不知道的不胡说」，
    // 不认识的取值一律显示原始值，不再推测。
    val word = when (gear) {
        "3" -> "已上电"
        "1" -> "未上电"
        else -> null
    }
    val raw = listOfNotNull(gear, state).joinToString("/")
    return when {
        word != null && raw.isNotEmpty() -> "$word（原值 $raw）"
        word != null -> word
        raw.isNotEmpty() -> "未知（原值 $raw）"
        else -> "—"
    }
}

/**
 * 图标 + 标题 + 副文本（对齐 KernelSU `InfoCard` 的信息行形态）。
 *
 * KernelSU `HomeMiuix.kt:478-513` 的信息行 = `Icon(24dp)` + `title`(headline1 Medium)
 * + `content`(body2 灰，行距 24dp)。这正好就是官方 `BasicComponent` 的
 * **title / summary 两槽**语义 —— 值放 `summary`（标题下方），而不是 `endActions`（行内右对齐）。
 */
@Composable
private fun IconValueRow(icon: ImageVector, label: String, value: String) {
    BasicComponent(
        title = label,
        summary = value,
        startAction = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = MiuixTheme.colorScheme.onSurface,
            )
        },
    )
}

/**
 * 车况查询中标记：UI 据此切按钮文案与禁用态，避免在两处硬编码同一字符串。
 * 查询链路本身未改（仍是零下发的 getStatusNow 只读请求）。
 */
private const val DIAG_QUERYING = "正在查询…"

/**
 * 车况查询链路：**直查**（本进程有 Whitebox + remote prefs 凭据，架构 A 既成事实），
 * 直接发 getStatusNow 只读请求——**零下发**；宿主实时推送不可靠（当日实测），不经宿主。
 * 在 io 线程执行。
 */
private fun runVehicleStatusQuery() {
    SettingsState.diagMessage = DIAG_QUERYING
    SettingsState.diagFields = emptyMap()
    Thread({
        try {
            val cred = com.bydhooker.autostart.data.XposedServiceGate.readCredential()
            if (cred == null) {
                SettingsState.diagMessage = "凭据未就绪，请重新授权"
                return@Thread
            }
            // 2026-12-08（5.1.3，用户要求）：点一次「获取车况」= **换新号 + 连读到拿到新鲜帧为止**，
            // 期间按钮保持「获取中…」置灰（`querying` 判据见 VehicleStatusButton）。
            //
            // 旧实现是 `resetRtSession()` + `pollStatus(maxTries=3)`：而 pollStatus 在
            // `NoData`（云端受理、车机还没推上来）时**立即交回**，maxTries 只在 Failed 上生效
            // ⇒ 实际只读了一次，车机 3~10 s 的上传窗口完全没等，用户看到的是「暂无数据」
            // 或一份几十分钟前的旧快照。
            //
            // pollUntilValid 内部已 `resetRtSession()`（保证是新触发），此处不再重复调用。
            val outcome = com.bydhooker.autostart.crypto.WatchRequest.pollUntilValid(cred)
            val f = (outcome as? com.bydhooker.autostart.model.FetchOutcome.Frame)?.frame
            if (f == null) {
                // 2026-12-05：区分「云端暂无数据」与「真失败」—— 旧版一律说"网络或服务端失败"，
                // 而 12-03 之后 `code=29 暂无车况数据` 是常态（车机还没推上来），不是故障。
                val budgetSec =
                    com.bydhooker.autostart.bridge.BridgeContract.STATUS_QUERY_BUDGET_MS / 1000
                SettingsState.diagMessage = when (outcome) {
                    is com.bydhooker.autostart.model.FetchOutcome.NoData ->
                        "查询失败：${budgetSec} 秒内云端一直没有车况数据（车机未上报），稍后再试"
                    is com.bydhooker.autostart.model.FetchOutcome.Rejected ->
                        "云端拒绝了请求（code=${outcome.code}），稍后再试"
                    is com.bydhooker.autostart.model.FetchOutcome.Failed ->
                        "查询失败（${outcome.stage}）"
                    else -> "查询失败（网络或服务端）"
                }
            } else if (f.timeSec <= 0L) {
                // 超时最后一轮只拿到 `time=0` 的空壳（车机正在采数/上传的半成品）：
                // 任何字段都不可信，**照实说没拿到**，不要把这些值当车况展示。
                SettingsState.diagMessage = "查询失败：只拿到无时间戳的空帧，车机未上报数据，稍后再试"
            } else {
                // 能走到这里 ⇒ `f.timeSec > 0` 已由上一条分支保证（`time=0` 空壳不会展示）。
                // 背景（2026-11-12 23:0x 真机）：服务端可能返回 time=0，此时直接算 age 会显示成
                // 十几亿秒，把「数据未知」伪装成「数据极旧」—— 那种帧现在一律走上面的失败分支。
                val age = System.currentTimeMillis() / 1000 - f.timeSec
                SettingsState.diagFields = mapOf(
                    "ageSec" to age.toString(),
                    "lfd" to (f.leftFrontDoor?.toString() ?: ""),
                    "lockFL" to (f.doorLockFL?.toString() ?: ""),
                    "gear" to (f.powerGear?.toString() ?: ""),
                    "vs" to (f.vehicleState?.toString() ?: ""),
                )
                // 2026-12-08 用户口径「不强求新鲜帧，有效帧即可」：有服务端时间戳就算获取成功。
                // 帧龄由卡片「数据年龄」那一行如实展示（多旧一眼能看到），不再拿它否决本次结果。
                SettingsState.diagMessage = "查询成功"
                // 车型/车牌补全：凭据早于 getVehicleInfo 功能时为空 → 顺手补齐并落盘
                if (SettingsState.credAutoType.isEmpty()) {
                    try {
                        val vi = com.bydhooker.autostart.crypto.WatchQrAuth.getVehicleInfo(
                            encryToken = cred.encryToken,
                            signToken = cred.signToken,
                            wi = cred.watchImei,
                            identifier = cred.identifier,
                            identifierType = cred.identifierType,
                            vin = cred.vin,
                            vehicleBrand = cred.vehicleBrand,
                            appChannel = cred.appChannel,
                        )
                        if (vi != null) {
                            val at = com.bydhooker.autostart.crypto.WatchQrAuth.deepFind(vi, "autoType")
                            val ap = com.bydhooker.autostart.crypto.WatchQrAuth.deepFind(vi, "autoPlate")
                            val tv = com.bydhooker.autostart.crypto.WatchQrAuth.deepFind(vi, "tboxVersion")
                            com.bydhooker.autostart.core.EventLog.info(
                                "AUTH", "vehicleInfo 解析：autoType=" + (at ?: "null")
                                    + " autoPlate=" + (ap?.let { "***" } ?: "null")
                                    + " tbox=" + (tv ?: "null"))
                            val extras = buildMap {
                                at?.let { put(com.bydhooker.autostart.bridge.BridgeContract.KEY_CRED_AUTO_TYPE, it) }
                                ap?.let { put(com.bydhooker.autostart.bridge.BridgeContract.KEY_CRED_AUTO_PLATE, it) }
                                tv?.let { put(com.bydhooker.autostart.bridge.BridgeContract.KEY_CRED_TBOX_VERSION, it) }
                            }
                            if (extras.isNotEmpty()) {
                                com.bydhooker.autostart.data.XposedServiceGate.persistCredentials(extras)
                                SettingsState.credAutoType = at ?: ""
                                SettingsState.credAutoPlate = ap ?: ""
                            }
                        } else {
                            com.bydhooker.autostart.core.EventLog.warn(
                                "AUTH", "vehicleInfo 无响应（send 失败或 respondData 缺失）")
                        }
                    } catch (t: Throwable) {
                        com.bydhooker.autostart.core.EventLog.warn(
                            "AUTH", "vehicleInfo 异常：" + t.javaClass.simpleName)
                    }
                }
            }
        } catch (t: Throwable) {
            SettingsState.diagMessage = "查询失败：" + t.javaClass.simpleName
        }
    }, "BYDHK-Diag").apply { isDaemon = true; start() }
}
