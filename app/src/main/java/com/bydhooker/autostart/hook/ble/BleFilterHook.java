package com.bydhooker.autostart.hook.ble;

import com.bydhooker.autostart.core.BleConfig;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

/**
 * 往系统既有 BLE 扫描里**追加一条 BYD filter**（`docs/46` §5）。
 *
 * 【目标】`com.android.bluetooth.ble.app.o0#v(Z)Ljava/util/List;`（private）
 * 这个方法返回的就是最终传给 `BluetoothLeScanner.startScan(filters, settings, callback)`
 * 的 filter 列表；它在每次重算扫描参数时都会被调用（`o0.L()` 与 `o0` 的另一处）。
 *
 * 【为什么必须复制返回值】
 * 反编译实测：当 `j==false && 参数==false` 时，方法**直接 `return-object` 返回
 * `MiuiThirdPartAppScanManager.getScanFilter()` 的内部 list**。原地 `add()` 会污染小米自己的
 * filter 集合，且每次重算都会再追加一次，最终把列表堆成一堆重复项。
 * 所以一律 `new ArrayList<>(ret)` 后再追加。
 *
 * 【降级】类/方法找不到 = 系统版本变了 → 记 MISS 日志、不装这个 hook，
 * 由 {@link BleScanHook} 的"收得到就判、收不到就静默"兜底，绝不抛到蓝牙进程。
 */
public final class BleFilterHook implements XposedInterface.Hooker {

    public static final String TARGET_CLASS = "com.android.bluetooth.ble.app.o0";
    public static final String TARGET_METHOD = "v";

    private BleFilterHook() {
    }

    /** @return 是否装上（false = 版本不匹配，已记日志） */
    public static boolean install(XposedInterface xi, ClassLoader cl) {
        try {
            Class<?> cls = cl.loadClass(TARGET_CLASS);
            Method target = null;
            for (Method m : cls.getDeclaredMethods()) {
                if (!TARGET_METHOD.equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 1 && ps[0] == boolean.class
                        && List.class.isAssignableFrom(m.getReturnType())) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                BleEnv.warn("BLE_HOOK_MISS", "o0#" + TARGET_METHOD + "(Z)List 未找到");
                return false;
            }
            target.setAccessible(true);
            xi.hook(target).intercept(new BleFilterHook());
            BleEnv.log("BLE_HOOK_OK", "filter 注入点已挂：" + TARGET_CLASS + "#" + TARGET_METHOD);
            return true;
        } catch (Throwable t) {
            BleEnv.warn("BLE_HOOK_MISS", "filter 注入点失败：" + t.getClass().getSimpleName()
                    + "|" + t.getMessage());
            return false;
        }
    }

    @Override
    public Object intercept(XposedInterface.Chain chain) throws Throwable {
        Object ret = chain.proceed();
        try {
            if (!BleConfig.INSTANCE.armed()) return ret;
            List<?> src = (ret instanceof List) ? (List<?>) ret : null;
            ArrayList<Object> out = new ArrayList<>(src == null ? 1 : src.size() + 1);
            if (src != null) out.addAll(src);
            if (!out.contains(BlePayload.BYD_FILTER)) out.add(BlePayload.BYD_FILTER);
            return out;
        } catch (Throwable t) {
            // 追加失败也必须把原值返回，否则系统扫描直接起不来
            return ret;
        }
    }
}
