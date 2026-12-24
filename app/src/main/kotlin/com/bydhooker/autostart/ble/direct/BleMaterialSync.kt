package com.bydhooker.autostart.ble.direct

import com.bydhooker.autostart.ble.KeyMaterial
import com.bydhooker.autostart.core.EventLog
import com.bydhooker.autostart.crypto.WatchQrAuth
import com.bydhooker.autostart.data.XposedServiceGate
import com.bydhooker.autostart.ui.SettingsState

/**
 * 钥匙材料后台补齐（6.2.4，方案 B）。
 *
 * 生产链路（[com.bydhooker.autostart.ble.direct.BleDirect] /
 * [com.bydhooker.autostart.ble.direct.LegacyNear]）启动时从 `bleDirectMaterial` 解析
 * pwd / dk；缺失时本地直连静默不接管、不建链。6.2.4 删除探针卡后不再有可见的
 * 「取钥匙材料」按钮，所以在以下时机后台自动补：
 * - App 启动 / 桥绑定（[XposedServiceGate.loadInto]）
 * - 回到前台（[com.bydhooker.autostart.ui.SettingsActivity.onResume]）
 * - 打开 BLE 总开关（[XposedServiceGate.writeBleEnabled]）
 * - 授权完成（[com.bydhooker.autostart.ui.auth.AuthController.persistCredentials]）
 *
 * 约束：
 * - 只在 `bleEnabled && 材料无效 && 有凭据` 时发起；材料已有效一律不联网；
 * - 同一时刻只跑一条，失败/成功都只写 `events.log`（tag=`BLE_MAT`），不弹窗不阻塞 UI；
 * - 默认 60s 冷却防频繁重试；`force=true` 用于用户显式开开关或刚授权完。
 */
object BleMaterialSync {

    private const val TAG = "BLE_MAT"
    private const val RETRY_COOLDOWN_MS = 60_000L

    @Volatile private var busy = false
    @Volatile private var lastAttemptAt = 0L

    /**
     * 缺材料时后台尝试取一次（不阻塞调用线程）。
     *
     * @param reason 触发来源（仅写日志，便于现场区分是谁拉起的）
     * @param force  true = 忽略冷却（用户显式操作）
     */
    fun ensureAsync(reason: String, force: Boolean = false) {
        if (!SettingsState.bleEnabled) return
        if (hasValidMaterial()) return
        if (!SettingsState.credPresent) return

        val now = System.currentTimeMillis()
        synchronized(this) {
            if (busy) return
            if (!force && now - lastAttemptAt in 0 until RETRY_COOLDOWN_MS) return
            busy = true
            lastAttemptAt = now
        }

        EventLog.info(TAG, "钥匙材料缺失 → 后台获取（$reason）")
        Thread({
            try {
                val cred = XposedServiceGate.readCredential()
                if (cred == null) {
                    EventLog.warn(TAG, "自动取材料跳过：没有凭据（$reason）")
                    return@Thread
                }
                val r = try {
                    WatchQrAuth.fetchKeyMaterial(
                        encryToken = cred.encryToken,
                        signToken = cred.signToken,
                        wi = cred.watchImei,
                        identifier = cred.identifier,
                        identifierType = cred.identifierType,
                        vin = cred.vin,
                        vehicleBrand = cred.vehicleBrand,
                        appChannel = cred.appChannel,
                    )
                } catch (t: Throwable) {
                    EventLog.warn(TAG, "自动取材料异常：${t.javaClass.simpleName} ${t.message ?: ""}".trim())
                    return@Thread
                }
                val m = r.material
                when {
                    m == null -> EventLog.warn(TAG, "自动取材料失败：${r.note}")
                    !m.valid -> EventLog.warn(TAG, "自动取材料不完整（${m.missing}）：${r.note}")
                    else -> {
                        XposedServiceGate.writeBleDirectMaterial(m)
                        EventLog.info(
                            TAG,
                            "自动取材料成功：$m" + if (r.note.isEmpty()) "" else "｜${r.note}",
                        )
                    }
                }
            } catch (t: Throwable) {
                EventLog.warn(TAG, "自动取材料异常：${t.javaClass.simpleName} ${t.message ?: ""}".trim())
            } finally {
                busy = false
            }
        }, "bydhooker-ble-material").apply { isDaemon = true }.start()
    }

    private fun hasValidMaterial(): Boolean =
        KeyMaterial.parse(SettingsState.bleDirectMaterial)?.valid == true
}
