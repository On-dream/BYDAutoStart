package com.bydhooker.autostart.crypto

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.core.StatusPoller
import com.bydhooker.autostart.core.Whitebox
import com.bydhooker.autostart.core.EventLog
import com.bydhooker.autostart.model.Credential
import com.bydhooker.autostart.model.FetchOutcome
import com.bydhooker.autostart.model.StatusFrame
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID

/**
 * watch 通道请求构造 + HTTPS（`15` §7.1 / §7.2 十接口）。
 *
 * - 域名/路径【实测】E 路线（裁定 E 明码本地；**不得上传/公开**）
 * - 外层：wrapDevice → in0 → so.aesEncrypt → out0 → b64 → 前缀 F
 * - 内层：encryData(AES-256-CBC) + sign(HmacSHA256 sortKv+password=)
 * - 响应：in1 → so.decrypt → out1 → UTF-8 JSON（M-Q3 已证 so.decrypt 零偏差）
 * - Header：Content-Type / X-Request-id: android-<uuid> / User-Agent: okhttp/4.9.1
 */
object WatchRequest {

    /** 车云域名与接口路径（【实测】E 路线；仅本地明码）。 */
    internal const val BASE = "https://dilinkwatchapp-cn.byd.auto"
    private const val PATH_REMOTE_CONTROL = "/watch/control/rc/remoteControl"
    private const val PATH_STATUS_NOW = "/watch/control/rc/getStatusNow"
    private const val PATH_AWAKE = "/watch/control/rc/remoteAwakeRequest"
    private const val PATH_RT_REQ = "/watch/vehicleInfo/vehicle/vehicleRealTimeRequest"
    private const val PATH_RT_RES = "/watch/vehicleInfo/vehicle/vehicleRealTimeResult"

    /** 请求/响应外层信封首字符（E 路线【实测】：请求前缀 F）。 */
    private const val REQ_PREFIX = "F"

    @Volatile var statusSource: StatusPoller.StatusSource? = null
        private set

    /**
     * StatusSource 注入（SelfCheck/装配时调用）。
     *
     * M1 轮询取帧：改走 [fetchFreshStatus]（rt 两步 + 短轮询），不再用
     * [getStatusNow]。原路径单次约 3 s（getStatusNow 一跳 + `sleep(500)` +
     * `sleep(2000)`），叠加 1 s 固定延迟后**实际轮询周期 4 s**（2026-11-09
     * 00:11 真机实测），与设计 G-2 的 1 s 差 4 倍。
     * 门字段本来只有 rtResult（105 字段）才有，getStatusNow 那跳对 M1 也是浪费。
     */
    fun asStatusSource(): StatusPoller.StatusSource = object : StatusPoller.StatusSource {
        override fun fetch(cred: Credential?, budgetMs: Long): StatusFrame? {
            if (cred == null) return null
            return fetchFreshStatus(
                cred,
                maxTries = 2,
                retryGapMs = 800L,
                budgetMs = budgetMs,
            )
        }

        /** M1 窗口用：拿结论而不是裸帧，才能把「云端暂无数据」和「网络超时」分开记日志。 */
        override fun poll(cred: Credential?, budgetMs: Long): FetchOutcome {
            if (cred == null) return FetchOutcome.Failed("noCred")
            return pollStatus(cred, budgetMs = budgetMs, maxTries = 2, retryGapMs = 800L)
        }

        /** 接通 G-4/A7 的唤醒（此前 StatusPoller 里那条 `AWAKE` 是假的，从未真正发请求）。 */
        override fun awake(cred: Credential?): Boolean = WatchRequest.awake(cred)

        /** 关窗清会话：下一个窗口必须从新触发开始。 */
        override fun reset() = resetRtSession()
    }

    fun initStatusSource() {
        if (statusSource == null) {
            statusSource = asStatusSource()
            StatusPoller.source = statusSource
        }
    }

    // ---- 外层构造 ----

    internal fun wrapAndEncrypt(innerJson: String, serviceTime: String): String? {
        if (!WrapDevice.tablesAllReady()) {
            EventLog.error("WHITEBOX_FAIL", "in0/out0/iv0 表未初始化")
            return null
        }
        val keys = WbKeys.load() ?: run {
            EventLog.error("WHITEBOX_FAIL", "wb_keys 未加载")
            return null
        }
        return try {
            val wrapped = WrapDevice.wrap(innerJson, serviceTime)
            val plain = WrapDevice.dataIn(wrapped)
            // E 路线 so_bridge 实测参数形态：key = wb_enc0 完整 360 hex 字符串
            // （parse 在 so 内部）；iv = IV0 表映射的 16 字节（非全零）
            val cipher = Whitebox.aesEncrypt(plain, keys.enc0Hex, WrapDevice.iv0())
            REQ_PREFIX + Base64.getEncoder()
                .encodeToString(WrapDevice.dataOut(cipher))
        } catch (t: Throwable) {
            EventLog.error("SEND_FAIL", "外层构造失败：${t.javaClass.simpleName}")
            null
        }
    }

    /**
     * 响应解密（**v3_decrypt.py 逐字口径**，2026-11-08 逐字节对比修正）：
     * `F/S 剥离 → b64(raw) → in1 查表(raw)+256 零 → so.aesDecrypt(wb_dec0, [IV1[0]]×16)
     *  → out1 查表(raw 长度) + 尾字节 PKCS7`。
     * 旧版漏 in1 整步、误用 OUT0/IV0（IN0/OUT0/IV0 是**请求方向**表；响应用 IN1/OUT1/IV1）。
     */
    internal fun decryptResponse(body: String): JSONObject? = try {
        val payload = body.trim()
        // 全接口统一：响应为 {code, response:"F…", message} JSON 包装（v3_verify_token.py:60
        // 对所有接口同口径），信封在 response 字段；无该字段时（纯信封）按原样处理
        val env = try {
            val obj = JSONObject(payload)
            if (obj.has("response")) obj.optString("response") else payload
        } catch (_: Throwable) {
            payload
        }
        val b64 = if (env.firstOrNull() == 'F' || env.firstOrNull() == 'S') {
            env.substring(1)
        } else env
        val raw = Base64.getDecoder().decode(b64)
        val n0 = raw.size
        val x = ByteArray(n0 + 256) { i ->
            if (i < n0) WbTables.IN1[raw[i].toInt() and 0xFF].toByte() else 0
        }
        val keys = WbKeys.load() ?: return null
        val iv1 = ByteArray(16) { WbTables.IV1[0].toByte() }
        val y = Whitebox.aesDecrypt(x, keys.dec0Hex, iv1)
        val arr = ByteArray(n0) { i -> WbTables.OUT1[y[i].toInt() and 0xFF].toByte() }
        var pad = arr[n0 - 1].toInt() and 0xFF
        if (pad == 0) pad = 256
        val n = if (n0 > pad) n0 - pad else n0
        JSONObject(String(arr, 0, n, StandardCharsets.UTF_8))
    } catch (t: Throwable) {
        EventLog.error("VERIFY", "响应解密失败：${t.javaClass.simpleName}")
        null
    }

