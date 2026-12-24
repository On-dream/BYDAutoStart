package com.bydhooker.autostart.ble.flow

import com.bydhooker.autostart.core.EventLog
import com.bydhooker.autostart.island.IslandEvent
import com.bydhooker.autostart.island.IslandReporter

/**
 * 岛 / 留存通知的公共上报（6.1.32，docs/113 Phase 4）。
 *
 * 业务侧（门窗口/上电、离车落锁链、解锁收尾）只调这里，legacy / DK 两族共用一套口径。
 */
object BleIslands {

    private const val TAG = "BLE_FLOW"

    fun report(type: String, deadlineMs: Long = 0L, elapsedMs: Long = 0L) {
        try {
            val wall = System.currentTimeMillis()
            IslandReporter.report(
                type, wall, if (deadlineMs > 0L) wall + deadlineMs else 0L, "ble", elapsedMs,
            )
        } catch (t: Throwable) {
            EventLog.warn(TAG, "岛上报异常 type=" + type + "|" + t.javaClass.simpleName)
        }
    }

    fun reportLock(type: String, lockMode: String, failKind: String?, elapsedMs: Long) {
        try {
            IslandReporter.report(
                type, System.currentTimeMillis(), 0L, "ble", elapsedMs, lockMode, failKind,
            )
        } catch (_: Throwable) {
        }
    }

    /** 落锁定论：`LOCK_OK/FAIL` + `LOCK_REPORT` 留存通知 + `BLE_NOTIFY` 日志（同 6.1.30 口径）。 */
    fun publishLockOutcome(ok: Boolean, lockMode: String, failKind: String?, elapsedMs: Long) {
        try {
            reportLock(
                if (ok) IslandEvent.TYPE_LOCK_OK else IslandEvent.TYPE_LOCK_FAIL,
                lockMode, if (ok) null else failKind, elapsedMs,
            )
            // 成功必须显式传空串（不能传 null）：bundle 里 failKind==null 会漏写 K_FAIL_KIND，
            // 接收端 LOCK_REPORT 缺省按失败("both")读 → 成功却留存「锁车下电失败」通知。
            reportLock(
                IslandEvent.TYPE_LOCK_REPORT,
                lockMode,
                if (ok) "" else (failKind ?: IslandEvent.FK_BOTH),
                elapsedMs,
            )
            EventLog.info(
                "BLE_NOTIFY",
                "LOCK_" + (if (ok) "OK" else "FAIL") + "|mode=" + lockMode +
                    "|failKind=" + (if (ok) "-" else (failKind ?: "-")) +
                    "|src=local_ble|elapsed=" + elapsedMs + "ms",
            )
        } catch (_: Throwable) {
        }
    }
}
