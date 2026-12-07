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
 *
 * 【2026-12-01 一并刷新了 txt】当时 txt 还停在 4.7 之前（写着「单帧 / 双帧二选一」和早已
 * 删除的「息屏BLE解锁」），而 `.kt` 里的文案早已改过一轮 —— 两边不一致，谁改都会被另一边的
 * 旧内容盖回去。这次按 `.kt` 为准把 txt 重刷成同一份内容，**以后改任何一边都要同步另一边**。
 * 本次补的内容：离车自动落锁 / 落锁下电 / 自定义落锁阈值三个开关、落锁的岛与通知、
 * 以及两条落锁相关的风险（人还在车里被判离车、锁后 30 秒内回来不解锁）。
 *
 * 【回填现在是脚本化的】`.workbuddy/backfill-guide.py` 按 txt 重写下面四个 `listOf`，
 * `.workbuddy/check-guide.py` 逐字比对两边。**改文案请只改 txt，然后跑回填脚本**，
 * 别再手抄 —— 手抄正是上次两边漂移的原因。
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
    "判定是单帧的：一帧信号达标就下发，不等第二帧。代价是偶尔会被一帧信号抖动骗到 —— 等第二帧通常要多花 5~10 秒，收益不抵延迟。",
    "阈值是负数，数值越负越容易触发解锁。解锁是「云端受理 → 车端执行」。",
    "如果同时开了「BLE解锁自动上电」，解锁成功后会接着走原有的开门上电 / 解锁上电流程。",
    "开了「离车自动落锁」后，反方向的判定也同时生效：判定你已离开车，就先上锁；再按「落锁下电」开关决定要不要顺带下电。",
    "落锁过程会在超级岛上显示「正在落锁 / 锁车成功」，完成后在通知栏留一条记录（成功是静音的，失败会响并写明是锁没锁上还是没下电）。没开「落锁下电」时，落锁前会先看一眼车辆是否还上电：上电着就不锁车，改留一条「未落锁」通知。",
)

// ---------------- 第一次使用 ----------------

private val FirstRun = listOf(
    "1. 在 LSPosed 里给本模块勾选「蓝牙」（com.xiaomi.bluetooth），然后重启手机。没勾这一项时，BLE 页的开关会显示为不可用。",
    "2. 在首页完成一次扫码授权。BLE 的下发在蓝牙进程里执行，需要它自己那份凭据。",
    "3. 坐到车里或紧贴车边，打开 BLE 页点「选择车辆BLE」—— 它会按信号强弱扫 8 秒，把附近属于比亚迪的车列出来（同场可能有邻居的同款车，看地址尾号区分）。",
    "4. 用「获取当前信号强度」量一下你常站位置的强度，再据此调「解锁阈值」；「获取口袋信号强度」会先倒数 3 秒（留出把手机放回口袋的时间）再采样。两者都只显示数值，不会自动改你的阈值。",
    "5. 打开总开关。建议先把「BLE解锁自动上电」留关，只验证「能解锁」这一步，确认可靠之后再开自动上电。",
    "6. 换车 / 换车机模块 / 长时间绑不上时：回 BLE 页重新点「选择车辆BLE」选新的那台即可，旧绑定会被覆盖。列表里根本没有你的车，先确认车在附近、蓝牙已开、权限已给，且车机处于广播状态。",
    "7. 想试「离车自动落锁」：熄火、下车、关门，走开 10~15 米后**停住别回来**。正常会在十几秒内看到超级岛上的「正在落锁」，随后一条「已锁车」通知。人站在车边不动也可能被判定成离开 —— 这是这套判据的固有代价，见「风险告知」。",
)

// ---------------- 开关的作用 ----------------

private val Switches = listOf(
    "BLE解锁 —— 总开关。关掉后不判定、不解锁（系统扫描本身不受影响，所以也不会省电）。",
    "优化解锁体验 —— 把扫描参数锁在窗口 66 ms / 周期 660 ms，可提升发现BLE并解锁的速度。代价是可能多耗电。",
    "解锁校验车况 —— 打开后只有车辆处于下电状态才会解锁：车已上电时靠近不解锁，也不会反复重试。取不到车况时仍然放行（进不了车比多锁一次更麻烦）。",
    "选择车机蓝牙 —— 从手机已配对的设备里选你的车机（通常显示「车机」或「免提」，选当前已连接的那台）。选了之后它会参与三处判断：①「解锁校验车况」打开时，车机蓝牙还连着就当作车仍在上电，不再去查车况；②「落锁下电」关闭时，车机蓝牙还连着就不落锁；③「落锁下电」打开时，会先观察 5 秒并在同时取车况，这 5 秒内车机断开才继续判车速。不选则这三处判断全部不生效。",
    "解锁阈值 —— 数值越负越容易触发（站在更远处就能解锁）。",
    "BLE解锁自动上电 —— 解锁成功后按下面二选一继续：开门上电 = 解锁后 60 秒内打开主驾门才上电；解锁上电 = 解锁后立刻上电。关闭则只解锁。",
    "离车自动落锁 —— 离开车辆后自动上锁。只锁BLE解锁过的车；一次行程只下发一次，下发失败不重试。",
    "落锁下电 —— 锁车后顺带下电。开着它时「判定你已离开」会更谨慎（要连续两帧、跨度 3 秒以上才认），因为误判的代价是人在车里被锁又被下电。",
    "自定义落锁阈值 —— 「判定你已离开车」的信号门限，默认是解锁阈值减 10 dB。离解锁阈值太近时，人在车边转身掏兜就可能被判成离开而落锁，建议两者留 5 dB 以上间隔。",
    "夜间可用 —— 关着时 22:00~6:00 一律不解锁（亮屏也一样，免得夜里看手机走到车边就开门）；打开后整夜保持扫描并正常判定，夜间功耗明显增加。",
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
    "⑥ 落锁可能发生在人还在车里。「离车自动落锁」判断「人已离开」靠的是信号断开或变弱，不是定位：手机塞在座椅下、被身体挡住、隔着一堵墙，都可能被判成离开 —— 结果是车被锁上；如果同时开了「落锁下电」，车还会下电，人在车里就既拉不开门也打不着火。缓解办法：把「自定义落锁阈值」调到比解锁阈值低 5 dB 以上，并且别把手机长时间塞在座椅下。",
    "⑦ 锁后短时间内回来不会解锁。落锁后 30 秒内走回车边不会自动解锁 —— 这是为了防止车「锁一下、解一下」地抖。等 30 秒后再靠近即可。",
    "⑧ 这是实验性功能。判定完全依赖广播信号强度，手机壳、握持方式、停车环境都会影响表现，请把它当「辅助手段」而不是「唯一手段」。",
)