    // ---- 内层构造 ----

    /**
     * buildInnerRaw：v3_build.build_inner:162 逐字口径——内层 plain 只含 inner_map，
     * identity 只进签名串与外层 body。getStatusNow 实测内层 = {vin} 单字段，
     * 塞 commandType 全家必 226（2026-11-08 诊断实测）。
     */
    internal fun buildInnerRaw(
        innerMap: List<Pair<String, Any?>>,
        cred: Credential,
        withAppChannel: Boolean = true,
    ): Triple<String, String, String>? {
        val reqTs = System.currentTimeMillis().toString()
        val identityAll = listOf(
            "identifier" to cred.identifier,
            "identifierType" to cred.identifierType,
            "objective" to cred.vin,
            "vehicleBrand" to cred.vehicleBrand,
            "appChannel" to cred.appChannel,
        )
        val identity = if (withAppChannel) identityAll else identityAll.filter { it.first != "appChannel" }
        // v3_build.build_inner:162 逐字口径：
        //   encryData = AES(py_value(inner_map))            ← plain 只含 inner_map
        //   sign      = HMAC(sortKv(inner_map + watchImei
        //               + reqTimestamp + identity) + password=signToken)
        //   body      = {encryData, reqTimestamp, watchImei, sign} + identity
        val plain = InnerCipher.watchPyValue(innerMap)
        val encryData = InnerCipher.aes256CbcEncrypt(
            plain.toByteArray(StandardCharsets.UTF_8), InnerCipher.deriveKey(cred.encryToken))
        val signEntries = innerMap +
            listOf("watchImei" to cred.watchImei, "reqTimestamp" to reqTs) + identity
        val sign = InnerCipher.hmacSha256(
            InnerCipher.sortKv(signEntries) + "password=" + cred.signToken, cred.signToken)
        val inner = listOf(
            "encryData" to encryData,
            "reqTimestamp" to reqTs,
            "watchImei" to cred.watchImei,
            "sign" to sign,
        ) + identity
        return Triple(InnerCipher.watchPyValue(inner), encryData, sign)
    }

    // ---- 内层构造（`15` §7.1；appChannel 双进 A15）----

    private fun buildInner(
        commandType: String,
        cred: Credential,
        extra: List<Pair<String, Any?>> = emptyList(),
        withAppChannel: Boolean = true,
    ): Triple<String, String, String>? {
        val reqTs = System.currentTimeMillis().toString()
        // appChannel 双进（A15）仅 remoteControl 实测要求；getStatusNow 探针实测
        // 6 次成功样本外层/内层均无 appChannel，且带了必 226（E-A2.8 实验二）
        val identityAll = listOf(
            "vin" to cred.vin, "identifier" to cred.identifier,
            "identifierType" to cred.identifierType,
            "vehicleBrand" to cred.vehicleBrand, "appChannel" to cred.appChannel,
        )
        val identity = if (withAppChannel) identityAll else identityAll.filter { it.first != "appChannel" }
        val bodyEntries = listOf(
            "commandType" to commandType,
            "commandPwd" to cred.passWord,
            "controlParamsMap" to "{}",
            "appVersion" to BridgeContract.APP_VERSION,
            "source" to "watch",
        ) + extra + identity
        val (encryData, sign) = InnerCipher.buildEncryptedBody(
            bodyEntries, cred.encryToken, cred.signToken)
        val inner = listOf(
            "encryData" to encryData,
            "reqTimestamp" to reqTs,
            "watchImei" to cred.watchImei,
            "sign" to sign,
        ) + identity
        return Triple(InnerCipher.watchPyValue(inner), encryData, sign)
    }

    // ---- HTTPS（`15` §3.4：connect 5s / read 8s；单次失败不重试 G-9）----

    /**
     * 本线程的超时覆盖（毫秒，[0]=connect、[1]=read）；null = 用配置值。
     *
     * 【为什么用 ThreadLocal 而不是加参数】`post` 被 rtRequest / rtResult / 十接口共用，
     * 一层层加参数会污染所有签名；而窗口执行全程在**同一个线程**里同步跑
     * （M2 是 `BYDHK-NFC-M2`，M1 是 NetExecutor 单线程），线程局部变量刚好够用。
     * 用完必须清（见 [withTimeout]），否则线程复用时会带着旧值。
     */
    private val timeoutOverride = ThreadLocal<IntArray?>()

    /**
     * 在指定超时下执行一段可能发 HTTP 的代码；结束后恢复。
     *
     * ⚠️ **异步代码不能用**（ThreadLocal 不跨线程传播）。当前调用点都是同步链路。
     */
    internal fun <T> withTimeout(connectMs: Int, readMs: Int, block: () -> T): T {
        val old = timeoutOverride.get()
        timeoutOverride.set(intArrayOf(connectMs, readMs))
        return try {
            block()
        } finally {
            if (old == null) timeoutOverride.remove() else timeoutOverride.set(old)
        }
    }

    /**
     * 当前生效的 (connect, read) 超时。
     *
     * 【为什么改成读配置】原来写死 5000/8000，而 `ConfigStore` 里明明有这两个配置项，
     * 设置页改了也不生效。默认值与旧硬编码一致，行为不变。
     */
    private fun timeouts(): Pair<Int, Int> {
        val ov = timeoutOverride.get()
        if (ov != null) {
            return ov[0] to ov[1]
        }
        val c = try {
            com.bydhooker.autostart.bridge.ConfigStore.connectTimeoutMs
        } catch (_: Throwable) {
            com.bydhooker.autostart.bridge.BridgeContract.DEF_CONNECT_TIMEOUT_MS
        }
        val r = try {
            com.bydhooker.autostart.bridge.ConfigStore.readTimeoutMs
        } catch (_: Throwable) {
            com.bydhooker.autostart.bridge.BridgeContract.DEF_READ_TIMEOUT_MS
        }
        return c to r
    }

