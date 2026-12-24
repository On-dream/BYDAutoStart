package com.bydhooker.autostart.ble

/**
 * 蓝牙钥匙材料（云端 `getWatchBlueInfo` 下发）。
 *
 * 【6.0.0 修正：这不是"只有 dk"的世界】
 * 实车日志（2026-12-10 00:40）证明该端点返回的是**状态+凭据混合体**，21 个字段里
 * `dk` 一个都没有，真实可用的是：
 * ```
 * blueToothPassword          设备级蓝牙密码（legacy 族的 pwd14，同车同一把）
 * bluetoothMacAddress        车机真身 MAC
 * authBluetoothProtocol      协议族号
 * authBluetoothProtocolState 协议族状态
 * empowerBluetoothKeyNo      授权钥匙号（AppRnd 帧里那个字节）
 * authNumberKey              授权号（uid11 候选）
 * bluetoothKeySwitch / empowerBluetooth / bluetoothAvaliableState 等：开通状态
 * ```
 * qinl 3.15.24 起**整段删除了"向云端取 dk"**（注释：统一走老钥匙后不需要 dk；
 * 授权账户取 dk 必回 `240 需要车主认证`）。所以这里必须能表达"没有 dk 但材料可用"。
 *
 * 为什么仍要严校验：材料错了**不会报错**。pwd 少一位、keyNo 认错、MAC 带冒号，
 * 现象都是同一条 ——"认证没反应"，和信号差、车机没醒完全同形。
 * 原则不变：**能判死的当场判死，判不死的显式标出来**。
 */
