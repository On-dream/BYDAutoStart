package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.crypto.WatchRequest
import com.bydhooker.autostart.island.IslandEvent
import com.bydhooker.autostart.island.IslandReporter
import com.bydhooker.autostart.model.Credential
import com.bydhooker.autostart.model.FetchOutcome
import java.util.UUID

/**
 * 真下发执行器（`15` §3.2 ⑥ / §7.1 / §4.2；T05 首次接入）。
 *
 * 两条约束（硬）：
 * - **只发 `RUNENGINENODRIVE`**，一次解锁最多 1 次，**任何情况不重试**（G-9）
 * - 判定**只看受理**（响应 `code == "0"`）；`respondData` 是固定回执（E-b 实测），
 *   **不得用于判成功**，执行结果由 [verify] 用 `getStatusNow` 复核（A4）
 *
 * 报文保真：内层 10 字段逐字对齐 E 路线上锁成功样本
 * （`research/车控逆向/E-路线/evidence/v3/extracted.json`，
 *  `v3_build.extract_remote_control` 可复核），字段名/顺序/类型均不得改动。
 * `controlParamsMap` 在样本中是**紧凑 JSON 字符串**（不是 JSON 对象）——
 * `InnerCipher.watchPyValue` 对 String 做 `\"` 转义，与服务端解析口径一致。
 */
object CommandSender {

    /**
     * 17 个 AC 字段全 0，**逐字**取自 E 路线样本的 `controlParamsMap` 值
     * （必须保持紧凑分隔符：`:` / `,` 后无空格）。
     */
    private const val AC_PARAMS_MAP =
        "{\"acSwitch\":0,\"airControl\":0,\"airDefrost\":0,\"airFastTempDown\":0," +
            "\"airFastTempUp\":0,\"airVentilate\":0,\"circleMode\":0,\"copilotSettingTemp\":0," +
            "\"copilotVentilation\":0,\"defrost\":0,\"mainSettingTemp\":0," +
            "\"mainVentilation\":0,\"remoteMode\":0,\"timeSpan\":0,\"ventilate\":0," +
            "\"windLevel\":0,\"windMode\":0}"

    /** 内层字段名（顺序 = 抓包样本插入序；SelfCheck 逐字核对用）。 */
    val COMMAND_INNER_KEYS: List<String> = listOf(
        "vin", "tboxVersion", "requestSerial", "autoType", "commandPwd",
        "commandType", "controlParamsMap", "source", "version", "deviceType",
    )

    /**
     * 复核取帧的最小剩余预算：低于它就不再发请求。
     *
     * 与 `StatusPoller.MIN_FETCH_BUDGET_MS` 同值同理由 —— 一次「rtRequest + rtResult」
     * 的最短超时是 600/900 ms，预算 1 s 等于注定超时，只会多打一条误导性的失败日志。
     */
    private const val MIN_VERIFY_BUDGET_MS = 2_000L

    /** 复核单次取帧的时间上限（12 s）：不让一帧卡顿吃掉整个 60 s 预算。 */
    private const val MAX_VERIFY_FETCH_MS = 12_000L

    /**
     * remoteControl 内层字段集（10 个；每次调用生成新的 32 位大写 hex requestSerial）。
     * 公开供 SelfCheck 只读字段名使用——**不得**在 core 之外直接拼报文。
     */
    fun commandInnerMap(
        cred: Credential,
        commandType: String = BridgeContract.CMD_ENGINE_START,
        paramsMap: String = AC_PARAMS_MAP,
    ): List<Pair<String, Any?>> = listOf(
        "vin" to cred.vin,
        "tboxVersion" to (cred.tboxVersion ?: "3"),
        "requestSerial" to UUID.randomUUID().toString().replace("-", "").uppercase(),
        "autoType" to (cred.autoType ?: ""),
        "commandPwd" to cred.passWord,
        "commandType" to commandType,
        "controlParamsMap" to paramsMap,
        "source" to "watch",
        "version" to BridgeContract.APP_VERSION,
        "deviceType" to "0",
    )

