package com.bydhooker.autostart.core

import com.bydhooker.autostart.bridge.BridgeContract
import com.bydhooker.autostart.model.Credential
import com.wbsk.CryptoTool
import java.io.File

/**
 * 白盒 so 桥（`15` §3.2 ⑩ / §7.1；加载路径照 P1-3 实测结论重写）。
 *
 * 路径顺序（B2 多路径对照，逐条尝试）：
 * ① `System.loadLibrary`（runtime 从模块 base.apk!/lib/arm64-v8a mmap；
 *    P1 首轮实证 extractNativeLibs=false 下 dlopen not found，保留对照）
 * ③ **宿主 code_cache 解出 → System.load（P1-3 实测 13/13 ✅）**
 * 路径②（APK 内直接映射）与①③物理重叠（同一 mmap 机制），不重复尝试。
 *
 * so 的 JNI 符号绑定 `com.wbsk.CryptoTool`（E 路线类名，不得改动）。
 * 加载失败 → state=FAILED → Gate 拒绝下发（15 §9「整个功能禁用」）。
 */
object Whitebox {

    private const val SO_NAME = "libwbsk_crypto_tool.so"
    private const val SO_ENTRY = "lib/arm64-v8a/$SO_NAME"

    @Volatile var state: com.bydhooker.autostart.model.WhiteboxState =
        com.bydhooker.autostart.model.WhiteboxState.UNKNOWN
        private set

    /** 懒加载；返回是否可用。 */
    @Synchronized
    fun ensureLoaded(moduleApkPath: String?, hostDataDir: String?): Boolean {
        if (CryptoTool.isLoaded()) {
            state = com.bydhooker.autostart.model.WhiteboxState.OK
            return true
        }
        // 路径①：loadLibrary（对照保留）
        if (CryptoTool.loadViaSystemLibrary()) {
            state = com.bydhooker.autostart.model.WhiteboxState.OK
            EventLog.info("WHITEBOX", "so 经 loadLibrary（APK 内 mmap）加载成功")
            return true
        }
        // 路径③：宿主 dataDir 派生 code_cache 解出（P1-3 ✅；宿主 UID 可写）
        if (moduleApkPath != null && hostDataDir != null) {
            val dir = File(hostDataDir, "code_cache" + File.separator + "bydhooker")
            val out = File(dir, SO_NAME)
            try {
                dir.mkdirs()
                extractTo(moduleApkPath, out)
                if (CryptoTool.loadFrom(out.absolutePath)) {
                    state = com.bydhooker.autostart.model.WhiteboxState.OK
                    EventLog.info("WHITEBOX", "so 经宿主 code_cache 加载成功（P1-3 路径③）")
                    return true
                }
                EventLog.error("WHITEBOX_FAIL", "so 解出成功但 System.load 失败")
            } catch (t: Throwable) {
                EventLog.error("WHITEBOX_FAIL", "so 解出/加载失败：${t.javaClass.simpleName}")
            }
        } else {
            EventLog.error("WHITEBOX_FAIL", "无可用的模块 APK 路径或宿主数据目录")
        }
        state = com.bydhooker.autostart.model.WhiteboxState.FAILED
        EventLog.error("WHITEBOX_FAIL", "加密组件加载失败，功能不可用（三路径全败，R-1 复核）")
        return false
    }

    /** 外层白盒加密（对 watch 请求 wrapped 信封）。key = hex 字符串（探针实测口径）。 */
    fun aesEncrypt(input: ByteArray, keyHex: String, iv: ByteArray): ByteArray =
        CryptoTool.aesEncryptByteArr(input, keyHex, iv)

    /** 外层白盒解密（对 watch 响应信封；M-Q3 实证与 E 路线逐字节一致）。 */
    fun aesDecrypt(input: ByteArray, keyHex: String, iv: ByteArray): ByteArray =
        CryptoTool.aesDecryptByteArr(input, keyHex, iv)

    /**
     * 通用：把模块 APK 里的 so 解到**宿主 code_cache** 再 `System.load(绝对路径)`。
     *
     * 【为什么需要它】原厂造帧库 `libJniBtLib.so` 在蓝牙进程（`com.xiaomi.bluetooth`）里
     * 用 `System.loadLibrary` 是找不到的 —— 那个 classLoader 的 nativeLibraryDir 指向
     * 小米蓝牙自己的 lib 目录，不是模块 APK。这里复用 [ensureLoaded] 已验证过的路径③
     * （P1-3 实测 13/13）：解出来用绝对路径 load，与宿主 UID 无关。
     *
     * 重复 `System.load` 同一路径是幂等的（dlopen 引用计数），所以调用方可放心重入。
     *
     * @return 加载成功的绝对路径；失败返回 null（调用方降级，绝不抛）
     */
    @Synchronized
    fun ensureLib(soName: String, moduleApkPath: String?, hostDataDir: String?): String? {
        if (moduleApkPath == null || hostDataDir == null) {
            EventLog.warn("WHITEBOX", "ensureLib($soName)：缺模块 APK 路径或宿主数据目录")
            return null
        }
        return try {
            val dir = File(hostDataDir, "code_cache" + File.separator + "bydhooker")
            val out = File(dir, soName)
            dir.mkdirs()
            if (!out.exists() || out.length() == 0L) {
                extractEntry(moduleApkPath, "lib/arm64-v8a/$soName", out)
            }
            // ★ 2026-12-14（6.1.8）：Android 10+ W^X —— dlopen **拒载可写文件**。
            //   实测每次装配都报 `Attempt to load writable file: .../code_cache/...so`，
            //   此前全靠 `loadLibrary`（APK 内 mmap）兜底才没暴露；装完 APK 不重启蓝牙
            //   进程时兜底会碎（旧安装目录被删、classloader 指向失效路径）。
            //   解出的副本必须**先去掉写权限再 load**；旧版本留下的可写残留也补一次。
            if (out.canWrite() && !out.setReadOnly()) {
                throw IllegalStateException("SoChmodFailed:" + out.absolutePath)
            }
            System.load(out.absolutePath)
            EventLog.info("WHITEBOX", "$soName 经宿主 code_cache 加载成功")
            out.absolutePath
        } catch (t: Throwable) {
            EventLog.warn("WHITEBOX", "$soName 加载失败：" + t.javaClass.simpleName + "|" + t.message)
            null
        }
    }

    private fun extractTo(apkPath: String, out: File) = extractEntry(apkPath, SO_ENTRY, out)

    private fun extractEntry(apkPath: String, entry: String, out: File) {
        // 覆盖前先恢复写权限：6.1.8 起解出的副本是**只读**的，直接覆盖会 EACCES。
        if (out.exists()) out.setWritable(true)
        java.util.zip.ZipFile(apkPath).use { zf ->
            val e = zf.getEntry(entry) ?: throw IllegalStateException("SoEntryMissing:$entry")
            zf.getInputStream(e).use { ins ->
                out.outputStream().use { fos -> ins.copyTo(fos) }
            }
        }
        // W^X：写出即可写，必须立即去写权限，否则 System.load 必被拒（Android 10+）。
        out.setReadOnly()
    }
}
