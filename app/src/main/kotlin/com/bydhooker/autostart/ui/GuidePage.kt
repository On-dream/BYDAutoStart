package com.bydhooker.autostart.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import com.bydhooker.autostart.ui.official.OfficialAboutPage

/**
 * 「了解本APP」页 —— **2026-11-21 按官方 example 的 AboutPage 重构**。
 *
 * 页面外壳（动态流体背景、logo 固定 + 内容上盖、滚动折叠、玻璃顶栏、玻璃返回按钮）
 * 全部来自 `ui/official/AboutPage.kt`（官方 example 的移植），本文件只提供内容：
 * logo 文案与版本号、链接卡、说明各节。
 *
 * 【文案维护】直接维护在本文件的 8 个 `listOf`（每行 = 一段）；原
 * `docs/guide-copy.txt` / `scripts/check-guide-copy.py` 已不存在，勿再对照。
 *
 * 文案口径全部来自本项目**已实测**的事实，不写没有依据的承诺：
 *  · 两种模式的定义 = `18` §2.1；
 *  · 「上电是瞬态」= 01:26 `powerGear=3` → 02:03 已回 `1` 的实测记录；
 *  · 「通道没有下电指令」= watch 通道 12 个 commandType 全表实证；
 *    「可以去官方 App 下电」= 2026-11-21 用户提供的事实（官方 App 有自己的下电途径）；
 *  · 「不常驻后台」= 硬约束（零额外常驻 App）；
 *  · BLE 相关只简略带过，细节统一指向 BLE 页的「使用须知」（`docs/ble-guide-copy.txt`）。
 *
 * 【2026-11-29 用户手改后的结构】
 * 删掉了原「BLE 接近解锁」独立小节与「上电是瞬态」小节，全页由 10 节收成 8 节；
 * 正文以本文件的 `listOf` 为准，本文件的注释不再重复记录各节口径来源。
 */