    /**
     * 下发**解锁车门**指令（`docs/32` §5.5；`commandType = OPENDOOR`，`docs/13:73` 实证映射）。
     *
     * 与 [sendStart] 的区别：
     * · `commandType` = `OPENDOOR`（不是 `RUNENGINENODRIVE`）
     * · `controlParamsMap` = `{}` —— 解锁不需要空调那一套参数
     *
     * 同样**只看受理**：`code == "0"` → SEND；否则 SEND_FAIL。绝不重试。
     * 调用线程必须是网络线程（本方法同步阻塞）。
     */
    fun sendUnlock(cred: Credential): Boolean =
        sendCommand(cred, BridgeContract.CMD_UNLOCK, "{}", "解锁")

    /**
     * 下发**解锁车门**但**不打受理后云端唤醒**（6.1.26，仅 BLE 云端兜底 M1 使用）。
     *
     * 【为什么】解锁受理后的 `remoteAwakeRequest`（见 [onAccepted]）是为了让后续**云端取帧**
     * （门窗口 / 复核 / UnlockAwait）拿到命令后的新采样。BLE 云端兜底的 M1（开门上电）
     * 已改为本地重连 + 本地状态帧判门位/电源，不再云端取帧 ⇒ 这一发唤醒纯属旧链路残留。
     * 三击电源键、M2（发上电前等 `UnlockAwait`）与自动上电关闭（岛 UNLOCK_OK 判据靠
     * `UnlockAwait`）都仍依赖云端新采样，继续走 [sendUnlock]（带唤醒）。
     */
    fun sendUnlockNoWake(cred: Credential): Boolean =
        sendCommand(cred, BridgeContract.CMD_UNLOCK, "{}", "解锁", wake = false)

    /**
     * 下发**上锁**（4.3.0，docs/50）。`commandType = LOCKDOOR`、`controlParamsMap = "{}"`，
     * 与 [sendUnlock] 只差命令字（同一条 watch 通道、同样 10 个字段）。
     *
     * 证据：车控 App `WatchCloud.CMD_TYPE` `lock→LOCKDOOR`；官方 App
     * `CONTROL_COMMAND_TYPE_DOOR_LOCK = LOCKDOOR`；官方云控 `LOCKDOOR/1002` 阳性对照全链成功。
     *
     * @return true = 云端受理（`code==0`）。**不重试**，执行结果由车况复核另行判断。
     */
    fun sendLock(cred: Credential): Boolean =
        sendCommand(cred, BridgeContract.CMD_LOCK, "{}", "上锁")

    /**
     * 下发**落锁下电**（4.3.0，docs/50）—— 实际报文是 `CLOSEAIR`。
     *
     * 【4.8.0 语义更正】早前注释写的是"这只是对下电的近似、不得声称已下电"。
     * 但 2026-12-01 两次实车（18:45 / 19:57）都证实：上电驻车态下发 `CLOSEAIR` 之后
     * `powerGear` 从 3 掉到 1、仪表断电，**它确实会让整车下电**。
     * 所以面向用户的日志/UI 统一叫「落锁下电」，仅在引用车控 App 回执原文时保留「已确认空调」。
     *
     * `controlParamsMap` 用 17 个全零的 AC 参数，与车控 App 的 `WatchCloud.ZERO_PARAMS`
     * 逐字节一致（这是它发 `off` 时实际用的参数）。
     */
    fun sendCloseAir(cred: Credential): Boolean =
        sendCommand(cred, BridgeContract.CMD_CLOSE_AIR, AC_PARAMS_MAP, "落锁下电")

    /**
     * 下发**关窗**（6.1.12）：`commandType = CLOSEWINDOW`（qinl `WatchCloud.CMD_TYPE`
     * 的 `"windows"` 项），参数用全 0 AC 表（qinl 里 CLOSEWINDOW 走 ZERO_PARAMS 分支）。
     *
     * 固定在**下电指令发出 1 s 后**由调用方安排 —— qinl 3.15.113 实测车未熄火时
     * 返回 code=283「请在车辆熄火状态下使用远程开启功能」，下电先行正好满足前置。
     * 同样只看受理、不重试。
     */
    fun sendCloseWindow(cred: Credential): Boolean =
        sendCommand(cred, BridgeContract.CMD_CLOSE_WINDOW, AC_PARAMS_MAP, "关窗")