    internal fun post(path: String, requestPayload: String): Pair<Int, String>? = try {
        val conn = URL(BASE + path).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        val (ct, rt) = timeouts()
        conn.connectTimeout = ct
        conn.readTimeout = rt
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("X-Request-id", "android-" + UUID.randomUUID())
        conn.setRequestProperty("User-Agent", "okhttp/4.9.1")
        conn.outputStream.use { it.write(requestPayload.toByteArray(StandardCharsets.UTF_8)) }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader(CharsetReader.UTF8)?.use { it.readText() } ?: ""
        code to body
    } catch (t: Throwable) {
        EventLog.warn("NET_TIMEOUT", "HTTPS ${t.javaClass.simpleName}")
        null
    }

    private object CharsetReader {
        val UTF8 = StandardCharsets.UTF_8
    }

    // ---- 十接口中本模块用到的四个（其余 6 个在授权/诊断流程，T05 接入）----

    /** getStatusNow：轮询/取 requestSerial（105 字段 → StatusFrame 消费子集）。 */
    fun getStatusNow(cred: Credential?): StatusFrame? {
        if (cred == null) return null
        val (inner, _, _) = buildInnerRaw(listOf("vin" to cred.vin), cred, withAppChannel = false)
            ?: return null
        val st = (System.currentTimeMillis() / 1000).toString()
        val payload = wrapAndEncrypt(inner, st) ?: return null
        val (code, body) = post(PATH_STATUS_NOW, "{\"request\":\"$payload\"}") ?: return null
        if (code !in 200..299) {
            EventLog.warn("NET", "getStatusNow HTTP $code")
            return null
        }
        val json = decryptResponse(body) ?: return null
        // respondData 为固定回执（14 F-A）——车况在 respondData（AES key=**encryToken**，
        // v3_verify_token.py:82 实测口径；注意与 watchLogin 族的 watchImei key 不同）。
        // 响应字段顶层平铺（rt-result-1.json 实测：leftFrontDoor/powerGear/leftFrontDoorLock/vehicleState）
        var data = json
        val rd = json.optString("respondData", "")
        if (rd.isNotEmpty()) {
            try {
                data = JSONObject(String(
                    InnerCipher.aes256CbcDecrypt(rd, InnerCipher.deriveKey(cred.encryToken)),
                    StandardCharsets.UTF_8))
            } catch (t: Throwable) {
                EventLog.warn("VERIFY", "statusNow respondData 解密失败：${t.javaClass.simpleName}")
            }
        }
        val base = StatusFrame(
            // 缺失 ⇒ 0（不回落当前秒）：与 `rtResult` 同一条口径，见该方法内的长注释。
            // 业务错误信封在这里同样是全字段 null，会落到下面「补 rt 两步」的分支。
            timeSec = (data.opt("time") as? Number)?.toLong() ?: 0L,
            leftFrontDoor = data.optInt("leftFrontDoor", -1).takeIf { it >= 0 },
            powerGear = data.optInt("powerGear", -1).takeIf { it >= 0 },
            requestSerial = json.optString("requestSerial", null),
            doorLockFL = data.optInt("leftFrontDoorLock", -1).takeIf { it >= 0 },
            vehicleState = data.optInt("vehicleState", -1).takeIf { it >= 0 },
            speedKmh = parseSpeed(data),
        )
        // getStatusNow 66 字段无门/锁——vehicleRealTimeRequest/Result 两步补
        //（v3_verify_token.py main 实测：req {vin,energyType,version,tboxVersion} →
        //  serial → 2s → result → 105 字段平铺）
        if (base.leftFrontDoor == null) {
            // 2026-12-05：改走取帧会话（触发 + 同 serial 轮询）。手动读取先**清会话**，
            // 保证这次是"新触发"——用户点一下就应该让车重新报一次，而不是复用 10 s 内的旧号。
            resetRtSession()
            val o = pollStatus(cred, maxTries = 3, retryGapMs = 1_200L, force = true)
            if (o is FetchOutcome.Frame) return o.frame
        }
        return base
    }

    /**
     * vehicleRealTimeRequest → requestSerial（v3_verify_token.py:99 内层实测）。
     *
     * 2026-12-05 15:0x：**去掉响应体落盘**（原 `StatusDump`）。这些出口回到静默返回，
     * 排查靠同刻的 `NET_TIMEOUT` / `WHITEBOX_FAIL` / `STATUS` 行。
     */
    private fun rtRequest(cred: Credential): String? {
        val (inner, _, _) = buildInnerRaw(
            listOf(
                "vin" to cred.vin,
                "energyType" to "0",
                "version" to "570",
                "tboxVersion" to (cred.tboxVersion ?: "3"),
            ),
            cred,
        ) ?: return null
        val st = System.currentTimeMillis().toString()
        val payload = wrapAndEncrypt(inner, st) ?: return null
        val reqBody = InnerCipher.watchPyValue(listOf("request" to payload))
        val res = post(PATH_RT_REQ, reqBody) ?: return null
        val (code, body) = res
        if (code !in 200..299) return null
        val json = decryptResponse(body) ?: return null
        var d: JSONObject = json
        val rd = json.optString("respondData", "")
        if (rd.isNotEmpty()) {
            try {
                d = JSONObject(String(
                    InnerCipher.aes256CbcDecrypt(rd, InnerCipher.deriveKey(cred.encryToken)),
                    StandardCharsets.UTF_8))
            } catch (_: Throwable) {
            }
        }
        val s1 = d.optString("requestSerial", "")
        if (s1.isNotEmpty()) return s1
        return d.optJSONObject("data")?.optString("requestSerial", "")?.ifEmpty { null }
    }

