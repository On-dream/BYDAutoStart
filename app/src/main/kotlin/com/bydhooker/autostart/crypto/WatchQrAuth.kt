package com.bydhooker.autostart.crypto

import com.bydhooker.autostart.ble.KeyMaterial
import com.bydhooker.autostart.core.EventLog
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64

/**
 * 扫码授权三接口（`15` §7.2 #1–#3；T05 授权部分前移，2026-11-08 用户拍板）。
 *
 * **逐字复刻 E 路线实测实现**（`research/车控逆向/E-路线/evidence/v3/v3_qr_v2.py`，
 * 2026-11-08 02:02 真机打通授权；路径与 body 形态见 `evidence/v2/probe-qr-raw.log`
 * 抓包 + `E-A2-扫码获取token流程还原.md` §A2.9.6）。授权前无 token →
 * **签名与内层 AES 的 key 均为 watchImei 字符串**（与 token 阶段的
 * encryToken/signToken 不同源，勿混用）。
 *
 * 实测铁律（E-A2.9，违反即 226/61/500）：
 * - getToken 的 appChannel **必须同时进 body 与签名串**（缺一 → 226）；
 * - appChannel 从 getQRCodeStatus 响应 `data.appChannel` 取（确认后出现）；
 * - codeStatus：10000 待扫码 / 20000 已扫码 / **30000 确认中=唯一可换窗口** /
 *   40000 已授权（uuid 已消费，换必 61）；
 * - 成功判据 = getToken 响应 `data.signToken` 非空（A2.9.3）。
 */
object WatchQrAuth {

    private const val P_CREATE = "/watch/watchApp/login/watchLogin/createQrCode"
    private const val P_STATUS = "/watch/watchApp/login/watchLogin/getQRCodeStatus"
    private const val P_TOKEN = "/watch/watchApp/login/watchLogin/getToken"
    private const val P_VEHICLE_INFO = "/watch/watchApp/login/watchLogin/getVehicleInfo"

    /** 二维码内容前缀（E-A2.1【实测】官方 App 可识别）。 */
    const val QR_PREFIX = "watchQRCode://yangwang=SEC_PRE"

    /** 授权阶段 watchAppVersion（抓包实测 "470"；与 token 阶段 APP_VERSION=570 不同源）。 */
    private const val WATCH_APP_VERSION = "470"

    /** 单轮出码窗口（E-A2.1 ROUND_SECS=110）。 */
    const val ROUND_SECS = 110L

    /** 轮询间隔（E-A2.1 POLL_MS=2500）。 */
    private const val POLL_MS = 2500L

    /** 自建 watchImei = b64(32 随机字节)（E-A2.9.2【实测】可自建、不顶掉车控 App 授权）。 */
    fun newWatchImei(): String {
        val b = ByteArray(32)
        SecureRandom().nextBytes(b)
        return Base64.getEncoder().encodeToString(b)
    }

    /** 授权阶段签名：sign 串 = sortKv(entries) + "password=" + wi，HMAC key = wi。 */
    private fun authSign(entries: List<Pair<String, Any?>>, wi: String): String =
        InnerCipher.hmacSha256(InnerCipher.sortKv(entries) + "password=" + wi, wi)

    /** 授权阶段内层 AES：key = b64d(watchImei)（44 字符 b64 → 恰 32 字节）。 */
    private fun authEncryptHex(plain: String, wi: String): String =
        InnerCipher.aes256CbcEncrypt(plain.toByteArray(StandardCharsets.UTF_8), InnerCipher.deriveKey(wi))

