package com.bydhooker.autostart.ui

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.data.TsmclientWaker
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassPopupAnchor
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Power
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 「系统操作」菜单（2026-12-20，用户要求）。
 *
 * **为什么放在设置页右上角**：BLE 页原来的「蓝牙进程 / 一键重启蓝牙进程」卡片撤掉，
 * 系统级维护动作（杀官方 App / 重启系统界面 / 重启小米智能卡 / 重启蓝牙）统一收进
 * 设置页顶栏右上角的电源按钮 —— 交互与观感照抄 KernelSU 管理器：
 * `GlassIconButton`（28dp 图标，`glassPopupAnchor` 锚定）→ 点开 `GlassIconDropdownMenu`
 * 玻璃下拉（`GlassPopupItem` 文字项，选中后自动收起、点外部/返回关闭）。
 */

/** 顶栏右上角按钮的图标（miuix-icons-symbol 的 `Power`，lazy 物化一次并缓存）。 */
private val icPower by lazy { MiuixIcons.Symbol.Power.toImageVector() }

/**
 * 菜单里的四项系统操作。[label] 即菜单文字（用户指定文案）。
 */
internal enum class SystemOp(val label: String) {
    KillBydApp("杀死比亚迪APP"),
    RestartSystemUi("重启系统界面"),
    RestartTsm("重启小米智能卡"),
    RestartBluetooth("重启蓝牙"),
    ;

    /**
     * 执行本操作的 root 命令（走 `RootShell.execOk`，兼容 `su -M -c` / `su -c` 自动探测）。
     *
     *  · 杀死比亚迪APP：`am force-stop ${BridgeContract.HOST_PACKAGE}` —— 整包强停（含 `:pushservice`），
     *    与 docs 里强停宿主的既有口径一致（宿主被强停后需手动再打开 App 才恢复注入）；
     *  · 重启系统界面：`killall com.android.systemui` —— docs/37 真机实证：pid 变更、SystemUI 钩子重注入；
     *  · 重启小米智能卡：与 [TsmclientWaker] 同一口径（`am force-stop` 后 PingReceiver 广播拉起）——
     *    tsmclient 开机不自启，只杀不拉回不来；
     *  · 重启蓝牙：`killall com.xiaomi.bluetooth` —— 原 BLE 页按钮的命令，系统自拉起常驻进程。
     */
    fun command(): String = when (this) {
        KillBydApp -> "am force-stop ${BridgeContract.HOST_PACKAGE}"
        RestartSystemUi -> "killall com.android.systemui"
        RestartTsm -> TsmclientWaker.restartCommand()
        RestartBluetooth -> "killall com.xiaomi.bluetooth"
    }

    /** 命令成功后的收尾等待（等新进程起来/注入完成后再刷页面状态）。 */
    val settleMs: Long
        get() = when (this) {
            RestartBluetooth -> 1200L
            RestartTsm -> 1500L
            else -> 0L
        }
}

/**
 * 设置页顶栏右上角按钮：`GlassIconButton` + `glassPopupAnchor`（官方 example
 * `MainPageTopBarActions` 同款；按钮外观跟随顶栏的 `GlassHeaderContext`）。
 */
@Composable
internal fun SystemOpsButton(anchor: GlassPopupAnchor, onClick: () -> Unit) {
    GlassIconButton(
        onClick = onClick,
        modifier = Modifier.glassPopupAnchor(
            anchor = anchor,
            cornerRadius = GlassTopAppBarDefaults.ButtonSize / 2,
            floating = true,
        ),
    ) {
        Icon(
            imageVector = icPower,
            contentDescription = "系统操作",
            modifier = Modifier.size(28.dp).glassPopupAnchorContent(anchor),
            tint = MiuixTheme.colorScheme.onSurface,
        )
    }
}

/**
 * 「系统操作」玻璃下拉菜单（KernelSU `RebootListPopupMiuix` + 官方 `GlassIconDropdownMenu`）。
 *
 * 用官方封装而不用手搭 `GlassTransformPopup`：展开/收回的锚点变形、遮罩、点外部与返回关闭
 * 都由 miuix 管；`entries.size == 1` ⇒ `collapseOnSelection` 默认 true，点任一操作后自动收起。
 * 必须在锚点同一层的根 `BoxScope` 里、放在 Scaffold 之后（晚绘制在上层，不被顶栏/底栏裁剪）。
 */
@Composable
internal fun BoxScope.SystemOpsMenu(
    show: Boolean,
    onDismissRequest: () -> Unit,
    anchor: GlassPopupAnchor,
    backdrop: Backdrop?,
    onOp: (SystemOp) -> Unit,
) {
    val entries = listOf(
        DropdownEntry(
            items = SystemOp.entries.map { op ->
                DropdownItem(text = op.label, onClick = { onOp(op) })
            },
        ),
    )
    GlassIconDropdownMenu(
        show = show,
        onDismissRequest = onDismissRequest,
        anchor = anchor,
        anchorContent = {
            Icon(
                imageVector = icPower,
                contentDescription = null,
                modifier = Modifier.size(28.dp),
                tint = MiuixTheme.colorScheme.onSurface,
            )
        },
        entries = entries,
        backdrop = backdrop,
    )
}