@Composable
fun GuidePage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val uriHandler = LocalUriHandler.current
    // 本模块版本（AppInfoCard 同款 packageManager 取法；对自身包名不抛异常）。
    val versionText = remember {
        try {
            @Suppress("DEPRECATION")
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            "v${pi.versionName} (${pi.versionCode})"
        } catch (_: Throwable) {
            ""
        }
    }

    OfficialAboutPage(
        appName = "BYD 自动上电",
        versionText = versionText,
        onBack = onBack,
    ) {
        // ---- 链接卡（一张卡两行，用户指定）----
        item(key = "links") {
            BhCard {
                ArrowPreference(
                    title = "View Source",
                    endActions = {
                        Text(
                            text = "GitHub",
                            fontSize = MiuixTheme.textStyles.body2.fontSize,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    },
                    onClick = { uriHandler.openUri(REPO_URL) },
                )
                ArrowPreference(
                    title = "License",
                    endActions = {
                        Text(
                            text = "GPL-3.0",
                            fontSize = MiuixTheme.textStyles.body2.fontSize,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    },
                    onClick = { uriHandler.openUri(LICENSE_URL) },
                )
            }
            Spacer(Modifier.height(4.dp))
        }
        // ---- 说明各节（原样保留）----
        item { GuideSection("这个 App 做什么", Intro) }
        item { GuideSection("使用前提", Prereq) }
        item { GuideSection("首次使用", FirstRun) }
        item { GuideSection("四种触发方式", Triggers) }
        item { GuideSection("两种上电模式", Modes) }
        item { GuideSection("看日志", Logs) }
        item { GuideSection("常见问题", Faq) }
        item { GuideSection("隐私", Privacy) }
    }
}

/** 一个小节：区块标签 + 一张卡片正文。 */
@Composable
private fun GuideSection(title: String, lines: List<String>) {
    BhSubTitle(title)
    BhCard {
        Column(Modifier.padding(16.dp)) {
            lines.forEachIndexed { i, line ->
                if (i > 0) Spacer(Modifier.height(10.dp))
                BhText(
                    line,
                    slot = BhTextStyle.Body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth(),
                    lineHeightSp = 22,
                )
            }
        }
    }
    Spacer(Modifier.height(4.dp))
}

/*
 * ---------------------------------------------------------------------------
 * 正文（逐节）。用 `List<String>` 而不是一整段 `\n`：
 * 空行在 Compose 里靠 `\n\n` 撑，行距不可控；分段列表能给每段统一 10dp 间隔。
 * ---------------------------------------------------------------------------
 */

/** 项目仓库（2026-11-21 用户指定，「了解本APP」View Source 行跳转目标）。 */
private const val REPO_URL = "https://github.com/On-dream/BYDAutoStart"

/** GPL-3.0 协议官方页面（License 行跳转目标；仓库根的 LICENSE 是同一份文本）。 */
private const val LICENSE_URL = "https://www.gnu.org/licenses/gpl-3.0.html"

private val Intro = listOf(
    "车辆解锁之后，按你选的上电方式（开门上电 / 解锁上电）替你下发一次「启动」指令，让车提前上电。",
    "触发方式有四种：在官方 App 里解锁、用手机 NFC 刷卡解锁、连按三下电源键、走近车辆（BLE）。" +
        "不依赖任何常驻后台程序。",
)

private val Prereq = listOf(
    "1. 手机已 root（KernelSU 或 Magisk），并安装、启用了 LSPosed。",
    "2. 在 LSPosed 里启用本模块，并勾选你要用的那条链对应的作用域：",
    "   · 比亚迪官方 App（com.byd.aeri.caranywhere）：App 内解锁与快速授权（不用可取消勾选）；",
    "   · 小米智能卡（com.miui.tsmclient）：NFC 刷卡；",
    "   · 系统框架（system）：电源键三击；",
    "   · 蓝牙（com.xiaomi.bluetooth）：BLE 接近解锁；",
    "   · 系统界面（com.android.systemui）：状态提示（超级岛），与上电无关。",
    "3. 手机装有比亚迪官方 App（用于扫码授权；不 Hook 官方 App 时 NFC / 三击 / BLE 照常工作，仅 App 内解锁不可用）。",
)

private val FirstRun = listOf(
    "1. 激活模块并重启手机（系统框架、蓝牙等进程里的 Hook 只在开机时加载）。",
    "2. 回到本模块，点首页顶部的授权卡 → 用官方 App 扫码并确认。授权凭据只保存在本机。",
    "3. 再次回到模块—— 它会把自己需要的运行文件发布到系统目录。",
    "4. 按需打开各条链的开关并选好上电方式：APP 解锁在首页「APP解锁自动上电」；NFC 在首页配好开关/模式，并在「设置」页选一张触发卡；三击先在「设置」页打开「三击电源键解锁」，再到首页「三击电源键解锁自动上电」里选上电方式。",
    "5. 用 BLE 的到「BLE」页，按页内「使用须知」完成选车（「选择车辆BLE」）、打开开关并配置上电方式。",
)

private val Triggers = listOf(
    "APP 解锁自动上电：在官方 App 里解锁后触发。",
    "NFC 解锁自动上电：用手机 NFC 刷卡解锁后触发，开关和模式同样在首页，" +
        "触发卡在「设置」页里选。",
    "电源键三击（设置页）：连按三下电源键触发解锁，解锁开关在「设置」页；" +
        "上电开关与方式已与 APP 方案剥离，在首页「三击电源键解锁自动上电」卡单独设置" +
        "（设置页开关打开时这张卡才显示）。",
    "BLE 接近解锁（BLE 页）：靠近车辆自动解锁；阈值、自动上电、离车落锁与注意事项见 BLE 页的「使用须知」。",
    "四条链的开关和上电方式各自独立，可以单独用，也可以同时用；同时开时，谁先成立就算谁触发。",
)

private val Modes = listOf(
    "开门上电：解锁后有一段等待窗口（默认 60 秒），窗口内检测到主驾门被拉开才启动。",
    "解锁上电：解锁受理后立即下发上电（不等开门），响应更快。",
    "APP 解锁、NFC 刷卡、三击各有一张同款卡片（BLE 在 BLE 页），可以选不一样的模式。" +
        "「等待窗口」默认 60 秒、「轮询间隔」在「设置」页里调，只影响开门上电。",
)

private val Logs = listOf(
    "「日志」页按时间倒序显示本 App 自己记录的事件：授权、加密组件、网络请求等。",
    "想看完整判定链路（何时解锁、条件是否成立、有没有下发、车况复核结果），点「导出」：" +
        "它会把六段日志合并成一个文件 —— 官方 App、本 App、小米智能卡、系统侧（三击与执行）、" +
        "超级岛链路、蓝牙扩展侧（BLE 逐帧判定与下发），存到哪个位置由你自己选。",
    "升级模块后，系统侧那段日志要等下次重启才会更新，属正常现象。",
    "WARN 为琥珀色、ERROR 为红色，其余为普通色；颜色只表示日志级别，不代表业务成败。",
)

private val Faq = listOf(
    "不会自动上电？依次检查：模块是否启用 → 作用域是否勾了该链对应的项 → " +
        "授权是否还有效 → 对应链路的开关是否打开（APP / NFC / 三击在首页对应卡片，BLE 在 BLE 页）。",
    "首页没有「NFC 解锁自动上电」那张卡？说明小米智能卡那边还没被注入。" +
        "结束一次「小米智能卡」再打开本 App，通常就会回来。",
    "BLE 页的开关是灰的、点不动？按卡片下方那行提示对号入座：" +
        "没在 LSPosed 里勾「蓝牙」作用域并重启、还没扫码授权、还没选择车辆 BLE、或蓝牙服务未就绪。",
    "BLE 不解锁？先看阈值 —— 数值越负越容易触发；再确认车机在广播（车机休眠后可能不发）、" +
        "手机蓝牙是开着的。BLE 页的「扫描参数」能看到系统此刻真实的扫描窗口与周期。",
    "升级模块后没反应？重启手机 —— 模块在系统进程里的那部分只在开机时加载。",
    "会额外耗电吗？前三条链不会：模块不常驻后台，也没有额外的定时唤醒，只有触发那一下会短暂联网。" +
        "BLE 是例外：它借用系统扫描，靠近时也会建立车辆连接，开启「优化解锁体验」「夜间可用」后" +
        "功耗还会上升，详见 BLE 页「使用须知」。",
    "换了手机 / 重装系统怎么办？重新走一次扫码授权即可，凭据不跟随账号漫游。",
)

private val Privacy = listOf(
    "授权凭据、车型、车牌以及 BLE 所需的钥匙材料都只保存在本机。APP 解锁、NFC、三击和 BLE 上电请求" +
        "会发往比亚迪自己的云端接口；BLE 本地解锁与落锁由手机蓝牙直接发给车机；均不经过任何第三方服务器。",
    "BLE 会把你车机的蓝牙名称、地址和本地直连用的钥匙材料记在本机，仅用于识别你的车与本地解锁/落锁，" +
        "不会提供给第三方。",
    "事件日志也只写在本机，用于自己排查问题；导出时由你决定发给谁。",
)