    /** 统一发送（v3_qr.py send_raw 逐字口径）：
     *  - 外层 serviceTime = **毫秒**（v3_qr.py:60；秒是未实测的错误口径）；
     *  - 响应 = `{code, response:"F…", message}` JSON 包装，信封在 response 字段；
     *  - respondData（AES-256-CBC key=watchImei）二次解出 data。 */
    private fun send(path: String, innerJson: String, wi: String): JSONObject? {
        val st = System.currentTimeMillis().toString()
        val payload = WatchRequest.wrapAndEncrypt(innerJson, st) ?: return null
        // HTTP body 用 py_value 风格（`": "` 带空格）——v3_qr.py send_raw 实测口径
        val reqBody = InnerCipher.watchPyValue(listOf("request" to payload))
        val (code, body) = WatchRequest.post(path, reqBody) ?: return null
        if (code !in 200..299) {
            EventLog.warn("AUTH_NET", "$path HTTP $code")
            return null
        }
        val obj = try {
            JSONObject(body)
        } catch (_: Throwable) {
            null
        }
        val env = if (obj != null && obj.has("response")) obj.optString("response") else body
        val inner = WatchRequest.decryptResponse(env)
        if (inner == null) {
            // 明码授权范围：落响应原文前 160 字符定位格式差异（仅本地）
            EventLog.error("AUTH_NET", "$path 解密失败 HTTP=$code body[:160]=${body.take(160)}")
            return null
        }
        val rd = inner.optString("respondData", "")
        if (rd.isNotEmpty()) {
            try {
                val plain = InnerCipher.aes256CbcDecrypt(rd, InnerCipher.deriveKey(wi))
                inner.put("data", JSONObject(String(plain, StandardCharsets.UTF_8)))
            } catch (t: Throwable) {
                EventLog.warn("AUTH_NET", "$path respondData 解密失败：${t.javaClass.simpleName}")
            }
        }
        return inner
    }

    /**
     * createQrCode：body 为**明文字段**（无 encryData——抓包实证），
     * 返回 96 hex uuid；失败返回 null。
     */
    fun createQr(wi: String): String? {
        val ts = System.currentTimeMillis().toString()
        val body = arrayListOf(
            "watchImei" to wi,
            "watchModel" to "WATCH",
            "watchBrand" to "byd",
            "watchName" to "WATCH",
            "reqTimestamp" to ts,
            "watchAppVersion" to WATCH_APP_VERSION,
            "watchOs" to "ANDROID",
        )
        val sign = authSign(body, wi)
        body.add("sign" to sign)
        val json = send(P_CREATE, InnerCipher.watchPyValue(body), wi) ?: return null
        val uuid = json.optJSONObject("data")?.optString("uuid")?.takeIf { it.isNotEmpty() }
        if (uuid == null) {
            EventLog.warn("AUTH", "createQrCode 无 uuid：code=${json.opt("code")} msg=${json.opt("message")}")
        }
        return uuid
    }

    data class Status(val codeStatus: Int, val appChannel: String?)

    /**
     * getQRCodeStatus：encryData 只包 `{uuid}`（key=watchImei）；签名串无 appChannel。
     */
    fun qrCodeStatus(uuid: String, wi: String): Status? {
        val ts = System.currentTimeMillis().toString()
        val encry = authEncryptHex(InnerCipher.watchPyValue(listOf("uuid" to uuid)), wi)
        val sign = authSign(listOf("uuid" to uuid, "watchImei" to wi, "reqTimestamp" to ts), wi)
        val body = listOf(
            "encryData" to encry,
            "reqTimestamp" to ts,
            "watchImei" to wi,
            "sign" to sign,
        )
        val json = send(P_STATUS, InnerCipher.watchPyValue(body), wi) ?: return null
        val d = json.optJSONObject("data") ?: return null
        val cs = (d.opt("codeStatus") as? Number)?.toInt() ?: d.optInt("codeStatus", -1)
        return Status(cs, d.optString("appChannel", "").takeIf { it.isNotEmpty() })
    }

    /**
     * getToken：appChannel 双进（body + 签名串；A15 同源铁律）。appChannel 未知时
     * 不带（v3_qr_v2 实测口径：appChannel=null 的轮次不加）。
     * 返回 token 响应 data 节点（signToken/encryToken/passWord/identifier/objective/…），
     * 未成功返回 null。
     */
    fun getToken(uuid: String, wi: String, appChannel: String?): JSONObject? {
        val ts = System.currentTimeMillis().toString()
        val encry = authEncryptHex(InnerCipher.watchPyValue(listOf("uuid" to uuid)), wi)
        val signed = arrayListOf(
            "uuid" to uuid,
            "watchImei" to wi,
            "reqTimestamp" to ts,
        )
        val body = arrayListOf(
            "encryData" to encry,
            "reqTimestamp" to ts,
            "watchImei" to wi,
        )
        if (appChannel != null) {
            signed.add("appChannel" to appChannel)
        }
        val sign = authSign(signed, wi)
        body.add("sign" to sign)
        if (appChannel != null) {
            body.add("appChannel" to appChannel)
        }
        val json = send(P_TOKEN, InnerCipher.watchPyValue(body), wi) ?: return null
        val d = json.optJSONObject("data") ?: return null
        // 成功判据 = signToken 非空（E-A2.9.3；codeStatus 语义不作门槛）
        return if (d.optString("signToken", "").isNotEmpty()) d else null
    }