    /**
     * vehicleRealTimeResult → 105 字段平铺 StatusFrame（v3_verify_token.py:105 内层实测）。
     *
     * 2026-12-05 15:0x：**去掉响应体落盘**（原 `StatusDump`）—— 按用户要求不再写
     * `status-YYYYMMDD.log`，也不再有 `STATUS_DUMP` 行。
     */
    private fun rtResult(cred: Credential, serial: String): FetchOutcome {
        val (inner, _, _) = buildInnerRaw(
            listOf(
                "vin" to cred.vin,
                "energyType" to "0",
                "tboxVersion" to (cred.tboxVersion ?: "3"),
                "requestSerial" to serial,
                "version" to "570",
                "support" to "",
            ),
            cred,
        ) ?: return FetchOutcome.Failed("build")
        val st = System.currentTimeMillis().toString()
        val payload = wrapAndEncrypt(inner, st) ?: return FetchOutcome.Failed("wrap")
        val reqBody = InnerCipher.watchPyValue(listOf("request" to payload))
        val res = post(PATH_RT_RES, reqBody) ?: return FetchOutcome.Failed("net")
        val (code, body) = res
        if (code !in 200..299) return FetchOutcome.Failed("http")
        val json = decryptResponse(body) ?: return FetchOutcome.Failed("decrypt")
        var d: JSONObject = json
        val rd = json.optString("respondData", "")
        if (rd.isNotEmpty()) {
            try {
                d = JSONObject(String(
                    InnerCipher.aes256CbcDecrypt(rd, InnerCipher.deriveKey(cred.encryToken)),
                    StandardCharsets.UTF_8))
            } catch (_: Throwable) {
            }
        }
        val dd = d.optJSONObject("data") ?: d
        // ★ 2026-12-05（docs/56 §7）：服务端「无数据」时返回的是**业务错误信封** ——
        //   `{identifier, respondData, code:"29", sign, message:"暂无车况数据"}`，
        //   顶层没有任何车况字段、也没有 `data` 包装。
        //   旧实现把它当数据帧解析：全字段 null + `time` 回落当前秒 ⇒ `age=0`
        //   ⇒ 被取帧层判成「最新鲜」往下传。12-04 那 152 次全 null 就是这么来的。
        //   现在直接判为「本轮无数据」，返回 null 交给调用方（重试/放弃/报未知）。
        val bizCode = dd.optString("code", "")
        if (bizCode.isNotEmpty() && bizCode != "0") {
            val msg = dd.optString("message", "")
            // ★ 2026-12-05（B-④）：224 = 请求被云端拒绝（网络繁忙/频次），2 同理。
            //   官方源码注释：这两个码继续轮询零意义，**必须如实上抛**。
            //   旧实现把它们混进"普通失败"，日志里只看到"暂无数据"，无从排查。
            if (bizCode == "224" || bizCode == "2") {
                EventLog.warn("STATUS", "云端拒绝本次车况请求：code=$bizCode（网络繁忙/频次），本轮停止重试")
                return FetchOutcome.Rejected(bizCode)
            }
            EventLog.warn("STATUS", "车况接口业务错误：code=$bizCode，message=$msg（本轮无数据）")
            return FetchOutcome.NoData(bizCode, msg, sessionAgeMs())
        }
        val timeRaw = dd.opt("time")
        val frame = StatusFrame(
            // ★ 缺失 ⇒ **0**，不再回落当前秒（docs/56 §7）。回落等于给"没有时间戳的数据"
            //   伪造「刚刚采到」的身份；置 0 后所有消费侧都会算出巨大 age，按垃圾帧丢弃。
            timeSec = (timeRaw as? Number)?.toLong() ?: 0L,
            leftFrontDoor = dd.optInt("leftFrontDoor", -1).takeIf { it >= 0 },
            powerGear = dd.optInt("powerGear", -1).takeIf { it >= 0 },
            requestSerial = serial,
            doorLockFL = dd.optInt("leftFrontDoorLock", -1).takeIf { it >= 0 },
            vehicleState = dd.optInt("vehicleState", -1).takeIf { it >= 0 },
            speedKmh = parseSpeed(dd),
            // B-③：车机连接态/在线态原样透传（null = 该车型没上报，**绝不能把"没报"当"在线"**）
            connectState = dd.optInt("connectState", Int.MIN_VALUE)
                .takeIf { it != Int.MIN_VALUE },
            onlineState = (dd.optInt("onlineStatus", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
                ?: dd.optInt("onlineState", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }),
        )
        val allNull = frame.leftFrontDoor == null && frame.powerGear == null &&
            frame.doorLockFL == null && frame.vehicleState == null && frame.speedKmh == null
        // ★ 2026-12-05（B-③）：`code=0` 但 data 是空对象 —— 官方称之为「空壳」
        //   （114 字段全 0、onlineState=-1、时间戳 1970）。它不是帧，是"还没有数据"。
        //   旧实现把它当帧返回，于是消费侧判成"时间戳不可信 → 整帧丢弃"，日志和真故障混在一起。
        if (allNull) {
            return FetchOutcome.NoData("empty", "data 里门/锁/上电/车速全为 null（空壳帧）", sessionAgeMs())
        }
        if (frame.connectState == -1) {
            logCarOfflineThrottled(frame.onlineState)
        }
        return FetchOutcome.Frame(frame)
    }

    /**
     * 「车机离线」的限流日志（60 s 一条）。
     *
     * 【2026-12-05 11:13 勘误】原实现只要 `connectState == -1` 就写 WARN「车机离线」，
     * 但实测同一帧里 `onlineStatus = 1`（在线）—— 说明 `connectState` 更像**蓝牙链路连接态**，
     * 不是"车机在不在云上"。把"蓝牙没连"说成"车机离线"，会把人往"车端沉默"的方向带偏，
     * 而真实原因可能是别的。所以：
     *   · `onlineState == 2`（第三方口径的唯一离线值）→ WARN「车机离线」；
     *   · 其余（含 `onlineState` 缺省）→ DEBUG 如实记原值，不下结论。
     */
    private fun logCarOfflineThrottled(onlineState: Int?) {
        val now = System.currentTimeMillis()
        if (now - lastOfflineLogAt < 60_000L) return
        lastOfflineLogAt = now
        if (onlineState == 2) {
            EventLog.warn(
                "STATUS",
                "车机离线（onlineStatus=2）：云端给的是最后一次上报的冻结快照，门/锁值不代表现状",
            )
        } else {
            EventLog.debug(
                "STATUS",
                "connectState=-1 但 onlineStatus=${onlineState ?: "未上报"}：仅蓝牙链路未连，不断言车机离线",
            )
        }
    }

    /**
     * 解析车速（km/h）。`null` = 本帧没有这个字段（如 `getStatusNow` 的 66 字段座舱帧）。
     *
     * 负数一律当未知：服务端未上报时可能给 `-1` 之类的哨兵，若当成"≤2 静止"会误放行。
     */
    private fun parseSpeed(o: org.json.JSONObject): Double? {
        if (o.isNull("speed")) return null
        val v = o.optDouble("speed", Double.NaN)
        return if (v.isNaN() || v < 0.0) null else v
    }

    /**
     * remoteControl 结果：HTTP 状态 + 解密后 JSON。
     * `body == null` 表示 HTTP 非 2xx 或响应解密失败（此时用 [httpCode] 报错，0 = 网络异常）。
     */
    data class RemoteControlResult(val httpCode: Int, val body: JSONObject?)

    /**
     * remoteControl 下发（`15` §7.1；**唯一对外入口**，core 只调本方法）。
     *
     * 内层 = `buildInnerRaw(innerMap, withAppChannel = true)` —— remoteControl 是
     * 「双进」（A15：appChannel 同时进 body 与签名串），与 getStatusNow
     * （`withAppChannel = false`）相反，**不得混用**。
     * 外层 = wrapAndEncrypt(inner, serviceTime=now) → POST PATH_REMOTE_CONTROL。
     *
     * 只做「发一次 + 解密」，**不判定成功、不重试**（判定在 CommandSender，G-9）。
     *
     * @return null = 报文构造失败；否则携带 HTTP 状态与响应 JSON（可能为 null）
     */
    fun remoteControl(
        innerMap: List<Pair<String, Any?>>,
        cred: Credential,
    ): RemoteControlResult? {
        val (inner, _, _) = buildInnerRaw(innerMap, cred, withAppChannel = true) ?: return null
        val st = System.currentTimeMillis().toString()
        val payload = wrapAndEncrypt(inner, st) ?: return null
        val res = post(PATH_REMOTE_CONTROL, "{\"request\":\"$payload\"}")
            ?: return RemoteControlResult(0, null)
        val (code, body) = res
        if (code !in 200..299) {
            lastCtrlReply = "HTTP$code（非 2xx）"
            return RemoteControlResult(code, null)
        }
        // 5.0.15：把业务码留存一份给 adb 探针回显（`CmdProbe`）。生产判定仍只看 code==0，
        // 这里只是「现场能不能一眼看到云端到底回了什么」，不参与任何判定。
        lastCtrlReply = "HTTP$code/${replyText(body, cred)}"
        return RemoteControlResult(code, decryptResponse(body))
    }

    /**
     * 最近一次 `remoteControl` 的响应摘要（已脱敏、已截断）。
     *
     * 与 [lastAwakeReply] 对称。只给 `CmdProbe` 的 adb 回显用，**不参与任何判定**。
     */
    @Volatile
    var lastCtrlReply: String = ""
        private set

    // ---- 取帧会话（一次触发 + 同 serial 轮询，2026-12-05 用户拍板 A）----
    //
    // 会话状态是**进程级**的：宿主内 M1 轮询、复核、解锁等待会并存，必须共用同一个
    // serial —— 官方实测「并发触发会互相顶掉云端的 requestSerial」，各发各的等于互相作废。
    // 跨进程（蓝牙 / tsmclient / system_server）各有一份，这是架构 C 的既定边界，
    // 本轮不动（那条属于 C-③「窗口期让蓝牙侧预取暂停」，未拍板）。

    private val rtLock = Any()
    @Volatile private var rtVin: String? = null
    @Volatile private var rtSerial: String? = null
    @Volatile private var rtTriggeredAt = 0L
    @Volatile private var rtLastPollAt = 0L
    @Volatile private var rtLastTriggerTryAt = 0L
    @Volatile private var rtLastOutcome: FetchOutcome? = null
    @Volatile private var lastOfflineLogAt = 0L

    /**
     * 这个 serial 已经**采到过一份陈旧快照**，下一轮必须重新触发。
     *
     * 【依据】第三方 `qinl-car 3.26.116`（`WatchCloud.kt:3.20.38` 注释）：把同一串号连查
     * 60 次，实质只有 1 次采样 —— 云端对同一 `requestSerial` 返回的是**那一次的快照**，
     * 不会因为多问几遍就变新（他们实测 42 s 里 request 发了 0 次、result 打了 40 次，
     * 44 秒的人拉门/上车一次也没采到）。他们的修法就是「每采到一份有效快照就作废串号」。
     *
     * ★ 2026-12-08（docs/78，用户拍板）：**完全照此办理** —— 读到任何一帧（新鲜或陈旧）
     * 就作废串号；只有 `code=29` / 空壳（还没采到）时才留着它继续读。
     * 改前仅在「陈旧/无时间戳」时作废，新鲜帧反而继续复用同一串号，导致整个 TTL 窗口
     * 反复回放同一份帧（docs/61 的 10~17 s 粒度就是这么来的）。
     * 成本受 [BridgeContract.RT_TRIGGER_MIN_GAP_MS] 约束（最快 1 次/3 s）。
     */
    @Volatile private var rtNeedNewSerial = false

    /**
     * 这次「要换号」的原因（2026-12-08，docs/78）。**只用于日志**，不影响换号动作：
     * - `sampled`：读到一份新鲜帧 ⇒ 这份采样已取到，主动去要下一份（新语义）；
     * - `stale`：读到陈旧帧 / `time≤0` ⇒ 这份是废的，必须换；
     * - `ttl`：串号用满 [BridgeContract.RT_SERIAL_TTL_MS] 仍无数据（else 分支）。
     */
    @Volatile private var rtNewSerialReason = ""

    /**
     * 本进程**累计换号（重新触发）次数**（2026-12-06，`docs/67` D3 的计量依据）。
     *
     * 预热的预算里有一条「期间最多换号 3 次」，而"换号"是 `ensureSerial` 内部的动作，
     * 外层只能数这个计数器。用累计值做差，比在取帧层开定向回调简单得多。
     */
    @Volatile private var rtSerialSeq = 0

    /** 累计换号次数（跨窗口累加，调用方自己取差）。 */
    fun serialSeq(): Int = rtSerialSeq

    /** 距本次触发过去了多久（ms）；无会话返回 0。 */
    private fun sessionAgeMs(now: Long = System.currentTimeMillis()): Long =
        if (rtTriggeredAt <= 0L) 0L else (now - rtTriggeredAt).coerceAtLeast(0L)

    /**
     * 关窗/换车时清会话，让下一个窗口从新触发开始（否则会立刻复用上个窗口的旧结论）。
     * 由 `StatusPoller.stop()` 调用。
     */
    fun resetRtSession() {
        synchronized(rtLock) {
            rtVin = null
            rtSerial = null
            rtTriggeredAt = 0L
            rtLastPollAt = 0L
            rtLastOutcome = null
            rtNeedNewSerial = false
            rtNewSerialReason = ""
        }
    }

    private fun serialUsable(cred: Credential, now: Long): Boolean {
        val s = rtSerial
        return !rtNeedNewSerial && s != null && rtVin == cred.vin &&
            rtTriggeredAt > 0L && now - rtTriggeredAt <= BridgeContract.RT_SERIAL_TTL_MS
    }

    /**
     * 确保有一个可用的 `requestSerial`：**能用旧的就绝不重新触发**。
     *
     * 触发只在三种情况下发生：① 没有会话；② serial 超 [BridgeContract.RT_SERIAL_TTL_MS]；
     * ③ 换了车（VIN 变了）。触发本身串行 + 有最小间隔，失败时不会每个 tick 重打一次。
     */
    private fun ensureSerial(cred: Credential, leftMs: Long): String? {
        if (serialUsable(cred, System.currentTimeMillis())) return rtSerial
        synchronized(rtLock) {
            val now = System.currentTimeMillis()
            if (serialUsable(cred, now)) return rtSerial
            if (now - rtLastTriggerTryAt < BridgeContract.RT_TRIGGER_MIN_GAP_MS) {
                // 刚触发失败过：不重打（否则网络一断就是每 tick 一次请求风暴）
                return null
            }
            rtLastTriggerTryAt = now
            val oldSerial = rtSerial
            // 必须在清 `rtNeedNewSerial` 之前捕获：它区分「主动作废旧号」与「TTL 到点换号」
            val staleForced = rtNeedNewSerial
            val reason = if (staleForced) rtNewSerialReason else "ttl"
            val waitedMs = if (oldSerial != null) now - rtTriggeredAt else 0L
            val s = guardedStep(leftMs) { rtRequest(cred) }
            if (s == null) {
                EventLog.warn(
                    "RT_SESSION",
                    "重新触发失败" + if (oldSerial != null) "（旧 serial 已用满 ${waitedMs / 1000}s）" else "",
                )
                return null
            }
            rtVin = cred.vin
            rtSerial = s
            rtTriggeredAt = now
            rtLastPollAt = 0L
            rtLastOutcome = null
            rtNeedNewSerial = false
            rtNewSerialReason = ""
            rtSerialSeq++
            EventLog.debug(
                "RT_SESSION",
                when {
                    oldSerial == null -> "新触发 serial=…${s.takeLast(4)}（本次窗口第一帧）"
                    reason == "sampled" -> "已采到一份新鲜帧 → 作废旧号换新触发 serial=…${s.takeLast(4)}" +
                        "（现号用了 ${waitedMs}ms）"
                    reason == "stale" -> "上一份快照陈旧/无时间戳 → 换号重新触发 serial=…${s.takeLast(4)}" +
                        "（现号只用了 ${waitedMs}ms）"
                    else -> "serial 用满 ${waitedMs}ms 无新数据 → 重新触发 serial=…${s.takeLast(4)}"
                },
            )
            return s
        }
    }

    /**
     * 打一次 `vehicleRealTimeResult`（受 [BridgeContract.RT_POLL_GAP_MS] 节流，2026-12-08 起 1 s）。
     *
     * 节流不是"省流量"，是**纠错**：同一 tick 内重复调用会在同一份空壳上反复空转，
     * 还会把云端推向限流。节流期内直接交回上一次的结论
     * （[FetchOutcome.NoData] 的 `sessionAgeMs` 会重新算），调用方不会因此空转。
     *
     * 【与换号的关系】本方法**只读**，不触发上传；读到帧后由下方的「见帧即换」置
     * `rtNeedNewSerial`，真正的换号发生在下一次 `ensureSerial`（受 3 s 地板约束）。
     *
     * @param force 忽略节流（模块 App 手动"获取车况"按钮用）
     */
    private fun pollOnce(cred: Credential, leftMs: Long, force: Boolean): FetchOutcome {
        val serial = ensureSerial(cred, leftMs) ?: return FetchOutcome.Failed("trigger")
        synchronized(rtLock) {
            val now = System.currentTimeMillis()
            if (!force && rtLastPollAt > 0L && now - rtLastPollAt < BridgeContract.RT_POLL_GAP_MS) {
                val cached = rtLastOutcome
                if (cached != null) {
                    return if (cached is FetchOutcome.NoData) {
                        cached.copy(sessionAgeMs = sessionAgeMs(now))
                    } else cached
                }
            }
            val o = guardedStep(leftMs) { rtResult(cred, serial) } ?: FetchOutcome.Failed("budget")
            // ★ 2026-12-08（docs/78，用户拍板）：**拿到任何一帧都作废串号**，下轮换新触发。
            //
            // 云端对同一个 requestSerial 只回「那一次采样」的快照，不会因为多问几遍就变新
            // （第三方 qinl-car 3.26.116 实测：同一串号连查 60 次只有 1 次采样，见
            // WatchCloud.kt:698 的 3.20.38 注释）。所以「读到一帧」等于「这份采样已经取到」，
            // 必须立刻去要下一份，而不是把它留在串号里反复回放。
            //
            // 改前只在「陈旧 / time≤0」时置位，**新鲜帧反而继续复用同一串号** —— 于是整个
            // TTL 窗口（10 s）里反复读到的是同一份帧，采样密度被压在 10~17 s（docs/61）。
            // docs/78 实测：改成「见帧即换」后，40 s 拿到 5 份新鲜帧，步进 5~6 s。
            if (o is FetchOutcome.Frame) {
                val age = System.currentTimeMillis() / 1000 - o.frame.timeSec
                val stale = o.frame.timeSec <= 0L || age > BridgeContract.FRAME_MAX_AGE_POWER_SEC
                rtNeedNewSerial = true
                // 区分两种作废原因，只用于日志（换号动作本身相同）：
                //   sampled = 采到新鲜帧，主动去要下一份；stale = 拿到的是废帧/无时间戳
                rtNewSerialReason = if (stale) "stale" else "sampled"
            }
            rtLastPollAt = System.currentTimeMillis()
            rtLastOutcome = o
            return o
        }
    }

    /**
     * **纯读**（5.0.17，2026-12-06）：只用当前已有 serial 查一次结果，
     * **不触发、不换号、不作废串号、不更新节流时间**。
     *
     * 【与 `pollStatus` 的区别】`pollStatus` 走 `ensureSerial`，且 2026-12-08 起
     * 「**读到任何一帧就作废串号**」（见 `pollOnce` 的「见帧即换」）⇒ 下一发必然重新触发。
     * 那套语义是**生产取帧**要的（"这份采样取到了，去要下一份"），但它使
     * 「唤醒之后不换号到底能读到什么」这个问题**永远测不出来** —— 每次读都在换号，
     * 分不清新帧是唤醒带来的还是换号带来的。
     *
     * 本方法就是那个"只读不动"的参照。**不要在生产路径里用它取帧**：
     * serial 用满后它会一直回放同一份旧帧（第三方实测：同一串号连查 60 次只有 1 次采样）。
     */
    fun peek(cred: Credential?, budgetMs: Long = 2_500L): FetchOutcome {
        if (cred == null) return FetchOutcome.Failed("noCred")
        val s = rtSerial ?: return FetchOutcome.NoData("", "noserial", 0L)
        if (rtVin != null && rtVin != cred.vin) return FetchOutcome.NoData("", "vinChanged", 0L)
        return synchronized(rtLock) {
            guardedStep(budgetMs) { rtResult(cred, s) } ?: FetchOutcome.Failed("budget")
        }
    }

    /**
     * 取一帧车况的**完整结论**（A 的核心实现）：一次触发 + 同 serial 轮询。
     *
     * 语义：拿到帧就返回；`NoData` 表示"云端受理、车机还在推"；`Rejected` 表示云端明确拒绝
     * （调用方应停手）；`Failed` 是真故障。
     *
     * @param maxTries   最多请求次数（含首次）；受节流约束，短期内重复调用会直接复用结论
     * @param retryGapMs 两次请求的最小间隔（**≥600 ms**，绝不打成突发）
     * @param budgetMs   总时间预算；0 = 不设限
     * @param force      忽略 1.5 s 节流（手动刷新）
     */
    fun pollStatus(
        cred: Credential?,
        budgetMs: Long = 0L,
        maxTries: Int = 2,
        retryGapMs: Long = 800L,
        force: Boolean = false,
    ): FetchOutcome {
        if (cred == null) return FetchOutcome.Failed("noCred")
        val t0 = System.currentTimeMillis()
        val unlimited = budgetMs <= 0L
        fun left(): Long =
            if (unlimited) Long.MAX_VALUE else (budgetMs - (System.currentTimeMillis() - t0))

        var last: FetchOutcome = FetchOutcome.NoData("", "", sessionAgeMs())
        var i = 0
        while (i < maxTries) {
            val l = left()
            if (l <= 700L) return if (i == 0) FetchOutcome.Failed("budget") else last
            val o = pollOnce(cred, l, force && i == 0)
            when (o) {
                // 拿到帧 / 云端明确拒绝 / **云端已受理但暂无数据** —— 本轮都已有定论，立即交回。
                //
                // 【为什么 NoData 不再在本 tick 内重试】TTL 降到 2 s 后，800 ms 后重试同一个
                // serial 必然仍回空（车机推上来要 3~6 s），而且会被 RT_POLL_GAP_MS 节流挡住、
                // 直接把缓存回放一遍 —— 纯空转。空转的代价不只是白费 800 ms：tick 走的是
                // `scheduleWithFixedDelay`，单次耗时会把下一次采样整体后移，**反而拉低采样密度**
                // （2 s 的目标节奏就被拖成 2.8 s）。下个 tick 自然再来，那时串号已到点换新。
                is FetchOutcome.Frame,
                is FetchOutcome.Rejected,
                is FetchOutcome.NoData -> return o
                is FetchOutcome.Failed -> {
                    // 触发失败受 RT_TRIGGER_MIN_GAP_MS 地板约束，紧接着重试一定被挡回 null
                    // ⇒ 不 sleep，本 tick 直接收手（真网络故障下个 tick 再来）。
                    if (o.stage == "trigger") return o
                    last = o
                }
            }
            i++
            if (i < maxTries) {
                val l2 = left()
                if (l2 <= 900L) return last
                try {
                    Thread.sleep(minOf(retryGapMs, l2 - 600L).coerceAtLeast(0L))
                } catch (_: InterruptedException) {
                    return last
                }
            }
        }
        return last
    }

    /**
     * 取一帧车况（rt 两步）。**取帧层不判新鲜度** —— 2026-12-05 用户拍板「取帧用帧分离」。
     *
     * 【语义】拿到**任何一帧就返回，超龄也返回**；只有拿不到（网络/受理/业务错误）才重试。
     *
     * 【为什么不再按 age 重试】12-04 实测：车休眠时服务端要么回 `code=29 暂无车况数据`，
     * 要么反复回同一份 16.8 分钟前的快照。旧实现按 `maxAgeSec` 轮询，**600 ms 内连发
     * 3~8 次请求** —— 既拿不到新数据，又正好踩 BYD 侧的限流。超龄帧本身不是废数据
     * （`powerGear` 这类慢变量照样可信），新鲜度该由消费侧按字段判：
     * 见 `BridgeContract` 的字段级帧龄表。
     *
     * @return 最新一帧（**可能很旧**，调用方必须自行判帧龄）；`null` = 本轮确实取不到。
     *   需要区分"为什么取不到"的调用方请直接用 [pollStatus]。
     */
    fun fetchFreshStatus(
        cred: Credential,
        maxTries: Int = 2,
        retryGapMs: Long = 800L,
        budgetMs: Long = 0L,
    ): StatusFrame? =
        (pollStatus(cred, budgetMs = budgetMs, maxTries = maxTries, retryGapMs = retryGapMs)
            as? FetchOutcome.Frame)?.frame

    /**
     * 在剩余预算内执行一次 HTTP 步骤。
     *
     * - 预算耗尽（≤700ms）直接放弃，不再发请求
     * - 单步超时按预算收缩：connect ≤ 3000 且 ≤ left/3、read ≤ 5000 且 ≤ left/2
     *   （留出余量给另一步，避免第一步就把预算吃光）
     * - 不限预算时保持原行为（走 [timeouts] 的配置值）
     */
    private fun <T> guardedStep(leftMs: Long, block: () -> T): T? {
        if (leftMs == Long.MAX_VALUE) {
            return block()
        }
        if (leftMs <= 700L) {
            return null
        }
        val conn = minOf(3000L, leftMs / 3).toInt().coerceAtLeast(600)
        val read = minOf(5000L, leftMs / 2).toInt().coerceAtLeast(900)
        return withTimeout(conn, read, block)
    }

    /**
     * remoteAwakeRequest：G-4 唤醒。
     *
     * ⚠️ 2026-12-05 之前**没有任何调用点** —— `StatusPoller.WatchClient.awake()` 里只有一行
     * 假日志。今天接上了，所以这里必须把 HTTP 结果如实写出来，否则又一次"看不见它有没有发生"。
     *
     * ⭐ **5.0.14 报文形态修正（同日实测）**：原先用 [buildInner]（`commandType` 全家），
     * 实测**永远**回 `code=226 网络繁忙`（HTTP 200，极易被当成"已受理"）。同一时刻三形态对照：
     *
     * | 形态 | 内层 | 结果 |
     * |---|---|---|
     * | A | `commandType` 全家 + appChannel | `code=226 网络繁忙` |
     * | B | `{vin}` 单字段，**不带** appChannel | `code=9003 需要校验账号合法性` |
     * | C | `{vin}` 单字段，**带** appChannel | `code=0 success` + `respondData` |
     *
     * 第三方车控 SDK（`WatchApiClient.remoteAwake(vin)` → `loginBody({vin})` →
     * `bodyParams(..., withIdentity=true, withAppChannel=false)`）的真实形态就是 C：
     * `loginBody` 的 `withIdentity=true` 分支**始终**把 appChannel 写进签名串与 body，
     * 第二个参数只管「无 identity 时是否补 appChannel」。所以 C 才是对的。
     *
     * 「建错形态也回 HTTP 200」是这个接口最大的坑：只看 HTTP 码会一路以为唤醒在生效。
     */
    fun awake(cred: Credential?): Boolean {
        if (cred == null) return false
        val (inner, _, _) = buildInnerRaw(listOf("vin" to cred.vin), cred, withAppChannel = true)
            ?: run {
                EventLog.warn("AWAKE", "唤醒请求报文构造失败")
                return false
            }
        val st = (System.currentTimeMillis() / 1000).toString()
        val payload = wrapAndEncrypt(inner, st) ?: run {
            EventLog.warn("AWAKE", "唤醒请求外层包装失败（白盒表未就绪？）")
            return false
        }
        val res = post(PATH_AWAKE, "{\"request\":\"$payload\"}") ?: run {
            EventLog.warn("AWAKE", "唤醒请求发送失败/超时")
            return false
        }
        val (code, body) = res
        val ok = code in 200..299
        // 5.0.12：把响应体也解出来 —— HTTP 200 只代表「云受理」，与业务码无关。
        val reply = replyText(body, cred)
        lastAwakeReply = reply
        EventLog.info("AWAKE", "remoteAwakeRequest → HTTP $code 响应=$reply")
        return ok
    }

    /**
     * 最近一次唤醒响应（解密后的摘要，已脱敏、已截断）。给 `wake` 探针回显用。
     *
     * 生产路径（`StatusPoller`）不看它，只靠日志；探针要一行 stdout 就能看到，才方便现场判读。
     */
    @Volatile
    var lastAwakeReply: String = ""
        private set

    /**
     * 响应体 → 可读摘要。
     *
     * 车云全接口同一个信封（`{code, response:"F…", message}`），所以先试 [decryptResponse]；
     * 解不开就退回原始 body（服务端偶尔直接回明文错误 JSON，或信封格式变了）。
     * 两种都过一遍 [maskReply]，避免把 vin/token/sign 这类凭据写进日志。
     *
     * 若解密后的 JSON 带 `respondData`（十六进制密文，AES-256-CBC / key=`encryToken` / IV 全零，
     * 与第三方 SDK `WatchCipher.aes256CbcDecryptBase64Key` 逐字同口径），再解一层附在末尾。
     */
    private fun replyText(body: String, cred: Credential? = null): String {
        if (body.isBlank()) return "(空body)"
        val decoded = decryptResponse(body)
        val txt = if (decoded != null) decoded.toString() else {
            try {
                JSONObject(body).toString()
            } catch (_: Throwable) {
                body
            }
        }
        val masked = maskReply(txt)
        val withInner = if (decoded != null && cred != null) {
            val rd = decoded.optString("respondData", "")
            val clear = if (rd.isEmpty()) null else try {
                String(InnerCipher.aes256CbcDecrypt(rd, InnerCipher.deriveKey(cred.encryToken)),
                    StandardCharsets.UTF_8)
            } catch (_: Throwable) {
                null
            }
            if (clear == null) masked else "$masked respondData明文=${maskReply(clear).take(300)}"
        } else {
            masked
        }
        return if (withInner.length > 700) withInner.take(700) + "…(共${withInner.length}B)" else withInner
    }

    /** 把响应里可能回显的凭据字段打成 `***`（日志只在本地，但仍按凭据对待）。 */
    private fun maskReply(s: String): String {
        val keys = listOf(
            "vin", "signToken", "encryToken", "passWord", "watchImei",
            "identifier", "encryData", "sign", "token", "password",
        )
        var out = s
        for (k in keys) {
            out = out.replace(Regex("\"$k\"\\s*:\\s*\"[^\"]*\""), "\"$k\":\"***\"")
        }
        return out
    }

    /**
     * **唤醒报文形态对照实验**（5.0.13，2026-12-05 23:1x）。
     *
     * 背景：`awake()` 用 [buildInner]（`commandType` 全家 + `commandPwd` + `controlParamsMap`
     * + `source`），实测每次都是 HTTP 200 但业务 `code=226 网络繁忙`。而同一路径族
     * （`/watch/control/rc/` 前缀）的 `getStatusNow` 实测**内层只能是 `{vin}` 单字段**，
     * 「塞 commandType 全家必 226」（`WatchRequest.buildInnerRaw` KDoc，2026-11-08 实测）。
     * 所以 226 有两种可能，必须一次对照分清：
     *   ① 服务端限流/车叫不醒（与报文无关）；
     *   ② 我们把 awake 的报文形态写错了（与 getStatusNow 同样的坑）。
     *
     * @param vinOnly `true` = 走 `{vin}` 单字段形态（与 getStatusNow 同款，`appChannel` 也不带）
     * @return 解密后的响应摘要；网络/解密失败返回 `fail:原因`
     */
    fun awakeProbe(cred: Credential?, vinOnly: Boolean, withAppChannel: Boolean = true): String {
        if (cred == null) return "fail:noCred"
        val built: String? = if (vinOnly) {
            buildInnerRaw(listOf("vin" to cred.vin), cred, withAppChannel = withAppChannel)?.first
        } else {
            buildInner("remoteAwakeRequest", cred, withAppChannel = withAppChannel)?.first
        }
        val inner = built ?: return "fail:build"
        val st = (System.currentTimeMillis() / 1000).toString()
        val payload = wrapAndEncrypt(inner, st) ?: return "fail:wrap"
        val res = post(PATH_AWAKE, "{\"request\":\"$payload\"}") ?: return "fail:net"
        val code = res.first
        return "HTTP$code/${replyText(res.second, cred)}"
    }
}

