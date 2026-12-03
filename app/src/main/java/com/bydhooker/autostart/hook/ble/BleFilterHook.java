package com.bydhooker.autostart.hook.ble;

import com.bydhooker.autostart.core.BleConfig;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.api.XposedInterface;

/**
 * 往系统既有 BLE 扫描里**追加一条 BYD filter**（`docs/46` §5）。
 *
 * 【目标】`ble.app.<编排类>#v(Z)Ljava/util/List;`
 * OS4 是 `o0`，OS3 是 `R5`（同一段代码的两个混淆代号，见 {@link BleTargets}）。
 * 这个方法返回的就是最终传给 `BluetoothLeScanner.startScan(filters, settings, callback)`
 * 的 filter 列表；它在每次重算扫描参数时都会被调用（`o0.L()` / `R5.L()`）。
 *
 * 【怎么兼容两版】不写死类名，按 {@link BleTargets#filters()} 的顺序逐个 `loadClass`：
 * 类不存在就试下一个，类在但没有 `(Z)List` 也试下一个。命中后把**真实类名**写进日志，
 * 这是"这台机器到底跑的是哪套混淆名"的唯一凭据（`ble.ready` 里也记）。
 *
 * 【为什么必须复制返回值】
 * 反编译实测：当 `j==false && 参数==false` 时，方法**直接 `return-object` 返回
 * `MiuiThirdPartAppScanManager.getScanFilter()` / `j6.u()` 的内部 list**。原地 `add()` 会污染
 * 小米自己的 filter 集合，且每次重算都会再追加一次，最终把列表堆成一堆重复项。
 * 所以一律 `new ArrayList<>(ret)` 后再追加。
 *
 * 【降级】所有候选都失败 = 系统版本又变了 → 记 MISS 日志（带"试过哪些名字"）、不装这个
 * hook，由 {@link BleScanHook} 的"收得到就判、收不到就静默"兜底，绝不抛到蓝牙进程。
 */
public final class BleFilterHook implements XposedInterface.Hooker {

    /** 实际命中的类名（装配日志 / ble.ready 用）。空串 = 没挂上。 */
    private static volatile String sHitClass = "";

    private BleFilterHook() {
    }

    public static String hitClass() {
        return sHitClass;
    }

    /** @return 是否装上（false = 所有候选都不匹配，已记日志） */
    public static boolean install(XposedInterface xi, ClassLoader cl) {
        StringBuilder tried = new StringBuilder();
        for (String cn : BleTargets.filters()) {
            if (tried.length() > 0) tried.append(',');
            tried.append(BleTargets.shortName(cn));
            try {
                Class<?> cls = cl.loadClass(cn);
                Method target = findFilterMethod(cls);
                if (target == null) continue;   // 类在但形状不对（同名不同用途）
                target.setAccessible(true);
                xi.hook(target).intercept(new BleFilterHook());
                sHitClass = cn;
                BleEnv.log("BLE_HOOK_OK", "filter 注入点已挂：" + cn + "#" + target.getName()
                        + "(Z)List|试过=" + tried + "|" + BleTargets.fingerprint());
                return true;
            } catch (Throwable t) {
                // 本版本没有这个类名 → 静默试下一个；真正的失败在循环外统一报
            }
        }
        BleEnv.warn("BLE_HOOK_MISS", "filter 注入点全部候选失败|试过=" + tried
                + "|" + BleTargets.fingerprint());
        return false;
    }

    /**
     * 找 `(boolean) -> List` 的方法。**优先叫 `v` 的那个**（两版都叫 `v`），
     * 没有同名才退化为"任意 (Z)List" —— 这样既容忍改版重命名，也不会在同名混淆
     * 没变时误挂到别的方法上。
     */
    private static Method findFilterMethod(Class<?> cls) {
        Method fallback = null;
        for (Method m : cls.getDeclaredMethods()) {
            Class<?>[] ps = m.getParameterTypes();
            if (ps.length != 1 || ps[0] != boolean.class) continue;
            if (!List.class.isAssignableFrom(m.getReturnType())) continue;
            if ("v".equals(m.getName())) return m;
            if (fallback == null) fallback = m;
        }
        return fallback;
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