    /**
     * getVehicleInfo（token 后；v3_verify_token.send / v3_keymaterial.py 实测口径）：
     * 内层 = {appVersion, softType, terminalType} + identity 5 字段；
     * respondData 用 **encryToken** 解（v3_verify_token.py:82——与 watchLogin 族
     * 的 watchImei key 不同源！）。返回 data 节点（含 vehicleInfo.vehicleBasic）。
     */
    fun getVehicleInfo(
        encryToken: String,
        signToken: String,
        wi: String,
        identifier: String,
        identifierType: String,
        vin: String,
        vehicleBrand: String,
        appChannel: String,
    ): JSONObject? {
        val tmpCred = com.bydhooker.autostart.model.Credential(
            watchImei = wi, signToken = signToken, encryToken = encryToken,
            passWord = "", vin = vin, identifier = identifier,
            identifierType = identifierType, vehicleBrand = vehicleBrand,
            appChannel = appChannel, autoType = null, tboxVersion = null,
            acquireTokenTimestamp = 0L,
        )
        // v3_keymaterial.py（**成功取到车型/车牌**）实测口径：identity 5 字段含
        // appChannel 且双进 body + 签名串（v3_build.build_inner:167-174：
        // out.update(identity) + signed.update(identity)）。车控 App vehicleInfo()
        // 同样带 appChannel。22:22「带则 226」是把 remoteControl 接口 E-A2.8 铁律
        // 误用到本接口，与跑通 python 直接矛盾 → 改回 true。
        EventLog.info("AUTH",
            "getVehicleInfo appChannel=" + (if (appChannel.isNotEmpty() && appChannel != "99") "有值" else "空/兜底") + " withAppChannel=true")
        val (inner, _, _) = WatchRequest.buildInnerRaw(
            listOf(
                "appVersion" to "570",
                "softType" to "0",
                "terminalType" to "0",
            ),
            tmpCred,
            withAppChannel = true,
        ) ?: return null
        val json = send(P_VEHICLE_INFO, inner, wi) ?: return null
        val rd = json.optString("respondData", "")
        if (rd.isEmpty()) {
            // 明码授权范围：落业务响应定位（仅本地）
            EventLog.warn("AUTH", "vehicleInfo 无 respondData：code=" + json.opt("code")
                + " msg=" + json.opt("message") + " keys=" + json.keys().asSequence().toList())
            return null
        }
        return try {
            JSONObject(String(
                InnerCipher.aes256CbcDecrypt(rd, InnerCipher.deriveKey(encryToken)),
                StandardCharsets.UTF_8))
        } catch (t: Throwable) {
            EventLog.warn("AUTH", "vehicleInfo respondData 解密失败：" + t.javaClass.simpleName)
            null
        }
    }

    // ───────────── 钥匙材料（getWatchBlueInfo） ─────────────

    /**
     * 手表域下的材料路径候选（官方是**逐条试**出来的，见 qinl `DK_PATHS`）。
     *
     * 为什么必须列多条：qinl 实测 `/discern/...` 在主域下回 `code=2 网络繁忙`
     * （= 该前缀下没有这个服务），换前缀才通。我们走的是**手表域名**（有手表 token），
     * 所以候选都以 `/watch/` 开头；哪条通就用哪条，并把命中的那条记进日志。
     */
    private val P_BTKEY_CANDIDATES = listOf(
        "/watch/discern/bluetooth/getWatchBlueInfo",
        "/watch/vehicle/discern/bluetooth/getWatchBlueInfo",
        "/watch/app/discern/bluetooth/getWatchBlueInfo",
    )

