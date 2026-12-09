package com.bydhooker.autostart.core

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 网络执行器（`15` §3.4 / §7.3）：单线程串行，窗口期创建、关窗 shutdownNow。
 * **Hook 回调线程只投递任务，绝不直接发网络**（A6）。
 * 串行保证「同窗只发一次」判定无并发歧义（G-7）。
 */
object NetExecutor {

    @Volatile private var pool: ScheduledExecutorService? = null

    /** 窗口开启时调用（幂等；重复调用复用同一池）。 */
    @Synchronized
    fun ensurePool(): ScheduledExecutorService {
        if (pool == null || (pool?.isShutdown ?: true)) {
            pool = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "BYDHK-Net").apply { isDaemon = true }
            }
        }
        return pool!!
    }

    /** 提交任务（串行执行）。窗口关闭后提交会被拒绝——调用方自行判断窗口态。 */
    fun submit(task: Runnable): Boolean = try {
        val p = ensurePool()
        p.submit(task)
        true
    } catch (_: Throwable) {
        false
    }

    /**
     * 固定延迟调度（**2026-12-09 5.1.13 起 `StatusPoller` 已不再使用**）。
     *
     * ⚠ 语义是「上一次**跑完**再等 interval」—— 任务本身耗时会长进周期里。
     * 对 `StatusPoller.tick`（每次 0.5~2 s 取帧）意味着真实周期 1.78 s 而非 1 s，
     * 把轮间隔的地板量化成 4 s（`docs/96`）。需要严格周期请用 [scheduleOnce] 自排程。
     */
    fun scheduleWithDelay(task: Runnable, initialDelayMs: Long, intervalMs: Long): ScheduledFuture<*>? =
        try {
            ensurePool().scheduleWithFixedDelay(task, initialDelayMs, intervalMs,
                TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            null
        }

    /**
     * 单次调度（2026-12-09，5.1.13）：跑完就完，下一次由任务**自己**排。
     *
     * 【为什么需要】`scheduleWithFixedDelay` 的间隔是「上一次**跑完**」之后才开始算，
     * 而 `StatusPoller.tick` 每次要发 0.5~2 s 的取帧 HTTP ⇒ 真实周期 = 1 s + 耗时
     * ≈ 1.78 s（2026-12-09 11:35 实测）。周期制的地板（2.5 s）落在这种粗网格上会被
     * 量化成 4 s 一轮（`docs/96`）。
     *
     * 改成「自排程 + 按**起点**对齐」后，耗时只吃掉自己那一格，不往下累积 ——
     * 与 `WindowSim` 的 `sleep(1000 − cost)` 同一种写法，模拟与生产从此同源。
     */
    fun scheduleOnce(task: Runnable, delayMs: Long): ScheduledFuture<*>? =
        try {
            ensurePool().schedule(task, delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            null
        }

    /** 关窗（WindowManager.closeWindow 调用；shutdownNow 打断在途轮询）。 */
    @Synchronized
    fun shutdownNow() {
        try {
            pool?.shutdownNow()
        } catch (_: Throwable) {
        } finally {
            pool = null
        }
    }

    /**
     * 优雅关池：**不打断在途任务**，已提交任务跑完后线程自行退出。
     *
     * M1 用：`StatusPoller.tick` 在池线程内命中 → 同步下发 + 复核（可能 20 s），
     * 复核结束调 `WindowManager.closeWindow` → 本方法。若此处用 [shutdownNow]，
     * 会 interrupt 正在执行复核的**自己**（可能打断日志写入/查询）。
     */
    @Synchronized
    fun shutdown() {
        try {
            pool?.shutdown()
        } catch (_: Throwable) {
        } finally {
            pool = null
        }
    }
}
