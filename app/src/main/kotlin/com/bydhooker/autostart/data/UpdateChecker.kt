package com.bydhooker.autostart.data

import android.content.Context
import com.bydhooker.autostart.BuildConfig
import com.bydhooker.autostart.ui.SettingsState
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 检查 GitHub 更新（**6.4.5 新增**，`docs/146`）。
 *
 * 用户需求（2026-12-26 拍板）：
 *  - 打开模块时检查 GitHub 有无比当前版本新的 release；
 *  - 有 → 设置页「支持与关于」卡「追踪更新」行小字从「关注酷安」变蓝字
 *    `有新版本 v6.x.x`，点击打开系统「打开方式」选择器让用户自己选浏览器/下载器
 *    去下最新 release 的 APK（6.4.6 用户要求：不再直接用系统 DownloadManager）；
 *  - 没有 / 未检测到 / 检测失败 → 维持原行为（小字「关注酷安」、点击开酷安主页）。
 *
 * 设计约束：
 *  - **只在模块 App 前台触发**（`SettingsActivity.onResume`），已注入进程不参与；
 *  - 后台线程 + 3 s 连接/读取超时，不阻塞首帧；
 *  - 私有 SP `bydhooker_update` 缓存结果，TTL 10 分钟（GitHub 未认证 API
 *    60 次/小时/IP，避免切前后台反复打点被限流）；
 *  - 任何失败（无网 / 超时 / 非 200 / 解析失败）**静默**，不改 UI 状态；
 *  - 只认「非 draft、非 prerelease、版本号数值更大」的 release；
 *    版本比较按数字段（`6.4.10 > 6.4.9`），不按字符串。
 */
object UpdateChecker {

    /** GitHub Releases 最新页（公开仓库，未认证即可读）。 */
    private const val API_URL =
        "https://api.github.com/repos/On-dream/BYDAutoStart/releases/latest"

    /** 仓库无 APK 资产时的兜底页面。 */
    const val RELEASES_PAGE = "https://github.com/On-dream/BYDAutoStart/releases"

    private const val SP_NAME = "bydhooker_update"
    private const val K_TS = "checkedAt"
    private const val K_VER = "version"
    private const val K_APK = "apkUrl"
    private const val K_PAGE = "pageUrl"
    /** 已经弹过一次更新提醒的版本号（6.4.7：每个新 release 只弹窗一次）。 */
    private const val K_PROMPTED = "promptedVersion"

    /** 缓存有效时长（10 分钟）。 */
    private const val TTL_MS = 10 * 60 * 1000L

    /** 网络超时（3 s）。 */
    private const val TIMEOUT_MS = 3000

    /** single-flight：同一时间只跑一个检测线程。 */
    private val running = AtomicBoolean(false)

    /** 一条 release 的解析结果。 */
    private data class ReleaseInfo(val version: String, val apkUrl: String, val pageUrl: String)

    /**
     * 检查 GitHub 最新 release（异步，不抛异常）。
     *
     * 新鲜缓存直接回填状态（不联网）；过期后联网，成功才刷新缓存与状态；
     * 失败保持现状（若内存里已有上次成功结果，继续展示；冷启动则维持「关注酷安」）。
     */
    fun checkAsync(context: Context?) {
        val app = context?.applicationContext ?: return
        if (!running.compareAndSet(false, true)) return
        Thread({
            try {
                val sp = app.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                val last = sp.getLong(K_TS, 0L)

                // ① 10 分钟内直接回填缓存，不联网
                if (last > 0L && now >= last && now - last < TTL_MS) {
                    val cachedVer = sp.getString(K_VER, "").orEmpty()
                    // 6.4.11：缓存命中也必须和当前安装版本比较一次。否则用户升级到缓存里那个
                    // 「新版本」后（如刚装上 6.4.10，而缓存还是升级前查到的 v6.4.10），10 分钟 TTL
                    // 内仍会把旧结果回填成「有新版本」，表现为已是最新却一直提示更新。
                    if (isNewer(cachedVer, BuildConfig.VERSION_NAME)) {
                        apply(
                            cachedVer,
                            sp.getString(K_APK, "").orEmpty(),
                            sp.getString(K_PAGE, "").orEmpty(),
                        )
                        maybePrompt(app, cachedVer)
                    } else {
                        apply("", "", "")
                    }
                    return@Thread
                }

                // ② 过期或首次 → 联网
                val info = fetchLatest() ?: return@Thread  // 失败静默，保持现状

                if (isNewer(info.version, BuildConfig.VERSION_NAME)) {
                    sp.edit()
                        .putLong(K_TS, now)
                        .putString(K_VER, info.version)
                        .putString(K_APK, info.apkUrl)
                        .putString(K_PAGE, info.pageUrl)
                        .apply()
                    apply(info.version, info.apkUrl, info.pageUrl)
                    maybePrompt(app, info.version)
                } else {
                    // 已是最新（含 GitHub 落后于本机 / tag 比源码版本旧）→ 清空并缓存
                    sp.edit()
                        .putLong(K_TS, now)
                        .putString(K_VER, "")
                        .putString(K_APK, "")
                        .putString(K_PAGE, "")
                        .apply()
                    apply("", "", "")
                }
            } catch (_: Throwable) {
                // 静默：检测失败不影响任何现有功能
            } finally {
                running.set(false)
            }
        }, "bydhooker-update-check").apply { isDaemon = true }.start()
    }

