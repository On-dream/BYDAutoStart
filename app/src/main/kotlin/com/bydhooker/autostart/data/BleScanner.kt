package com.bydhooker.autostart.data

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.hook.ble.BlePayload
import java.util.UUID

/**
 * 模块 App 侧的**一次性 BLE 扫描**（`docs/46` §8：选车 / 测当前强度 / 测口袋强度）。
 *
 * 【为什么另行实现一套，不复用注入侧的 filter 通道】
 * 注入侧（`com.xiaomi.bluetooth`）借用的是系统扫描，只服务于"后台判定"。
 * 而这三个交互都发生在**用户主动操作时**（界面在前台、只需几秒），
 * 由 App 自己扫最直接：不进 BT 进程、不需要跨进程通道、失败也只影响界面。
 *
 * 【代价】需要运行时权限（API 31+ 的 `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`），
 * 由 `SettingsActivity` 在首次使用时申请；`hasPermission()` 供 UI 判断要不要弹申请。
 *
 * 【过滤口径】选车用 `devices()`：**全场按 RSSI 取前 7，再筛出 BYD**（用户 2026-11-25 拍板）。
 * 之所以先取全场前 7：用户是"坐进车里/贴着车"点选择的，此时自己的车必然在前列；
 * 而如果直接按 BYD 过滤，同场多台 BYD 时反而会混进邻居车且无法判断远近。
 */
object BleScanner {

    /** 一台扫到的设备。 */
    data class Dev(
        val name: String,
        val mac: String,
        val rssi: Int,
        val isByd: Boolean,
    ) {
        /**
         * 下拉里的显示文本：`BYD BLE3 · …FB:CC · -48`。
         *
         * 只留**后 4 位 + 冒号**的 MAC 尾段：下拉行宽度有限（实测带完整 8 位会折成两行），
         * 而同场多台 BYD 靠尾号足够区分，完整 MAC 在卡片副标题里另有显示。
         */
        val label: String get() = "$name · …${mac.takeLast(5)} · $rssi"
    }

    private val main = Handler(Looper.getMainLooper())

    /** 运行时权限是否齐（API 31+ 只认 SCAN/CONNECT；更低版本退回定位）。 */
    fun hasPermission(ctx: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                    ctx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
            } else {
                ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun adapter(ctx: Context): BluetoothAdapter? = try {
        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        mgr?.adapter
    } catch (_: Throwable) {
        null
    }

    fun isBluetoothOn(ctx: Context): Boolean = try {
        adapter(ctx)?.isEnabled == true
    } catch (_: Throwable) {
        false
    }

    /**
     * 扫 [durationMs] 毫秒，返回「全场 RSSI 前 7 里的 BYD 设备」（按强度降序）。
     *
     * 不加 filter（要看到全场才知道相对远近），由软件层筛。
     */
    fun devices(ctx: Context, durationMs: Long = 8000L, onDone: (List<Dev>) -> Unit) {
        val ad = adapter(ctx)
        if (ad == null || !ad.isEnabled || !hasPermission(ctx)) {
            main.post { onDone(emptyList()) }
            return
        }
        val scanner = try {
            ad.bluetoothLeScanner
        } catch (_: Throwable) {
            null
        }
        if (scanner == null) {
            main.post { onDone(emptyList()) }
            return
        }
        // mac → (name, maxRssi, isByd)；同场设备会被反复上报，取最强的那个
        val acc = HashMap<String, Triple<String, Int, Boolean>>()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                if (result == null) return
                try {
                    val mac = result.device?.address ?: return
                    val name = result.scanRecord?.deviceName ?: ""
                    val rssi = result.rssi
                    val byd = BlePayload.isByd(result)
                    val old = acc[mac]
                    acc[mac] = if (old == null || rssi > old.second) {
                        Triple(if (name.isNotEmpty()) name else old?.first ?: "", rssi, byd || (old?.third ?: false))
                    } else {
                        Triple(old.first.ifEmpty { name }, old.second, old.third || byd)
                    }
                } catch (_: Throwable) {
                }
            }

            override fun onScanFailed(errorCode: Int) {
            }
        }
        try {
            scanner.startScan(null as List<ScanFilter>?, settings, cb)
        } catch (_: Throwable) {
            main.post { onDone(emptyList()) }
            return
        }
        main.postDelayed({
            try {
                scanner.stopScan(cb)
            } catch (_: Throwable) {
            }
            val top = acc.entries
                .map { e ->
                    val (n, r, b) = e.value
                    Dev(name = n.ifEmpty { "未知设备" }, mac = e.key, rssi = r, isByd = b)
                }
                .sortedByDescending { it.rssi }
                .take(7)
                .filter { it.isByd }
            onDone(top)
        }, durationMs)
    }

    /**
     * 测某台车的信号强度：先延迟 [delayMs]（口袋测量用，留出把手机放进口袋的时间），
     * 再扫 [durationMs] 毫秒，返回**中位数**帧数与 RSSI。
     *
     * 用中位数而不是平均值：单帧可能被人体遮挡/多径拖到很低，平均会被拉偏（`docs/44` §11.6 同口径）。
     *
     * @param onDone (中位 RSSI 或 null, 采到的帧数)
     */
    fun measure(
        ctx: Context,
        mac: String,
        delayMs: Long = 0L,
        durationMs: Long = 3000L,
        onDone: (Int?, Int) -> Unit,
    ) {
        val ad = adapter(ctx)
        if (ad == null || !ad.isEnabled || !hasPermission(ctx) || mac.isEmpty()) {
            main.post { onDone(null, 0) }
            return
        }
        val scanner = try {
            ad.bluetoothLeScanner
        } catch (_: Throwable) {
            null
        }
        if (scanner == null) {
            main.post { onDone(null, 0) }
            return
        }
        main.postDelayed({
            val samples = ArrayList<Int>(32)
            val filter = try {
                ScanFilter.Builder().setDeviceAddress(mac).build()
            } catch (_: Throwable) {
                null
            }
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult?) {
                    if (result == null) return
                    try {
                        if (!result.device.address.equals(mac, ignoreCase = true)) return
                        samples.add(result.rssi)
                    } catch (_: Throwable) {
                    }
                }

                override fun onScanFailed(errorCode: Int) {
                }
            }
            try {
                scanner.startScan(if (filter != null) listOf(filter) else null, settings, cb)
            } catch (_: Throwable) {
                onDone(null, 0)
                return@postDelayed
            }
            main.postDelayed({
                try {
                    scanner.stopScan(cb)
                } catch (_: Throwable) {
                }
                if (samples.isEmpty()) {
                    onDone(null, 0)
                } else {
                    samples.sort()
                    onDone(samples[samples.size / 2], samples.size)
                }
            }, durationMs)
        }, delayMs)
    }

    /** BYD 服务 UUID 字符串（供 UI 文案引用，避免各处硬编码）。 */
    val BYD_UUID: String get() = BridgeContract.BLE_BYD_SERVICE_UUID

    /** 仅供调试：UUID 解析是否可用。 */
    internal fun uuid(): UUID = UUID.fromString(BYD_UUID)
}