    /**
     * 取蓝牙钥匙材料。
     *
     * ⚠ 这是本方案里**唯一靠"试"的接口**：请求体字段与签名口径没有文档（qinl 只在主域
     * 用普通登录会话调过），所以这里沿用已经跑通的 `getVehicleInfo` 同一套内层构造，
     * 并按候选路径逐条试。**失败必须把 code/message 原样写进日志** ——
     * 否则在车库里只能看到"取材料失败"，无从判断是路径不对还是字段不对。
     *
     * 返回的 `note` 一定要往日志里写：材料"能用但可疑"（缺 keyNo/缺 MAC）时，
     * 现场的失败形态和"没有材料"完全一样。
     */
    fun fetchKeyMaterial(
        encryToken: String,
        signToken: String,
        wi: String,
        identifier: String,
        identifierType: String,
        vin: String,
        vehicleBrand: String,
        appChannel: String,
    ): KeyMaterial.Result {
        val tmpCred = com.bydhooker.autostart.model.Credential(
            watchImei = wi, signToken = signToken, encryToken = encryToken,
            passWord = "", vin = vin, identifier = identifier,
            identifierType = identifierType, vehicleBrand = vehicleBrand,
            appChannel = appChannel, autoType = null, tboxVersion = null,
            acquireTokenTimestamp = 0L,
        )
        val inner = try {
            val (s, _, _) = WatchRequest.buildInnerRaw(
                listOf(
                    "appVersion" to "570",
                    "softType" to "0",
                    "terminalType" to "0",
                ),
                tmpCred,
                withAppChannel = true,
            ) ?: return KeyMaterial.Result(null, "内层构造失败（凭据不全）")
            s
        } catch (t: Throwable) {
            return KeyMaterial.Result(null, "内层构造异常：${t.javaClass.simpleName}")
        }

        var lastNote = "所有候选路径都没通"
        for (path in P_BTKEY_CANDIDATES) {
            val json = send(path, inner, wi) ?: run {
                EventLog.warn("AUTH_BTKEY", "$path 请求/解密失败")
                lastNote = "$path 请求失败（网络或信封解密）"
                null
            } ?: continue

            val code = json.opt("code")
            // ★ 6.0.0（2026-12-10 实车日志）：这个端点同时给两份数据 ——
            //   ① 明文 `data`：精简版，只有 21 个状态字段，**没有 dk**（实车已证）；
            //   ② 加密 `respondData`：完整材料。`send()` 里用 **wi** 派生 key 解它，
            //      实车必报 BadPaddingException（口径不对）；用 **encryToken** 才可能解开。
            //   所以这里先按 encryToken 试完整份，解不开再退回明文那份（legacy 材料够用）。
            val full = decryptRespond(json, encryToken)
            val plain = decryptDataField(json, encryToken)
            val dataObj = full ?: plain
            if (dataObj == null) {
                EventLog.warn(
                    "AUTH_BTKEY",
                    "$path 无 data|code=$code msg=${json.opt("message")} keys=${json.keys().asSequence().toList()}"
                )
                lastNote = "$path 回 code=$code，无 data（可能路径不对或需主域会话）"
                continue
            }
            val src = if (full != null) "respondData(encryToken)" else "data(明文)"

            // ★ 6.0.0：材料**成功**时也要把字段名记下来。
            //   原因：legacy 握手要 uid11（11 位车主手机号），而这份材料里到底有没有这个字段，
            //   目前只有"我们映射的几个 key"这一层信息 —— 映射不到就只能说"没有"，无法区分
            //   "云端真没给"与"我们没找对字段名"。把 key 全列出来，这两者一次就能分辨。
            val allKeys = dataObj.keys().asSequence().toList()
            val phoneLike = allKeys.filter {
                it.contains("phone", true) || it.contains("mobile", true) ||
                    it.contains("userName", true) || it.contains("account", true)
            }

            // ★ 2026-12-10（qinl 3.16.19 phoneCandsOf 移植）：键直取落空时对响应全文
            //   正则抓 11 位号作 uid11 兜底 —— qinl 原话「纯扫码即可拿到 uid11、
            //   不需要用户输入任何信息」靠的就是这条。
            val result = KeyMaterial.from(
                { key -> deepFind(dataObj, key) },
                dataObj.toString(),
            )
            val m = result.material
            // ★ 2026-12-10（qinl 扫码线实证 + 车机 code=40 实车）：getWatchBlueInfo 的 21 个
            //   字段里**没有**手机号（实车 phoneLike=[]）。车机认的 uid11（车主号）挂在
            //   **getVehicleInfo** 的 vehicleInfo/vehicleBasic 里（qinl PHONE_KEYS：
            //   shared_bt_phone 是实测真名）。车机 isUserInfoAuthPass=40 = 不认这个号，
            //   所以这里必须去车辆信息里把真号挖出来，而不是拿登录手机号兜底。
            var viNote = ""
            if (m != null && m.phone == null) {
                try {
                    val vi = getVehicleInfo(
                        encryToken, signToken, wi, identifier, identifierType,
                        vin, vehicleBrand, appChannel,
                    )
                    if (vi == null) {
                        viNote = "|vehicleInfo 未取到"
                    } else {
                        val viRes = KeyMaterial.from({ k -> deepFind(vi, k) }, vi.toString())
                        val viPhone = viRes.material?.phone
                        if (viPhone != null) {
                            val merged = KeyMaterial(
                                family = m.family, dkHex = m.dkHex, keyNo = m.keyNo,
                                btMac = m.btMac, pwd = m.pwd, proto = m.proto,
                                protoState = m.protoState, authNumber = m.authNumber,
                                phone = viPhone, raw = m.raw,
                            )
                            EventLog.info(
                                "AUTH_BTKEY",
                                "uid11 取自 vehicleInfo|" + viPhone.take(3) + "****" + viPhone.takeLast(4) +
                                    "|keys=" + vi.keys().asSequence().toList()
                            )
                            return KeyMaterial.Result(merged, result.note + "|uid11←vehicleInfo")
                        }
                        viNote = "|vehicleInfo 无手机号(keys=" + vi.keys().asSequence().toList() + ")"
                    }
                } catch (t: Throwable) {
                    viNote = "|vehicleInfo 异常：" + t.javaClass.simpleName
                }
            }
            EventLog.info(
                "AUTH_BTKEY",
                "$path 命中|来源=$src|" + (m?.toString() ?: "字段全空") + "|note=" + result.note + viNote
            )
            EventLog.info(
                "AUTH_BTKEY",
                "$path 字段|keys=$allKeys|类手机号字段=$phoneLike"
            )
            if (m != null && m.valid) {
                return KeyMaterial.Result(m, result.note)
            }
            // 命中路径但材料不合格：把这棵树的顶层键记下来，下次就知道该去哪一层找
            lastNote = "$path 回 data 但材料不完整（${m?.missing ?: "无字段"}）" +
                "|来源=$src|keys=${dataObj.keys().asSequence().toList()}"
            EventLog.warn("AUTH_BTKEY", lastNote)
        }
        return KeyMaterial.Result(null, lastNote)
    }