    /**
     * 统一的下发骨架：构造内层报文 → `remoteControl` → **只看受理**（`code=="0"`）。
     *
     * 三条硬约束对所有命令一致：只发一次、不重试、`respondData` 不用于判成功。
     * 调用线程必须是网络线程（本方法同步阻塞）。
     *
     * @param label 中文动作名，只用于日志（"解锁"/"上锁"/"落锁下电"）
     */
    private fun sendCommand(
        cred: Credential,
        commandType: String,
        paramsMap: String,
        label: String,
        wake: Boolean = commandType == BridgeContract.CMD_UNLOCK,
    ): Boolean = try {
        val res = WatchRequest.remoteControl(
            commandInnerMap(cred, commandType, paramsMap), cred)
        when {
            res == null -> {
                EventLog.error("SEND_FAIL", "$label 下发失败（码：报文构造失败），不会自动重试")
                false
            }
            res.body == null -> {
                val code = if (res.httpCode > 0) res.httpCode.toString() else "网络异常"
                EventLog.error("SEND_FAIL", "$label 下发失败（码：$code），不会自动重试")
                false
            }
            else -> {
                val code = res.body.optString("code", "")
                if (code == "0") {
                    EventLog.info("SEND", "已下发${label}指令（$commandType）")
                    // 只有「解锁」且后续还要云端取帧时才抢在换号前唤醒：后面要靠 door 值判开门上电，
                    // 车端越早开始采样越好。上电/落锁此时车已醒，多打一发只会拖慢复核链。
                    // 6.1.26：BLE 云端兜底 M1 车况走本地，由调用方显式传 wake=false（sendUnlockNoWake）。
                    onAccepted(label, cred, wake = wake)
                    true
                } else {
                    EventLog.error("SEND_FAIL",
                        "$label 下发失败（码：${code.ifEmpty { "未知" }}），不会自动重试")
                    false
                }
            }
        }
    } catch (t: Throwable) {
        EventLog.error("SEND_FAIL", "$label 下发失败（码：${t.javaClass.simpleName}），不会自动重试")
        false
    }

    /**
     * 命令受理成功后**立即作废取帧串号**（5.0.28，`docs/81`）。
     *
     * 命令改变了车辆状态，命令前建立的 `requestSerial` 只会回放命令前的快照
     * （`docs/80` §9：解锁后那条预热串号被按住 21 s，门值全程未知，第一次开门直接漏掉）。
     * 所以在 `code=="0"` 的这一刻换号，让下一发读到命令后的新采样。
     *
     * ⭐ **5.1.4（2026-12-08）：换号之前先打一发唤醒** —— 串号绑的是「某一刻的采样」，
     * 唤醒晚于换号 3~4 秒时，新号绑到的仍是唤醒前的采样（19:50 实车：`…D768` 29 秒 15 次
     * 全回放 19:25:17 的旧帧）。顺序与超时细节见 `WatchRequest.onCommandAccepted`。
     *
     * 展示/复核链都依赖它，任何异常都不能影响命令本身的结果 ⇒ 异常吞掉。
     */
    private fun onAccepted(label: String, cred: Credential, wake: Boolean = false) {
        try {
            WatchRequest.onCommandAccepted(label, cred, wake)
        } catch (t: Throwable) {
            EventLog.debug("RT_SESSION", "命令后唤醒/作废串号异常：${t.javaClass.simpleName}")
        }
    }

    /**
     * 下发启动指令。**只看受理**：`code == "0"` → SEND；否则 SEND_FAIL。绝不重试。
     * 调用线程必须是 NetExecutor 的网络线程（本方法同步阻塞）。
     */
    fun sendStart(cred: Credential): Boolean {
        val ok = try {
            sendStartInternal(cred)
        } catch (t: Throwable) {
            false
        }
        // 岛 S1 起点 / S3：用户拍板「S1 存活严格按复核时长走」，起点是下发受理。
        // 展示链独立、失败静默，不改变任何判据与下发语义。
        IslandReporter.report(
            if (ok) IslandEvent.TYPE_SEND else IslandEvent.TYPE_FAIL,
            System.currentTimeMillis(), 0L, "", 0L,
        )
        return ok
    }