    /** 把检测结果写入 UI 状态（空串 = 无更新 → 卡片保持「关注酷安」）。 */
    private fun apply(version: String, apkUrl: String, pageUrl: String) {
        SettingsState.updateVersion = version
        SettingsState.updateApkUrl = apkUrl
        SettingsState.updatePageUrl = pageUrl
    }

    /**
     * 更新提醒弹窗（6.4.7，docs/148）：**每个新 release 版本只弹一次**。
     *
     * 用独立键 `promptedVersion` 记录「已弹过的版本号」：检测到的新版本 != 该记录时
     * 置 `showUpdateDialog = true` 并立刻落盘（弹窗一旦弹出即算已提醒，
     * 点「忽略」/ 返回 / 点外部关闭都算看到过；下次有新 release 版本号变了才会再弹）。
     */
    private fun maybePrompt(app: Context, version: String) {
        if (version.isEmpty()) return
        try {
            val sp = app.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
            if (sp.getString(K_PROMPTED, "") == version) return
            sp.edit().putString(K_PROMPTED, version).apply()
            SettingsState.showUpdateDialog = true
        } catch (_: Throwable) {
        }
    }

    /**
     * 取最新 release 并解析（同步，供检测线程调用）。
     * 只取 `releases/latest`（GitHub 本身排除 draft/prerelease）；再复核一次字段。
     * APK 取 `assets[]` 里第一个 `browser_download_url` 以 `.apk` 结尾的资产；
     * 没有则留空，由调用方退回 release 页面。
     */
    private fun fetchLatest(): ReleaseInfo? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "BYDAutoStart/" + BuildConfig.VERSION_NAME)
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val o = JSONObject(body)
            if (o.optBoolean("draft", false) || o.optBoolean("prerelease", false)) return null
            val tag = o.optString("tag_name", "").trim()
            if (tag.isEmpty()) return null
            val version = tag.removePrefix("v").removePrefix("V")
            if (version.isEmpty()) return null

            val page = o.optString("html_url", "")
            var apk = ""
            val assets = o.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    val url = a.optString("browser_download_url", "")
                    if (name.endsWith(".apk", ignoreCase = true) && url.isNotEmpty()) {
                        apk = url
                        break
                    }
                }
            }
            return ReleaseInfo(version, apk, page)
        } catch (_: Throwable) {
            return null
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    /** 解析版本号（去 `v`，截掉 `-` / `+` 后缀），非纯数字段返回 null。 */
    private fun parseVersion(v: String): List<Int>? {
        val s = v.trim().removePrefix("v").removePrefix("V")
        val main = s.substringBefore('-').substringBefore('+')
        if (main.isEmpty()) return null
        val parts = main.split('.').map { it.toIntOrNull() ?: return null }
        return parts
    }

    /** `remote` 是否严格大于 `current`（按数字段，缺段补 0）。解析失败视为「不更新」。 */
    internal fun isNewer(remote: String, current: String): Boolean {
        val a = parseVersion(remote) ?: return false
        val b = parseVersion(current) ?: return false
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