class KeyMaterial(
    /** 族别：决定后面用哪套认证流程。 */
    val family: Family,
    /** 会话密钥种子，32 位 hex。legacy 族为 null（云端不给）。 */
    val dkHex: String?,
    /** 钥匙序号（AppRnd 帧里那一个字节）。 */
    val keyNo: Int,
    /** 车机真身 MAC（12 位大写，无分隔）。可能为空：当次材料没带。 */
    val btMac: String?,
    /** 设备级蓝牙密码（legacy 族的 pwd14）。DK 族用不到但一起存。 */
    val pwd: String?,
    /** 协议族号（`authBluetoothProtocol`）；null = 云端没给。 */
    val proto: Int?,
    /** 协议族状态（`authBluetoothProtocolState`）；null = 云端没给。 */
    val protoState: Int?,
    /** 授权号（`authNumberKey`，uid11 候选）。 */
    val authNumber: String? = null,
    /**
     * 车主手机号（11 位）—— legacy 握手的 uid11。
     *
     * 与 [authNumber] 的关系：两者都是"账号标识"，但**只有 11 位数字**才能喂给
     * `createUserIdFrame`（实测传 "0" 返回 null）。所以这里只收 11 位数字，
     * 其余形态一律留给 [authNumber]。
     */
    val phone: String? = null,
    /** 原始字段快照（排障用；不要往 UI 上贴）。 */
    val raw: String = "",
    /**
     * pwd 的形态判定（"hex28(原样)" / "hex28(已归一)" / "b64→hex28" / "原样(非hex)" / "无"）。
     *
     * ★ 2026-12-10：**控车不执行的最可能原因**。qinl 喂给 so 的 pwd 是
     * `hexOf(pwd14)` —— 14 字节转**小写** hex（28 字符）。而我们从云端直接拿
     * `blueToothPassword` 原文。若云端给的是大写 hex / base64 / 别的形态，
     * so 解析出的密钥就和车机端不一致：
     *   · 认证仍能通过（车机只验 uid，qinl 实测 code 只由账户类型决定）；
     *   · 但控车帧解不开 → 车机"受理（结构合法）但不执行" → 车一动不动。
     * 所以这里统一规范化，并把形态落进日志/导出。
     */
    val pwdForm: String = "",
) {

    enum class Family {
        /** 有合法 dk：走软件手表算法（SHA256(dk‖carRnd‖appRnd) → CMAC4 + AES-128）。 */
        DK,

        /** 无 dk，但有 pwd：走 legacy 握手（uid11 + pwd14 + KA/版本帧）。 */
        LEGACY,

        /** 什么都没有：不能认证。 */
        UNKNOWN,
    }

    /**
     * 能不能拿去认证。
     *
     * 注意 legacy 的判定**只要求 pwd**：uid11（车主手机号）走另一条路取
     * （云端车辆列表/车主号挖掘），不在这份响应里 —— 那是 legacy 会话开工前再补的，
     * 不该让"材料是否就绪"这个绿灯依赖它，否则绿灯永远点不亮。
     */
    val valid: Boolean
        get() = when (family) {
            Family.DK -> dkHex != null && dkHex.length == 32 && dkHex.all { it.isHexDigit() }
            Family.LEGACY -> !pwd.isNullOrEmpty()
            Family.UNKNOWN -> false
        }

    /** 缺什么（给人看的一句话；空串 = 齐了）。 */
    val missing: String
        get() = when {
            valid -> ""
            family == Family.DK -> "dk 长度 ${dkHex?.length ?: 0}（应为 32）"
            family == Family.LEGACY -> "缺 blueToothPassword"
            else -> "既没有 dk 也没有 blueToothPassword（该账号可能未开通蓝牙钥匙）"
        }

    override fun toString(): String = buildString {
        append("族=").append(
            when (family) {
                Family.DK -> "DK"
                Family.LEGACY -> "legacy"
                Family.UNKNOWN -> "未知"
            }
        )
        append(" keyNo=").append(keyNo)
        append(" mac=").append(btMac ?: "-")
        append(" proto=").append(proto?.toString() ?: "-")
        append("/").append(protoState?.toString() ?: "-")
        append(" dk=").append(dkHex?.let { "有(${it.length})" } ?: "-")
        append(" pwd=").append(if (pwd.isNullOrEmpty()) "-" else "有(${pwd.length}," + pwdForm + ")")
    }

    /** 换行符。用 \u000A 而不是 '\n'：这个文件的转义被工具链改写过一次，
     *  字面量最不容易再被吃掉。 */
    private val NL: Char = '\u000A'

    private fun Char.isHexDigit(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /** 结果包一层：材料可能"能用但带警告"，调用方要把警告写进日志。 */
    class Result(val material: KeyMaterial?, val note: String) {
        val ok: Boolean get() = material != null
    }

    // ───────────── 序列化（跨进程只传这一份，避免到处加键） ─────────────

    fun toText(): String = buildString {
        append("version=1").append(NL)
        append("family=").append(family.name).append(NL)
        if (dkHex != null) append("dk=").append(dkHex).append(NL)
        append("keyNo=").append(keyNo).append(NL)
        if (btMac != null) append("mac=").append(btMac).append(NL)
        if (!pwd.isNullOrEmpty()) append("pwd=").append(pwd).append(NL)
        if (proto != null) append("proto=").append(proto).append(NL)
        if (protoState != null) append("protoState=").append(protoState).append(NL)
        if (!authNumber.isNullOrEmpty()) append("authNumber=").append(authNumber).append(NL)
        if (!phone.isNullOrEmpty()) append("phone=").append(phone).append(NL)
    }

    companion object {
        /** 全文正则抓号（qinl phoneCandsOf 同款）：1 开头的 11 位数字。
         *  前后不能是数字，避免从 32hex 的 dk / 28hex 的 pwd 里切出假号。 */
        private val PHONE_RE = Regex("(?<![0-9a-fA-F])1[0-9]{10}(?![0-9a-fA-F])")

        /**
         * 可能的"车主手机号"字段名。
         * ★ 2026-12-10 对齐 qinl 源码 3.16.19（PHONE_KEYS，键名顺序即优先级，
         * deepStr 取第一个命中）—— qinl 注释原文：「shared_bt_phone 是实测真名」。
         * 3.14.162 历史教训：键名被压缩成 phoneNumber 优先后号源全断，uid11 退化
         * superId 切片 → 车机 code=40 恒拒。
         */
        private val PHONE_KEYS = listOf(
            "shared_bt_phone", "phone", "mobile", "phoneNo", "userPhone", "mobilePhone",
            "bluetoothPhone", "btPhone", "account", "username", "phoneNumber",
            "telephone", "userMobile", "ownerPhone", "bindPhone",
        )


        /**
         * 从"字段查找器"构造材料。**不依赖 JSON 库**，这样规则能在 JVM 里回归。
         *
         * @param lookup 给字段名，返回该字段的原始字符串（找不到返回 null）。
         *               生产侧接 `WatchQrAuth.deepFind`，测试侧接一个 Map。
         * @param rawText 响应**全文**（可选）。qinl 3.16.19 phoneCandsOf 的移植：
         *               键直取落空时，对全文正则抓 `1\d{10}` 作 uid11 兜底 ——
         *               qinl 注释原文：「纯扫码即可拿到 uid11、不需要用户输入任何信息」
         *               靠的就是这条；PHONE_KEYS 键名一旦对不上，号源就全断。
         */
        fun from(lookup: (String) -> String?, rawText: String? = null): Result {
            val rawDk = lookup("dk")?.trim()
            val dk = rawDk?.let { normalizeHex(it, 32) }
            val pwdRaw = (lookup("blueToothPassword") ?: lookup("pwd"))
                ?.trim()?.takeIf { it.isNotEmpty() }
            val (pwd, pwdForm) = normalizePwd(pwdRaw)
            val mac = normalizeMac(lookup("bluetoothMacAddress") ?: lookup("mac"))
            val keyNoRaw = (lookup("empowerBluetoothKeyNo") ?: lookup("keyNo"))?.trim()
            val keyNo = keyNoRaw?.toIntOrNull()
            val proto = (lookup("authBluetoothProtocol"))?.trim()?.toIntOrNull()
            val protoState = (lookup("authBluetoothProtocolState"))?.trim()?.toIntOrNull()
            val authNumber = (lookup("authNumberKey"))?.trim()?.takeIf { it.isNotEmpty() }
            // uid11 = 11 位手机号。字段名各版本不一，逐个试；也接受 authNumberKey 本身就是手机号。
            // 键直取落空 → 全文正则抓号（qinl phoneCandsOf：对响应全文抓 `1\d{10}`）。
            val phone = PHONE_KEYS.asSequence()
                .mapNotNull { lookup(it) }
                .map { it.trim() }
                .firstOrNull { it.length == 11 && it.all { c -> c in '0'..'9' } }
                ?: authNumber?.takeIf { it.length == 11 && it.all { c -> c in '0'..'9' } }
                ?: rawText?.let { txt ->
                    PHONE_RE.findAll(txt)
                        .map { it.value }
                        .firstOrNull()
                }

            val family = when {
                dk != null -> Family.DK
                !pwd.isNullOrEmpty() -> Family.LEGACY
                // 云端给了协议族但两个凭据都没给 —— 视为"未开通"，仍归 UNKNOWN，
                // 但把 proto 留下来，用户能看到"车支持，是这个账号没开通"。
                else -> Family.UNKNOWN
            }

            val notes = ArrayList<String>(4)
            if (rawDk != null && dk == null) {
                notes.add("dk 归一化后不是 32 位 hex（原始长度 ${rawDk.length}）→ 已忽略")
            }
            if (family != Family.DK) {
                // 车端自称 DK 族（proto/state 都是 1）却没有 dk —— 这不是"车不支持"，
                // 而是"这个账号/这次响应没给 dk"。qinl 3.15.24 的结论是：这种情形按 legacy 走，
                // 且 legacy 对 DK 车同样可用。写清楚，免得看日志的人以为判错了族。
                notes.add(
                    if (proto == 1 && protoState == 1) {
                        "车端报 DK 族（proto=1/state=1）但云端没给 dk → 按 legacy 族处理"
                    } else {
                        "云端这次没给 dk，按 legacy 族处理"
                    }
                )
            }
            when {
                keyNoRaw.isNullOrEmpty() ->
                    notes.add("材料没带 keyNo，按 0 试（探针 P3 会自学习真实值）")
                keyNo == null -> notes.add("keyNo 不是数字（\"$keyNoRaw\"），按 0 试")
                keyNo !in 0..255 -> notes.add("keyNo=$keyNo 超出单字节范围，按 $keyNo 试")
            }
            if (mac == null) notes.add("材料没带蓝牙 MAC（不影响扫描命中，只影响按 MAC 过滤）")
            if (family == Family.LEGACY && authNumber == null) {
                notes.add("材料没带 authNumberKey（legacy 握手要的 uid11 需另取车主号）")
            }

            val m = KeyMaterial(
                family = family,
                dkHex = dk,
                keyNo = keyNo ?: 0,
                btMac = mac,
                pwd = pwd,
                pwdForm = pwdForm,
                proto = proto,
                protoState = protoState,
                authNumber = authNumber,
                phone = phone,
                raw = "family=$family keyNo=${keyNoRaw ?: "-"} mac=${mac ?: "-"} " +
                    "proto=$proto/$protoState pwd=${pwd?.length ?: 0}",
            )
            return Result(m, notes.joinToString("；"))
        }

        /**
         * 反序列化（[toText] 的逆）。解析失败返回 null —— 宁当"没材料"，不要半份脏材料。
         *
         * 同时接受 `|` 分隔：文件主通道（`ble_cfg.txt`）是多行压单行的，
         * 与 [BleCalibration.parse] 同一口径。
         */
        fun parse(text: String): KeyMaterial? {
            if (text.isBlank()) return null
            val m = HashMap<String, String>(8)
            for (line in text.replace('|', '\n').lineSequence()) {
                val s = line.trim()
                if (s.isEmpty() || s.startsWith("#") || !s.contains('=')) continue
                m[s.substringBefore('=').trim()] = s.substringAfter('=').trim()
            }
            if (m.isEmpty()) return null
            val family = try {
                Family.valueOf((m["family"] ?: "").uppercase(java.util.Locale.US))
            } catch (_: Throwable) {
                Family.UNKNOWN
            }
            // pwdForm 不入文本（材料文本是紧凑的键值对），重新归一算一遍 ——
            // 否则界面会显示成 `pwd 28 字符()` 的空括号（19:59 实测踩过）。
            val (pwdOut, pwdFormOut) = normalizePwd(m["pwd"]?.takeIf { it.isNotEmpty() })
            return KeyMaterial(
                family = family,
                dkHex = m["dk"]?.takeIf { it.isNotEmpty() },
                keyNo = m["keyNo"]?.toIntOrNull() ?: 0,
                btMac = m["mac"]?.takeIf { it.isNotEmpty() },
                pwd = pwdOut,
                proto = m["proto"]?.toIntOrNull(),
                protoState = m["protoState"]?.toIntOrNull(),
                authNumber = m["authNumber"]?.takeIf { it.isNotEmpty() },
                phone = m["phone"]?.takeIf { it.isNotEmpty() },
                pwdForm = pwdFormOut,
            )
        }

        /**
         * 归一化 hex：去掉空格/冒号/连字符，统一大写；长度不符返回 null。
         * 车机厂给的字段常见形态有 `AB:CD:...`、`abcd...`、带前后空格 —— 一律吃下。
         */
        fun normalizeHex(src: String, expectLen: Int): String? {
            val sb = StringBuilder(src.length)
            for (c in src) {
                when (c) {
                    ' ', ':', '-', '_', '\t' -> Unit
                    else -> sb.append(c)
                }
            }
            if (sb.length != expectLen) return null
            val s = sb.toString()
            if (!s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
            return s.uppercase(java.util.Locale.US)
        }

        /** MAC 归一化成 12 位大写无分隔；不合法返回 null（宁可当"没带"，也不要拿脏 MAC 去过滤）。 */
        fun normalizeMac(src: String?): String? {
            if (src.isNullOrBlank()) return null
            return normalizeHex(src, 12)
        }

        /**
         * MAC → `AA:BB:CC:DD:EE:FF`（`bleMac` 存储/UI 口径）。
         *
         * 材料文本里的 `mac=` 是 12 位无分隔（`CCF215BEFBCC`），而 `bleMac` / `BlePayload.parseMac`
         * 要 17 位冒号格式；直接把材料的 `btMac` 塞进 `parseMac` 会因长度不符恒返回 null
         * （6.1.x 之前 `BleEnv.materialMac` 就踩过这个坑）。
         */
        fun formatMac(src: String?): String? {
            val h = normalizeMac(src) ?: return null
            return h.chunked(2).joinToString(":")
        }

        /**
         * pwd 规范化（移植 qinl `resolvePwd14` 的三级口径，只做"形态"，不改语义）。
         *
         * qinl 喂给 so 的永远是 `hexOf(pwd14)` —— **14 字节 → 小写 hex（28 字符）**。
         * 云端 `blueToothPassword` 如果是这三种形态之一，必须转成同一口径，
         * 否则 so 派生出的密钥与车机端不一致（见 [pwdForm] 的说明）。
         *
         * 顺序：hex（≥28 且偶数长度）→ base64 → 原样（非 hex 也留着，日志里会标出来）。
         *
         * @return (规范化后的值, 形态标签)
         */
        fun normalizePwd(raw: String?): Pair<String?, String> {
            if (raw.isNullOrEmpty()) return null to "无"
            val t = raw.replace(" ", "").replace("\n", "").replace("\r", "").replace("\t", "")
            if (t.isEmpty()) return null to "无"
            // ① hex 形态：长度 ≥28（14B）且偶数，全 hex 字符
            if (t.length >= 28 && t.length % 2 == 0 &&
                t.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
            ) {
                // ★ 大小写**保持原样**：qinl 的 `hexOf` 是 `%02X`（大写），本车云端给的也是
                //   28 位大写 hex → 两边逐字节等价。这里若擅自转小写，反而引入差异。
                val form = if (t.length > 28) "hex${t.length}(已截前14B)" else "hex28(原样)"
                return t.substring(0, 28) to form
            }
            // ② base64（qinl 的兜底：云端形态未定时唯一能试的）
            for (dec in listOf(
                runCatching { java.util.Base64.getDecoder() }.getOrNull(),
                runCatching { java.util.Base64.getMimeDecoder() }.getOrNull(),
            )) {
                if (dec == null) continue
                val bytes = runCatching { dec.decode(t) }.getOrNull() ?: continue
                if (bytes.size >= 14) {
                    val sb = StringBuilder(28)
                    for (i in 0 until 14) {
                        sb.append(String.format(java.util.Locale.US, "%02x", bytes[i].toInt() and 0xFF))
                    }
                    return sb.toString() to "b64(${bytes.size}B)→hex28"
                }
            }
            // ③ 都不是：原样留着（so 可能自己认，但日志里必须能看出"没归一"）
            return t to "原样(非hex," + t.length + "字符)"
        }
    }
}
