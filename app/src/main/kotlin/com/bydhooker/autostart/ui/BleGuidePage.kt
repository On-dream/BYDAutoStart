package com.bydhooker.autostart.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** miuix rc06：旧 `icon.extended.Back` 已删 → `MiuixIcons.Symbol.Back` 物化为 ImageVector（lazy 缓存）。 */
private val icBack by lazy { MiuixIcons.Symbol.Back.toImageVector() }

/**
 * BLE 解锁「使用须知」二级页（`docs/46` §8，`D46-13` 用户拍板新增二级页）。
 *
 * 【2026-11-25 用户要求改版：**不要背景 / 图标 / 文字缩放，简单文字页即可**】
 * 原来复用了官方 About 外壳（`ui/official/AboutPage.kt`：动态流体背景 + 大 logo +
 * 滚动折叠放大标题 + 玻璃顶栏）。对一份纯说明文字来说这些都是干扰，故改为：
 * · 普通 `Scaffold` + 标准 `TopAppBar`（只有返回按钮 + 标题，不折叠、不缩放）；
 * · 正文就是一张张卡片，段落逐条列，字阶与「了解本APP」保持一致。
 *
 * 【文案口径：只写已实测的事实】
 * · RSSI 与距离的对应来自实车采集（贴车 -44~-52 / 2~3 m -60~-70 / 5 m 外 -75~-83）；
 * · 车广播间隔 0.5~1.6 s 不稳，是"发现延迟"的主因（不是手机扫描档位）；
 * · 中继放大是**已知且接受**的风险 —— 不能承诺"信号强就一定是本人"；
 * · 蓝牙扩展进程崩了会连带蓝牙不可用（所以本功能全程兜异常）。
 *
 * 【2026-11-27 改版：四节固定为「1 它怎么工作 / 2 第一次使用 / 3 开关的作用 / 4 风险告知」】
 * 原来的「阈值怎么调 / 息屏与夜间 / 重新学习」三节不是删内容，而是按读者的问题重排：
 * 阈值与判定口径并进 §1，每个开关的作用与代价并进 §3，重新学习并入 §2 末尾。
 *
 * 【文案维护】源以本文件的四个 `listOf` 为准，`docs/ble-guide-copy.txt` 同步更新（仅作文案对照）。
 * 原注释提到的 `.workbuddy/backfill-guide.py` / `.workbuddy/check-guide.py` 脚本已不存在，勿再依赖。
 */
@Composable
fun BleGuidePage(onBack: () -> Unit) {
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = pageBackgroundColor(),
        topBar = {
            // SmallTopAppBar = 固定小标题，**不随滚动缩放**（用户明确不要文字缩放）
            SmallTopAppBar(
                title = "使用须知",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = icBack,
                            contentDescription = "返回",
                            modifier = Modifier.size(24.dp),
                            tint = MiuixTheme.colorScheme.onSurface,
                        )
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(top = 4.dp, bottom = 32.dp),
        ) {
            // 2026-11-27 用户定稿：**只留四节**；2026-12-20（docs/129）面向普通用户改版：
            // 只讲「怎么用 / 有什么功能 / 风险」，不写底层原理；BLE 页完整保留详细说明。
            item { BleGuideSection("它能做什么", How) }
            item { BleGuideSection("第一次使用", FirstRun) }
            item { BleGuideSection("开关的作用", Switches) }
            item { BleGuideSection("风险告知", Risks) }
        }
    }
}

