package com.bydhooker.autostart.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.bydhooker.autostart.data.UpdateChecker
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 打开模块检测到新版本的提醒弹窗（**6.4.7 新增**，`docs/148`）。
 *
 * 用户需求（2026-12-26）：
 *  - 打开模块后检测到有更新 → 弹出 dialog 提示更新，并写明**可前往设置页更新**；
 *  - 两个按钮：**左「更新」（蓝色，role=Primary）** —— 行为与设置页「追踪更新」卡一致
 *    （弹系统「打开方式」选择器让用户自选下载器）；**右「忽略」** —— 只关闭弹窗；
 *  - **每个新的 release 版本只弹窗一次**（由 `UpdateChecker.maybePrompt` 用
 *    `promptedVersion` 记录控制，弹窗一旦弹出即算已提醒）。
 *
 * 形态沿用 `BhGlassDialog`（miuix 原生 `GlassDialog`，与 `ConfirmDialog` 同款外壳）：
 * **必须常驻组合树**（在 `SettingsActivity.Root` 的 Scaffold 内、其它弹窗旁），用 `show` 控制显隐。
 * 返回键 / 点外部 / 「忽略」都关闭弹窗，不额外跳转；蓝字提醒仍留在设置页「追踪更新」行。
 */
@Composable
fun UpdateAvailableDialog() {
    val ctx = LocalContext.current
    val ver = SettingsState.updateVersion
    BhGlassDialog(
        show = SettingsState.showUpdateDialog && ver.isNotEmpty(),
        title = "有新版本 v$ver",
        summary = "检测到 GitHub 发布新版本，可前往设置页「追踪更新」更新，或直接点「更新」选择下载方式。",
        onDismiss = { SettingsState.showUpdateDialog = false },
        backdrop = LocalBhBackdrop.current,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 左：更新（蓝色 Primary）—— 与「追踪更新」卡片点击同款：系统选择器自选下载器。
            GlassDialogButton(
                onClick = {
                    // 先关窗再动作（与 ConfirmDialog 同序，避免退场动画被阻塞）。
                    SettingsState.showUpdateDialog = false
                    val url = SettingsState.updateApkUrl.ifEmpty {
                        SettingsState.updatePageUrl.ifEmpty { UpdateChecker.RELEASES_PAGE }
                    }
                    val m = AppLinks.openUrlChooser(ctx, url)
                    if (m.isNotEmpty()) Toast.makeText(ctx, m, Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f),
                role = GlassDialogButtonRole.Primary,
            ) {
                Text("更新", style = MiuixTheme.textStyles.button)
            }
            // 右：忽略 —— 仅关闭弹窗（本版本已记为提醒过，下次进入不再弹）。
            GlassDialogButton(
                onClick = { SettingsState.showUpdateDialog = false },
                modifier = Modifier.weight(1f),
            ) {
                Text("忽略", style = MiuixTheme.textStyles.button)
            }
        }
    }
}