    /**
     * 用 `encryToken` 解 `respondData`（完整材料）。解不开返回 null，绝不抛。
     *
     * 为什么不复用 [send] 的结果：`send()` 用 **wi** 派生 key，实车对 getWatchBlueInfo
     * 恒定 BadPaddingException（2026-12-10 日志）。两个 key 只能都试，试出来的结果
     * 才决定"有没有 dk"这个事实 —— 而它直接决定走 DK 还是 legacy。
     */
    private fun decryptRespond(json: JSONObject, encryToken: String): JSONObject? {
        val rd = json.optString("respondData", "")
        if (rd.isEmpty()) return null
        return try {
            val plain = InnerCipher.aes256CbcDecrypt(rd, InnerCipher.deriveKey(encryToken))
            JSONObject(String(plain, StandardCharsets.UTF_8))
        } catch (_: Throwable) {
            null
        }
    }

    /** 取 `data`：优先用 [send] 已解出的，其次按 `encryToken` 解 `respondData`（同 getVehicleInfo）。 */
    private fun decryptDataField(json: JSONObject, encryToken: String): JSONObject? {
        (json.opt("data") as? JSONObject)?.let { return it }
        val rd = json.optString("respondData", "")
        if (rd.isEmpty()) return null
        return try {
            JSONObject(
                String(
                    InnerCipher.aes256CbcDecrypt(rd, InnerCipher.deriveKey(encryToken)),
                    StandardCharsets.UTF_8,
                )
            )
        } catch (t: Throwable) {
            EventLog.warn("AUTH_BTKEY", "respondData 解密失败：" + t.javaClass.simpleName)
            null
        }
    }

    /** 深度优先找 key（keymaterial.json 层级不定，vehicleBasic 包装层不假设）。 */
    fun deepFind(obj: Any?, key: String): String? {
        when (obj) {
            is JSONObject -> {
                val it = obj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = obj.opt(k)
                    if (k == key && v !is JSONObject && v !is org.json.JSONArray) {
                        return v?.toString()
                    }
                    deepFind(v, key)?.let { return it }
                }
            }
            is org.json.JSONArray -> {
                for (i in 0 until obj.length()) deepFind(obj.opt(i), key)?.let { return it }
            }
        }
        return null
    }
}
