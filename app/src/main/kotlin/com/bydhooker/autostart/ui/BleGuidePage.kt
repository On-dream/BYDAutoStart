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
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.theme.MiuixTheme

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
 * 【文案的**源文件**是 `docs/ble-guide-copy.txt`（2026-11-27 用户手动改写）】
 * 四个 `listOf` 由那份 txt 回填生成（每行 = 一段，`##` 分节）。要改文案请改 txt 再回填，
 * 直接在这里改也可以，但下次回填会被覆盖 —— 记住这一条就不会丢改动。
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
                            imageVector = MiuixIcons.Back,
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
            // 2026-11-27 用户定稿：**只留四节**。原来的「阈值怎么调 / 息屏与夜间 / 重新学习」
            // 不是删信息，而是按读者的问法重排：阈值与判定口径→§1（怎么工作），
            // 息屏/夜间/口袋/优化→§3（开关的作用），重新学习→§2（第一次使用）末尾。
            item { BleGuideSection("它怎么工作", How) }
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

// ---------------- 它怎么工作 ----------------

private val How = listOf(
    "手机系统本来就在扫 BLE 广播，本功能借它顺带看有没有你的车 —— 不新开扫描、不额外起后台进程。",
    "判定粒度二选一：单帧 = 一帧达标就下发；双帧 = 连续两帧都达标才下发。单帧最快（且不查车况，省掉 0.2~2.5 秒的网络往返）；双帧多等一帧，但不容易被一帧抖动骗到。",
    "阈值是负数，数值越负越容易触发解锁。解锁是「云端受理 → 车端执行」。",
    "如果同时开了「BLE解锁自动上电」，解锁成功后会接着走原有的开门上电 / 解锁上电流程。",
)

// ---------------- 第一次使用 ----------------

private val FirstRun = listOf(
    "1. 在 LSPosed 里给本模块勾选「蓝牙」（com.xiaomi.bluetooth），然后重启手机。没勾这一项时，BLE 页的开关会显示为不可用。",
    "2. 在首页完成一次扫码授权。BLE 的下发在蓝牙进程里执行，需要它自己那份凭据。",
    "3. 坐到车里或紧贴车边，打开 BLE 页点「选择车机BLE蓝牙」—— 它会按信号强弱扫 8 秒，把附近属于比亚迪的车列出来（同场可能有邻居的同款车，看地址尾号区分）。",
    "4. 用「获取当前信号强度」量一下你常站位置的强度，再据此调「解锁阈值」；「获取口袋信号强度」会先倒数 3 秒（留出把手机放回口袋的时间）再采样。两者都只显示数值，不会自动改你的阈值。",
    "5. 打开总开关。建议先把「BLE解锁自动上电」留关，只验证「能解锁」这一步，确认可靠之后再开自动上电。",
    "6. 换车 / 换车机模块 / 长时间绑不上时：回 BLE 页重新点「选择车机BLE蓝牙」选新的那台即可，旧绑定会被覆盖。列表里根本没有你的车，先确认车在附近、蓝牙已开、权限已给，且车机处于广播状态。",
)

// ---------------- 开关的作用 ----------------

private val Switches = listOf(
    "BLE解锁 —— 总开关。关掉后不判定、不解锁（系统扫描本身不受影响，所以也不会省电）。",
    "单帧 / 双帧解锁 —— 判定粒度，与屏幕亮灭无关。单帧一帧达标即下发；双帧要连续两帧都达标。",
    "优化解锁体验 —— 把扫描参数锁在窗口 66 ms / 周期 660 ms，可提升发现BLE并解锁的速度。代价是可能多耗电。",
    "解锁阈值 —— 数值越负越容易触发（站在更远处就能解锁）。",
    "BLE解锁自动上电 —— 解锁成功后按下面二选一继续：开门上电 = 解锁后 60 秒内打开主驾门才上电；解锁上电 = 解锁后立刻上电。关闭则只解锁。",
    "息屏BLE解锁 —— 息屏状态也参与判定。关着时只有亮屏才可能解锁。它不改变扫描频率，关掉不会省电。",
    "夜间可用 —— 22:00~6:00 息屏时保持扫描。系统默认这段时间会停掉第三方扫描，打开后整夜都在扫，夜间功耗明显增加。",
    "口袋模式 —— 息屏时视为在口袋，改用下面那套更宽松的阈值。",
    "口袋模式解锁阈值 —— 只在「口袋模式」开着且息屏时生效。",
    "页底的「扫描参数」卡片 —— 读系统此刻真实生效的窗口 / 周期 / 占空比。想看「优化」到底有没有生效、或系统当前是什么值，点「重新读取」即可。想确认每次判定用了多少信号强度、阈值多少、到底有没有下发，去「日志」页导出，最后一段「蓝牙扩展侧」会逐条写着。",
)

// ---------------- 风险告知 ----------------

private val Risks = listOf(
    "① 信号强度不是距离证明。用功放 + 定向天线可以把广播「放大」，让手机误以为车就在旁边。这是所有纯 RSSI 方案的共同缺陷（真车钥匙用 UWB / 信道探测来防这个）。也就是说：本功能降低了便利门槛，也降低了安全门槛。",
    "② 误触发。走到车边、经过车位都可能解锁。",
    "③ 行驶中可能重复解锁。判定状态只存在内存里：蓝牙进程被系统回收、重启手机、模块重新注入都会清空，车内下一帧可能再解锁一次，并可能连带触发上电。",
    "④ 同款车与换车机。身份判定靠车的蓝牙地址：邻居的同款车地址不同就不会误触发，但你更换车机蓝牙模块、刷写车机后地址可能变，需要重新学习。",
    "⑤ 崩溃半径。代码跑在系统蓝牙进程里，实现上做了全面兜底；万一蓝牙出现异常，先在 LSPosed 里关掉本模块的「蓝牙」作用域再重启即可恢复。",
    "⑥ 这是实验性功能。判定完全依赖广播信号强度，手机壳、握持方式、停车环境都会影响表现，请把它当「辅助手段」而不是「唯一手段」。",
)