/** 一个小节：区块标签 + 一张卡片正文（与 `GuidePage.GuideSection` 同构，独立保留）。 */
@Composable
private fun BleGuideSection(title: String, lines: List<String>) {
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

// ---------------- 它能做什么 ----------------

private val How = listOf(
    "靠近车辆自动解锁；打开「离车自动落锁」后，离开车辆自动上锁。",
    "靠近解锁与离车落锁不依赖网络；「BLE解锁自动上电」需要联网。",
    "如果同时开了「BLE解锁自动上电」，解锁后会按 BLE 页选的方式继续：开门上电 = 解锁后窗口内打开主驾门才上电；解锁上电 = 解锁后立即上电；关闭则只解锁。",
    "打开「落锁下电关窗」后，离车落锁时会顺带下电并关窗。",
    "落锁过程会在超级岛上显示「正在落锁 / 正在落锁下电」，结果会显示「锁车成功 / 锁车下电成功」，并在通知栏留一条记录（成功静音；失败会响并写明是锁车失败、下电失败还是两者都失败）。没开「落锁下电关窗」时，车辆仍上电就不锁车，改留一条「未落锁」通知。",
)

// ---------------- 第一次使用 ----------------

private val FirstRun = listOf(
    "1. 在 LSPosed 里给本模块勾选「蓝牙」（com.xiaomi.bluetooth），然后重启手机。没勾这一项时，BLE 页的开关会显示为不可用。",
    "2. 在首页完成一次扫码授权。",
    "3. 坐到车里或紧贴车边，打开 BLE 页点「选择车辆BLE」—— 它会按信号强弱扫 8 秒，把附近属于比亚迪的车列出来（同场可能有邻居的同款车，看地址尾号区分）。",
    "4. 用「获取当前信号强度」量一下你常站位置的强度，再据此调「解锁阈值」；「获取口袋信号强度」会先倒数 3 秒（留出把手机放回口袋的时间）再采样。两者都只显示数值，不会自动改你的阈值。",
    "5. 打开「BLE解锁」开关。建议先关闭「BLE解锁自动上电」，确认能正常解锁后再打开自动上电。",
    "6. 点「选择车机蓝牙」，选你车机的媒体蓝牙（通常显示车辆型号；没配对过先在手机系统蓝牙里配好）。选了后，手机连着车机蓝牙时会被当作车还通着电：开着「解锁校验车况」不会解锁，开着「落锁下电关窗」会等断开后再落锁。不选也能用。",
    "7. 换车 / 换车机模块 / 长时间绑不上时：回 BLE 页重新点「选择车辆BLE」选新的那台即可，旧绑定会被覆盖。列表里根本没有你的车，先确认车在附近、蓝牙已开、权限已给，且车机处于广播状态。",
    "8. 想试「离车自动落锁」：熄火、下车、关门，走开 10~15 米后停住别回来。正常会在十几秒内看到超级岛上的「正在落锁」（开着「落锁下电关窗」时是「正在落锁下电」），随后一条「已锁车」通知。人站在车边不动也可能被判定成离开 —— 见「风险告知」。",
)

// ---------------- 开关的作用 ----------------

private val Switches = listOf(
    "BLE解锁 —— 总开关。关掉后靠近不会解锁、离开也不会落锁。",
    "选择车辆BLE —— 绑定你要解锁的那台车。换车或换车机后重新选即可，旧绑定会被覆盖。",
    "优化解锁体验 —— 提升发现车辆并解锁的速度，代价是可能更耗电。",
    "解锁校验车况 —— 打开后只有车辆处于下电状态才会解锁：车已上电时靠近不解锁，也不会反复重试；查不到车况时仍会放行（进不了车比多锁一次更麻烦）。",
    "解锁阈值 —— 数值越负越容易触发（站在更远处就能解锁）。",
    "选择车机蓝牙 —— 选你车机的媒体蓝牙（通常显示车辆型号；先打开「BLE解锁」才能选）。选了后，手机连着车机蓝牙时算车还通着电：开着「解锁校验车况」不会解锁，开着「落锁下电关窗」会等断开后再落锁。不选也能用。",
    "BLE解锁自动上电 —— 解锁成功后按下面二选一继续：开门上电 = 解锁后窗口内打开主驾门才上电；解锁上电 = 解锁后立即上电。关闭则只解锁。",
    "离车自动落锁 —— 离开车辆后自动上锁。只锁 BLE 解锁过的车；一次行程只下发一次，下发失败不重试。",
    "落锁下电关窗 —— 锁车时顺带下电并关窗。开着它时，系统判定你已离开会更谨慎，因为误判的代价是人在车里被锁又被下电。",
    "自定义落锁阈值 —— 判定你已离开车辆的信号门槛，默认比解锁阈值低 10 dB。离解锁阈值太近时，人在车边转身掏兜就可能被误判为离开而落锁，建议两者相差 5 dB 以上。",
    "夜间可用 —— 关闭时 22:00~6:00 BLE 不工作；开启后整夜保持可用，夜间耗电会增加。",
    "口袋模式 —— 息屏时按「在口袋里」处理，改用更宽松的解锁阈值。",
    "口袋模式解锁阈值 —— 只在「口袋模式」开启且息屏时生效。",
    "「扫描参数」卡片 —— 只读查看系统当前的扫描参数；想看更详细的判定过程，到「日志」页导出，最后一段是 BLE 扩展侧。",
)

// ---------------- 风险告知 ----------------

private val Risks = listOf(
    "① 信号强不等于离得近：别人用信号放大设备可能让手机误以为车就在旁边，从而降低安全性。",
    "② 误触发：走到车边、经过车位都可能解锁。",
    "③ 行驶中可能重复解锁：蓝牙异常或模块重启后，车内可能再次触发解锁，并连带触发上电。",
    "④ 同款车的邻居不会误触发；但更换车机蓝牙模块或刷写车机后可能认不出你的车，重新在「选择车辆BLE」里选一次即可。",
    "⑤ 万一蓝牙出现异常，先在 LSPosed 里关掉本模块的「蓝牙」作用域并重启即可恢复。",
    "⑥ 落锁可能发生在人还在车里：判断「人已离开」靠的是信号变弱或断开，手机塞在座椅下、被身体挡住、隔一堵墙都可能被误判，车辆会被锁上；如果同时开了「落锁下电关窗」，车还会下电，人在车里会既拉不开门也打不着火。缓解办法：把「自定义落锁阈值」设得比解锁阈值低 5 dB 以上，别把手机长时间塞在座椅下。",
    "⑦ 落锁后 30 秒内走回车边不会自动解锁（防止车「锁一下、解一下」地抖），等 30 秒后再靠近即可。",
    "⑧ 这是辅助功能：手机壳、握持方式、停车环境都会影响效果，建议当辅助手段，别当唯一手段。",
)