    private fun sendStartInternal(cred: Credential): Boolean = try {
        val res = WatchRequest.remoteControl(commandInnerMap(cred), cred)
        when {
            res == null -> {
                EventLog.error("SEND_FAIL", "下发失败（码：报文构造失败），不会自动重试")
                false
            }
            res.body == null -> {
                val code = if (res.httpCode > 0) res.httpCode.toString() else "网络异常"
                EventLog.error("SEND_FAIL", "下发失败（码：$code），不会自动重试")
                false
            }
            else -> {
                val code = res.body.optString("code", "")
                if (code == "0") {
                    EventLog.info("SEND", "已下发启动指令")
                    onAccepted("上电", cred, wake = false)
                    true
                } else {
                    EventLog.error("SEND_FAIL",
                        "下发失败（码：${code.ifEmpty { "未知" }}），不会自动重试")
                    false
                }
            }
        }
    } catch (t: Throwable) {
        EventLog.error("SEND_FAIL", "下发失败（码：${t.javaClass.simpleName}），不会自动重试")
        false
    }

    /**
     * A4 复核：**与开窗取帧同一套周期制**（2026-12-08 用户拍板「选项 A」，见 `docs/91`）。
     *
     * 前置延时 [ConfigStore.verifyDelayMs] 后开始，之后每一轮：
     *
     * ```
     * 一轮 = 换新号（resetRtSession） + 打一发唤醒（force）
     *      → 每 1 s 只读不催 → 拿到「新鲜帧」或满 POLL_CYCLE_MAX_MS(10 s) ⇒ 本轮结束
     *      （两轮间隔 = 设置页「轮询间隔」滑块，3/4/5 s，运行时读 `ConfigStore.pollCycleMinMs`）
     * ```
     *
     * 总上限 [BridgeContract.DEF_VERIFY_TIMEOUT_MS_M2]（**60 s**），
     * 判定 = `powerGear == 3` 且 `age ≤ FRAME_MAX_AGE_POWER_SEC`（30 s）。
     *
     * 【为什么改成周期制（旧实现：1.5 s 固定连读 + 只在 +3 s 补一发唤醒）】
     * 旧实现有两个洞：① **唤醒只有一发**，+3 s 那发若碰上网络抖动就再也没有第二次，
     * 剩下 57 s 全指望 `vehicleRealTimeRequest` 硬催；② 换号只有「采到新鲜帧」这一条被动路径，
     * 换出来的号又不伴随唤醒 ⇒ 与 `docs/87` 修掉的那个坑同型（新号绑在唤醒前的采样上）。
     * 开窗侧 60 s 实测 20 轮 / 20 发唤醒、每轮 2 000 ms 拿到新帧（`docs/90` §8），
     * 复核没有理由用一套更弱的取帧方式。
     *
     * 【与开窗的唯一差别：「本轮有效」的判据更严】开窗侧 `isUsableFrame` **不要求新鲜**
     * （用户口径），复核侧必须要求 `age ≤ 30 s` —— 否则云端回放冻结快照时第一读就结束本轮，
     * 变成 1~2 s 换一次号、每轮都白烧（`docs/90` §4 实测的窗口头那一轮就是这个现象）。
     *
     * @return true 已确认上电；false = 未确认（落 VERIFY_PENDING，不算成功、不重试）
     */
    fun verify(cred: Credential): Boolean {
        val wallTs = System.currentTimeMillis()
        val ok = try {
            verifyInternal(cred)
        } catch (t: Throwable) {
            false
        }
        // 岛 S2 / S3 的唯一触发源。包一层统一出口，覆盖 verifyInternal 的
        // 全部 3 个 return（含初延迟被 InterruptedException 中断、原本不落
        // VERIFY_PENDING 日志的那个分支），见 docs/37 §8.10。
        IslandReporter.report(
            if (ok) IslandEvent.TYPE_VERIFY_OK else IslandEvent.TYPE_VERIFY_PENDING,
            wallTs, 0L, "", System.currentTimeMillis() - wallTs,
        )
        // 4.2.0：这里原来会调 BleHitDetector.markPoweredOn()（上电后 10 min 抑制 BLE 再解锁）。
        // 上电抑制已整条删除（docs/49 §5）—— 拦截权改由用户可选的「解锁前校验车况」承担，
        // 见 BleLocalExec.runFlow ⓪ 段。不要再往状态机里塞"车况记忆"。
        return ok
    }

