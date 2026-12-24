package com.bydhooker.autostart.ble.android

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.bydhooker.autostart.ble.BleLink

/**
 * [BleLink.BleGattIo] 的 `BluetoothGatt` 实现。
 *
 * 这一层只做"翻译"：把 Android 的回调搬给 [BleLink]，把 [BleLink] 的请求搬给栈。
 * **所有判断都在 [BleLink] 里**（超时/补发/退避/分类），这样那些逻辑能在 JVM 里回归。
 *
 * 三个必须照抄的硬口径（写错任何一个都会退化成 qinl 踩过的坑）：
 * 1. `connectGatt(ctx, false, cb, TRANSPORT_LE)` —— `autoConnect` 必须 false。
 *    车机广播是 RPA 地址，10~20 s 换一次，autoConnect 的白名单永远过期 ⇒ 一次都连不上。
 * 2. 写用 `WRITE_TYPE_NO_RESPONSE`；`writeCharacteristic()` 返回 false 是"通道忙"，不是断链。
 * 3. **不请求 MTU**（整帧 20B < 默认 23B，请求 MTU 只多一次协商与失败风险）。
 */
class BleLinkAndroid(
    private val context: Context,
    private val device: BluetoothDevice,
    private val log: (String) -> Unit = {},
) : BleLink.BleGattIo {

    /** 由 [open] 回填，回调需要它。手写两行容易漏，统一走工厂方法。 */
    var link: BleLink? = null

    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    private var notifyChar: BluetoothGattCharacteristic? = null

    /** 探针要看的：这台车实际用了哪个服务/特征，以及服务表长什么样。 */
    var usedServiceUuid: String? = null
        private set
    var usedWriteUuid: String? = null
        private set
    var usedNotifyUuid: String? = null
        private set
    var discoveredServices: List<String> = emptyList()
        private set
    var discoveredChars: List<String> = emptyList()
        private set

    private val now: Long get() = SystemClock.elapsedRealtime()

    // ───────────── BleGattIo ─────────────

    @SuppressLint("MissingPermission")
    override fun connect(): Boolean {
        // 前一条连接必须先 close，否则新 gatt 会拿到空服务表
        try { gatt?.close() } catch (_: Throwable) {}
        gatt = null
        return try {
            gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            gatt != null
        } catch (t: Throwable) {
            log("connectGatt 抛异常：${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    override fun discover(): Boolean {
        val g = gatt ?: return false
        return try { g.discoverServices() } catch (_: Throwable) { false }
    }

    @SuppressLint("MissingPermission")
    override fun subscribe(): Boolean {
        val g = gatt ?: return false
        val n = notifyChar ?: return false
        val okNotify = try { g.setCharacteristicNotification(n, true) } catch (_: Throwable) { false }
        if (!okNotify) {
            log("setCharacteristicNotification 返回 false")
            return false
        }
        val cccd = n.getDescriptor(CCCD_UUID) ?: run {
            log("通知特征上没有 CCCD（$CCCD_UUID）")
            return false
        }
        // 按 props 选 CCCD 值：只有 INDICATE 时必须写 0x02（indication），
        // 写 0x01（notification）车机不会开通知 —— 之前一律写 0x01 是赌它是 NOTIFY。
        val indicateOnly = (n.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0 &&
            (n.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
        val cccdValue = if (indicateOnly) {
            log("通知特征只有 INDICATE → CCCD 写 0x02（indication）")
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        }
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, cccdValue) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                cccd.value = cccdValue
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    override fun write(chunk: ByteArray): Boolean {
        val g = gatt ?: return false
        val c = writeChar ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, chunk, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                c.value = chunk
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    override fun readRssi(): Boolean {
        val g = gatt ?: return false
        return try { g.readRemoteRssi() } catch (_: Throwable) { false }
    }

    @SuppressLint("MissingPermission")
    override fun raisePriority(): Boolean {
        val g = gatt ?: return false
        return try {
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    override fun relaxPriority(): Boolean {
        val g = gatt ?: return false
        return try {
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    override fun disconnect() {
        try { gatt?.disconnect() } catch (_: Throwable) {}
    }

    @SuppressLint("MissingPermission")
    override fun close() {
        try { gatt?.close() } catch (_: Throwable) {}
        gatt = null
        writeChar = null
        notifyChar = null
    }

    // ───────────── 回调 ─────────────

    private val callback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                link?.onConnected(now)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                link?.onDisconnected(status, now)
            } else if (status != BluetoothGatt.GATT_SUCCESS) {
                // 连不上也会走这里；按断开处理，把真实 status 交给上层分类
                link?.onDisconnected(status, now)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                link?.onServicesDiscovered(false, now)
                return
            }
            val services = try { g.services } catch (_: Throwable) { null } ?: emptyList()
            discoveredServices = services.map { it.uuid.toString() }
            val chars = ArrayList<BluetoothGattCharacteristic>()
            for (s in services) {
                for (c in s.characteristics) {
                    chars.add(c)
                    discoveredChars = discoveredChars + "${c.uuid} props=0x${c.properties.toString(16)}"
                }
            }
            pickCharacteristics(chars)
            if (writeChar == null || notifyChar == null) {
                log("服务表里找不到可写/可通知特征（写=${writeChar != null} 通知=${notifyChar != null}）" +
                    "，服务=${discoveredServices.joinToString(",")}")
                link?.onServicesDiscovered(false, now)
                return
            }
            link?.onServicesDiscovered(true, now)
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("⚠ CCCD 写回调失败 status=$status（${descriptor.uuid}）")
            }
            link?.onSubscribed(status == BluetoothGatt.GATT_SUCCESS, now)
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            // 6.1.18：以前只看布尔不计 status，栈层写失败会被静默当成"已写出"。
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("⚠ 写回调失败 status=$status（${characteristic.uuid}）")
            }
            link?.onWriteResult(status == BluetoothGatt.GATT_SUCCESS, now)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val v = try { characteristic.value } catch (_: Throwable) { null } ?: return
            link?.onNotify(v, now)
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            link?.onRssi(rssi, status == BluetoothGatt.GATT_SUCCESS, now)
        }
    }

    /**
     * 选特征。顺序：**先按已知 UUID 精确匹配，再按属性回退**。
     *
     * 为什么必须有回退：`00003008` 那台新车机（U8 等）的特征 UUID 我们只知道服务 UUID，
     * 特征 UUID 没有实测值。宁可"用属性猜一个再让探针把真值记下来"，也不要直接失败 ——
     * 猜错的代价是探针 P2 里看到 `props` 与实际不符，一眼能看出来。
     */
    private fun pickCharacteristics(all: List<BluetoothGattCharacteristic>) {
        writeChar = all.firstOrNull { it.uuid == CHAR_WRITE } 
            ?: all.firstOrNull { isWritable(it) }
        notifyChar = all.firstOrNull { it.uuid == CHAR_NOTIFY }
            ?: all.firstOrNull { it.uuid == CHAR_NOTIFY_ALT }
            ?: all.firstOrNull { isNotifiable(it) }
        usedWriteUuid = writeChar?.uuid?.toString()
        usedNotifyUuid = notifyChar?.uuid?.toString()
        usedServiceUuid = writeChar?.service?.uuid?.toString()
        // props 很关键：若通知特征只有 INDICATE 没有 NOTIFY，写 0x01 的 CCCD 值车机不开通知
        // （应改 0x02）；qinl 用 ENABLE_NOTIFICATION 能通，说明秦L 是 NOTIFY，但仍要实证。
        log("选用特征：写=$usedWriteUuid(props=0x" + (writeChar?.properties?.toString(16) ?: "-") +
            ") 通知=$usedNotifyUuid(props=0x" + (notifyChar?.properties?.toString(16) ?: "-") +
            ") 服务=$usedServiceUuid")
    }

    private fun isWritable(c: BluetoothGattCharacteristic): Boolean {
        val p = c.properties
        return (p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
            (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
    }

    private fun isNotifiable(c: BluetoothGattCharacteristic): Boolean {
        val p = c.properties
        return (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
            (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
    }

    companion object {
        /** 老车机服务（前 8 位 = ASCII `BYD AUTO`）。 */
        val SERVICE_LEGACY: java.util.UUID = java.util.UUID.fromString("42594420-4155-544F-E0A9-E50E24DCCA9E")
        val CHAR_WRITE: java.util.UUID = java.util.UUID.fromString("42590002-4155-544F-E0A9-E50E24DCCA9E")
        val CHAR_NOTIFY: java.util.UUID = java.util.UUID.fromString("42590003-4155-544F-E0A9-E50E24DCCA9E")

        /** 新车机（U8 等）服务，特征 UUID 未实测 → 由 [pickCharacteristics] 按属性回退。 */
        val SERVICE_U8_A: java.util.UUID = java.util.UUID.fromString("00003008-427D-EE7D-6974-7DC1FA381C07")
        val SERVICE_U8_B: java.util.UUID = java.util.UUID.fromString("00003008-0000-1000-8000-00805F9B34FB")

        val CHAR_NOTIFY_ALT: java.util.UUID = java.util.UUID.fromString("00003009-0000-1000-8000-00805F9B34FB")

        val CCCD_UUID: java.util.UUID = java.util.UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /**
         * 标准做法：建 io、建 link、回填引用。三行顺序写反就会出现"连上了但回调没人收"。
         */
        fun open(
            context: Context,
            device: BluetoothDevice,
            log: (String) -> Unit = {},
        ): BleLink {
            val io = BleLinkAndroid(context, device, log)
            val link = BleLink(io, log)
            io.link = link
            return link
        }
    }
}
