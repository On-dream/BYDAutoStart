package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.bridge.ConfigStore
import com.bydhooker.autostart.crypto.WatchRequest
import com.bydhooker.autostart.island.IslandEvent
import com.bydhooker.autostart.island.IslandReporter
import com.bydhooker.autostart.model.Credential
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
                    onAccepted(label)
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
     * 展示/复核链都依赖它，任何异常都不能影响命令本身的结果 ⇒ 异常吞掉。
     */
    private fun onAccepted(label: String) {
        try {
            WatchRequest.onCommandAccepted(label)
        } catch (t: Throwable) {
            EventLog.debug("RT_SESSION", "命令后作废串号异常：${t.javaClass.simpleName}")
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
                    onAccepted("上电")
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
     * A4 复核：下发后延时 [ConfigStore.verifyDelayMs] 起查，最多 [ConfigStore.verifyRetry] 次、
     * 间隔 3 s、总上限 [BridgeContract.DEF_VERIFY_TIMEOUT_MS_M2]（20 s）。
     * **同一线程串行**（不新建线程）；判定 = `powerGear == 3` 且数据龄 ≤ 30 s。
     *
     * 总上限说明：20 s 为 M2 实测修正（`getStatusNow` 单次 2.5-3 s，门缺失时走
     * rtRequest + rtResult 两步），`15` §4.1 的 12 s（[BridgeContract.DEF_VERIFY_TIMEOUT_MS]）
     * 为设计值，保留给 M1，待文档回写。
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

    /** 原复核逻辑，一个字未改；返回值由 [verify] 统一转成岛事件。 */
    private fun verifyInternal(cred: Credential): Boolean {
        val startTs = System.currentTimeMillis()
        val delayMs = ConfigStore.verifyDelayMs.toLong().coerceAtLeast(500L)
        try {
            Thread.sleep(delayMs)
        } catch (_: InterruptedException) {
            return false
        }
        // 窗口内**持续轮询**（不再受 verifyRetry 次数限制）：实测车端执行 6 s 内
        // 常常还没上电，固定 3 次会在车真正上电前就放弃 → 误报 VERIFY_PENDING。
        //
        // 2026-12-06（docs/67 D7）：命令后 **+3 s 补一发唤醒**，作为"前几秒全是空壳帧/
        // code=29"的兜底。复核本身仍然下发即开跑（不等唤醒）——实测首帧要 3~10 s 才上来
        // （docs/65 §7），若等唤醒再查，等于白扔 10 s 预算。
        var woke = false
        var tries = 0
        while (System.currentTimeMillis() - startTs <= BridgeContract.DEF_VERIFY_TIMEOUT_MS_M2) {
            val elapsedNow = System.currentTimeMillis() - startTs
            if (!woke && elapsedNow >= BridgeContract.WAKE_POWER_VERIFY_MS) {
                woke = true
                WakeGate.awake(cred, "上电复核兜底（命令后 "
                    + (BridgeContract.WAKE_POWER_VERIFY_MS / 1000) + "s）")
            }
            try {
                // 复核走 M2 轻量取帧（rt 两步 + 短轮询），数据源与下发前判定一致
                val frame = WatchRequest.fetchFreshStatus(cred, maxTries = 2)
                if (frame != null) {
                    val age = System.currentTimeMillis() / 1000 - frame.timeSec
                    // 观测日志：复核期间到底取到什么（2026-11-09 实测出现「车已上电但
                    // 20 s 未确认」，此前盲查无据——补上每轮探针）。
                    // 同时输出 doorLock / vehicleState：为「等解锁成功再上电」确定
                    // 「解锁已完成」的可观测判据（doorLock=2 为已锁，E 路线实测）。
                    // time 绝对值一并落日志：用于判断 age 是否可信
                    // （若车机休眠时 time 仍每秒变化 → 该 time 是服务端时间，
                    //  G-3 新鲜度判定失效；2026-11-09 09:00 出现 age=0s 而
                    //  powerGear 20 s 不变的可疑组合）
                    //
                    // ★ 2026-12-08（docs/81 §5）：`time=0` 的空壳帧**单独打一行**。
                    // 旧实现不区分，直接把字段 0 打出来 —— 2026-12-08 日志里出现
                    // `复核：age=1796700686s，time=0，powerGear=0，doorLock=0`，
                    // 读起来像「未上电」，实测只是车机还没上报（下一发就 `powerGear=3`）。
                    // 判据本来就把这种帧挡掉了（见下面的 `powerGear == 3 && age <= 30`），
                    // 这里只改日志口径，与 BLE 落锁复核的写法对齐。
                    tries++
                    if (frame.timeSec <= 0L) {
                        EventLog.debug(
                            "STATUS",
                            "复核第 $tries 次：车况无时间戳（time=0，车机未上报）→ 不采信",
                        )
                    } else {
                        EventLog.debug(
                            "STATUS",
                            "复核第 $tries 次：age=${age}s，time=${frame.timeSec}，powerGear=${frame.powerGear}" +
                                "，doorLock=${frame.doorLockFL}，vehicleState=${frame.vehicleState}",
                        )
                    }
                    if (frame.powerGear == 3 && age <= BridgeContract.FRAME_MAX_AGE_POWER_SEC) {
                        val elapsed = System.currentTimeMillis() - startTs
                        EventLog.info("VERIFY_OK", "复核通过：车辆已上电（下发后 ${elapsed} ms）")
                        return true
                    }
                } else {
                    EventLog.debug("STATUS", "复核：取帧失败（rtRequest 无返回）")
                }
            } catch (_: Throwable) {
                // 单次查询失败：计入本轮，继续按节奏查（查询非下发，不重试语义不冲突）
            }
            val remain = BridgeContract.DEF_VERIFY_TIMEOUT_MS_M2 -
                (System.currentTimeMillis() - startTs)
            if (remain <= 800L) break
            try {
                Thread.sleep(minOf(1500L, remain))
            } catch (_: InterruptedException) {
                break
            }
        }
        val elapsed = System.currentTimeMillis() - startTs
        EventLog.warn(
            "VERIFY_PENDING",
            "指令已受理但未确认上电（${elapsed} ms 内）；不算成功、不会自动重试",
        )
        return false
    }
}