    /** 复核主体（周期制，2026-12-08 5.1.9 重写）；返回值由 [verify] 统一转成岛事件。 */
    private fun verifyInternal(cred: Credential): Boolean {
        val startTs = System.currentTimeMillis()
        val delayMs = ConfigStore.verifyDelayMs.toLong().coerceAtLeast(500L)
        try {
            Thread.sleep(delayMs)
        } catch (_: InterruptedException) {
            return false
        }
        // 周期状态（与 StatusPoller.tick 同一套口径，常量全部复用 BridgeContract）
        var cycleNo = 0
        var readInCycle = 0
        var cycleStartAt = 0L
        while (true) {
            val now = System.currentTimeMillis()
            val remain = BridgeContract.DEF_VERIFY_TIMEOUT_MS_M2 - (now - startTs)
            if (remain <= MIN_VERIFY_BUDGET_MS) break

            // ① 开新一轮：换新号 → 再唤醒（顺序不能反，`docs/87`）
            val cycleOver = cycleStartAt <= 0L ||
                now - cycleStartAt >= BridgeContract.POLL_CYCLE_MAX_MS
            // ★ 2026-12-09（5.1.11 / F3）：地板从「上一次**成功触发**」算，不从本轮起点算
            // （起点记在唤醒之前、触发在唤醒之后，差一个唤醒 HTTP ⇒ 会被 2.5 s 换号地板挡回）。
            val sinceLastTrigger = WatchRequest.lastTriggerAtMs().let {
                if (it <= 0L) Long.MAX_VALUE else now - it
            }
            var roundStartedNow = false
            if (cycleOver && sinceLastTrigger >= ConfigStore.pollCycleMinMs) {
                // 命令已经改变了车辆状态，旧号绑的是命令前的采样 —— 必须换新号（`docs/81`）
                WatchRequest.resetRtSession()
                cycleStartAt = now
                roundStartedNow = true
                cycleNo++
                readInCycle = 0
                val woke = WakeGate.awake(cred, "上电复核第 $cycleNo 轮（换新号后）", force = true)
                EventLog.debug(
                    "VERIFY",
                    "第 $cycleNo 轮开始：已换新号 + " + (if (woke) "已唤醒" else "唤醒未发出")
                        + "，本轮到拿到新鲜帧或满 "
                        + "${BridgeContract.POLL_CYCLE_MAX_MS / 1000} s 为止（期间只读不催）",
                )
            }

            // ② 读一次（只读不催）。maxTries=2 只用于「单次网络失败后隔 800 ms 再试」，
            //    拿到帧 / 空壳 / 被拒都立即返回，不改变轮的节奏。
            //
            //    用 [WatchRequest.pollStatus] 而不是 `fetchFreshStatus`：后者把「为什么没帧」
            //    抹成 null，而 `stage=="trigger"`（换号被地板挡下）在本轮的**空档 tick** 里
            //    是预期事件（轮刚结束、MIN 地板还没到），打「取帧失败」会误导排查
            //    —— 与 `docs/90` 给 StatusPoller 降级 DEBUG 的是同一个坑。
            val outcome = try {
                WatchRequest.pollStatus(
                    cred,
                    budgetMs = minOf(remain.toLong(), MAX_VERIFY_FETCH_MS),
                    maxTries = 2,
                    // ★ 5.1.11 / F2：只有开新一轮的这次读允许换号，轮内其余读只读不催。
                    allowTrigger = roundStartedNow,
                )
            } catch (_: Throwable) {
                FetchOutcome.Failed("exception")
            }
            val frame = when (outcome) {
                is FetchOutcome.Frame -> {
                    readInCycle++
                    outcome.frame
                }
                is FetchOutcome.NoData -> {
                    readInCycle++
                    EventLog.debug(
                        "STATUS",
                        "复核 第 $cycleNo 轮 读#$readInCycle：车况无时间戳（time=0，车机未上报）" +
                            "→ 不采信",
                    )
                    null
                }
                is FetchOutcome.Rejected -> {
                    readInCycle++
                    EventLog.debug(
                        "STATUS",
                        "复核 第 $cycleNo 轮 读#$readInCycle：云端拒绝（code=${outcome.code}），" +
                            "本 tick 停止追问",
                    )
                    null
                }
                is FetchOutcome.Failed -> {
                    // 不计读次：这一 tick 根本没发出去取帧请求
                    if (outcome.stage == "trigger") {
                        EventLog.debug(
                            "VERIFY",
                            "第 $cycleNo 轮空档 tick：换号未到地板（${outcome.stage}），本 tick 不取帧",
                        )
                    } else if (outcome.stage == "noTrigger") {
                        // F2（5.1.11）：轮内不许换号、手里又没号（极少）。等下一轮，不是故障。
                        EventLog.debug(
                            "VERIFY",
                            "第 $cycleNo 轮空档 tick：不换号且无可用号（${outcome.stage}），本 tick 不取帧",
                        )
                    } else {
                        EventLog.debug(
                            "STATUS",
                            "复核 第 $cycleNo 轮 读#${readInCycle + 1}：取帧失败（${outcome.stage}）",
                        )
                        readInCycle++
                    }
                    null
                }
            }
            if (frame != null) {
                if (frame.timeSec <= 0L) {
                    // `time=0` 的空壳帧单独打一行（`docs/81` §5）：旧写法会把字段 0 打出来，
                    // 读起来像「未上电」，实际只是车机还没上报。
                    EventLog.debug(
                        "STATUS",
                        "复核 第 $cycleNo 轮 读#$readInCycle：车况无时间戳（time=0，车机未上报）→ 不采信",
                    )
                } else {
                    val age = System.currentTimeMillis() / 1000 - frame.timeSec
                    EventLog.debug(
                        "STATUS",
                        "复核 第 $cycleNo 轮 读#$readInCycle：age=${age}s，time=${frame.timeSec}" +
                            "，powerGear=${frame.powerGear}，doorLock=${frame.doorLockFL}" +
                            "，vehicleState=${frame.vehicleState}",
                    )
                    val fresh = age <= BridgeContract.FRAME_MAX_AGE_POWER_SEC
                    if (frame.powerGear == 3 && fresh) {
                        EventLog.info(
                            "VERIFY_OK",
                            "复核通过：车辆已上电（下发后 ${System.currentTimeMillis() - startTs} ms，" +
                                "第 $cycleNo 轮第 $readInCycle 次读）",
                        )
                        return true
                    }
                    // 拿到新鲜帧 ⇒ 本轮结束，下一 tick 换号 + 再催一发。
                    // 旧帧（age>30 s）**不能**结束本轮：冻结快照会让轮退化成 1~2 s 一轮。
                    if (fresh) {
                        cycleStartAt = 0L
                        EventLog.debug(
                            "VERIFY",
                            "第 $cycleNo 轮结束：已拿到新鲜帧（age=${age}s，powerGear=${frame.powerGear}）" +
                                "→ 下一轮换号 + 唤醒",
                        )
                    }
                }
            }

            // ③ 轮内节拍 = RT_POLL_GAP_MS（1 s）= `vehicleRealTimeResult` 的服务端节流下限，
            //    再快也只是把缓存回放一遍。
            val left = BridgeContract.DEF_VERIFY_TIMEOUT_MS_M2 -
                (System.currentTimeMillis() - startTs)
            if (left <= MIN_VERIFY_BUDGET_MS) break
            try {
                Thread.sleep(
                    minOf(BridgeContract.RT_POLL_GAP_MS, (left - 600L).coerceAtLeast(0L))
                        .coerceAtLeast(200L),
                )
            } catch (_: InterruptedException) {
                break
            }
        }
        val elapsed = System.currentTimeMillis() - startTs
        EventLog.warn(
            "VERIFY_PENDING",
            "指令已受理但未确认上电（${elapsed} ms 内，共 $cycleNo 轮）；不算成功、不会自动重试",
        )
        return false
    }
}
