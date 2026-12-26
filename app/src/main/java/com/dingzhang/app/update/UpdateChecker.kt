package com.dingzhang.app.update

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 版本更新检查。
 *
 * 侧载 App 没有应用商店，更新只能自己查。先打仓库根目录的 version.json 清单：
 * jsDelivr CDN 一条、raw.githubusercontent 一条，再各套一层镜像（raw 国内常常连不上），
 * 并发跑完取版本号最大的那份 —— jsDelivr 会把这份清单缓存十几个小时，只靠它会漏掉新版本。
 * 清单一条都拿不到时，再退回 GitHub 公开 API：
 * `GET /repos/{owner}/{repo}/releases/latest`，一次请求拿到 tag、更新说明和 APK 直链。
 *
 * 两条路都不通就如实说连不上，给出真正的发布页让用户自己看。
 *
 * 不做静默自安装：下载完交给系统安装器，用户自己点确认。
 */
object UpdateChecker {

    private const val TAG = "Update"
    const val OWNER = "JinTao26"
    const val REPO = "dingzhang"
    const val RELEASE_PAGE = "https://github.com/$OWNER/$REPO/releases/latest"

    private const val API_URL = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    /**
     * 国内能通的清单源：仓库根目录的 version.json，每次发版同步更新。
     *
     * **这才是「从来没弹过更新」的真正原因**：api.github.com 在手机上十次有九次连不上，
     * 检查静默失败，用户那边看到的就是「一直没提醒」。换成 CDN 上的静态清单后，
     * 一次请求几十 KB，全国都能拿到。
     */
    private const val MANIFEST_URL = "https://cdn.jsdelivr.net/gh/$OWNER/$REPO@main/version.json"

    /**
     * 同一份清单的直连源，没有任何缓存。
     *
     * 只打 jsDelivr 一个源出过事：它是 CDN，`@main` 会被缓存十几个小时。
     * 发完新版用户立刻点「检查更新」，拿到的还是上一版那份，界面上写着「已是最新版本」——
     * 而那会儿新包其实已经挂出去了。现在两个源一起打，谁报的版本大就用谁，
     * 只要有一个拿到新内容就不会漏。国内直连常常连不上，所以它只是其中一个，不是唯一。
     */
    private const val RAW_URL = "https://raw.githubusercontent.com/$OWNER/$REPO/main/version.json"

    /** 同一份清单套镜像再取一遍。raw 在国内十次有八次连不上，套一层就通了 */
    private val RAW_MIRRORS = listOf(
        "https://ghfast.top/",
        "https://gh-proxy.com/"
    )

    data class Result(
        val currentVersion: String,
        val latestVersion: String? = null,
        val notes: String = "",
        /** 分条的更新要点。有它就用它渲染列表，比一整段文字好读得多。 */
        val highlights: List<String> = emptyList(),
        val pageUrl: String = RELEASE_PAGE,
        val apkUrl: String? = null,
        val publishedAt: String = "",
        val hasUpdate: Boolean = false,
        /** 这次检查本身成功没有。false 时 message 说明原因。 */
        val ok: Boolean = true,
        val message: String = ""
    )

    suspend fun check(current: String): Result = withContext(Dispatchers.IO) {
        // 先打 CDN 清单；不通再退回 GitHub API（海外、挂了梯子的时候才用得上）
        manifest(current)?.let { return@withContext it }

        val release = httpText(API_URL)?.let {
            runCatching { parseRelease(current, it) }.getOrNull()
        }
        if (release != null) return@withContext release

        Log.w(TAG, "两个更新源都没连上")
        Result(
            current, ok = false,
            message = "连不上 GitHub。有网的话直接开这个页面看看有没有新版：$RELEASE_PAGE"
        )
    }

    // ------------------------------------------------------------------ 清单源

    private suspend fun manifest(current: String): Result? {
        val stamp = System.currentTimeMillis()
        val urls = buildList {
            add("$RAW_URL?_=$stamp")                  // 实时，但国内可能连不上
            add("$MANIFEST_URL?_=${stamp / 3_600_000L}") // 稳，但可能缓存旧内容
            // 直连的几条都不通时靠这两条：镜像把 raw 整个转发一遍
            RAW_MIRRORS.forEach { add(it + RAW_URL + "?_=$stamp") }
        }

        // 并发打两个源，取版本号大的那份。串行的话 raw 超时 6 秒会把整个检查拖垮。
        val results = coroutineScope {
            urls.map { u -> async { parseManifest(current, httpText(u)) } }.awaitAll()
        }.filterNotNull()

        return results.maxByOrNull { rank(it.latestVersion) }
    }

    /** version.json 里的 highlights：[\"一句话一条\", ...]，最多取 6 条、每条不超过 80 字 */
    private fun readHighlights(j: JSONObject): List<String> {
        val arr = j.optJSONArray("highlights") ?: return emptyList()
        val out = ArrayList<String>(6)
        for (i in 0 until arr.length()) {
            val t = arr.optString(i).trim()
            if (t.isNotEmpty()) out.add(t.take(80))
            if (out.size >= 6) break
        }
        return out
    }

    /** 把版本号拆成可比较的数，用来在两个源之间挑更新的那份。 */
    private fun rank(v: String?): Long {
        val parts = (v ?: "").trim().removePrefix("v").split(".")
        var n = 0L
        for (i in 0 until 3) {
            val p = parts.getOrNull(i)?.toLongOrNull() ?: 0L
            n = n * 1000 + p.coerceIn(0, 999)
        }
        return n
    }

    private fun parseManifest(current: String, text: String?): Result? {
        if (text == null) return null
        return try {
            val j = JSONObject(text)
            val v = j.optString("version").trim()
            if (v.isBlank()) return null
            val apk = j.optString("apk").trim()
            // 清单里的版本号和下载链接必须对得上。改漏一处就当这份清单不能用 ——
            // 宁可这次不提示更新，也不要让人点进去下到旧包。
            if (apk.isNotBlank() && !apk.contains(v)) {
                Log.w(TAG, "清单版本 $v 与下载链对不上，跳过")
                return null
            }
            val has = isNewer(v, current)
            Log.i(TAG, "清单源：当前 $current / 最新 $v / 有更新=$has")
            Result(
                currentVersion = current,
                latestVersion = v,
                notes = j.optString("notes").trim().take(1200),
                highlights = readHighlights(j),
                pageUrl = j.optString("page").trim().ifBlank { RELEASE_PAGE },
                // 用原始直链。以前这里套了个 ghproxy 镜像，结果实测镜像只有
                // 16 KB/s，而直链 1.28 MB/s —— 替用户「选好」的那条反而是慢的。
                // 镜像现在只在直链连不上时兜底，由 UpdateDownloader 自己决定。
                apkUrl = apk.takeIf { it.startsWith("http") },
                publishedAt = j.optString("published_at").trim(),
                hasUpdate = has,
                message = if (has) "发现新版本 $v" else "已经是最新版本"
            )
        } catch (e: Exception) {
            Log.w(TAG, "清单解析失败：${e.message}")
            null
        }
    }

    // ------------------------------------------------------------------ 解析

    private fun parseRelease(current: String, body: String): Result? {
        val j = JSONObject(body)
        val tag = j.optString("tag_name").trim()
        if (tag.isBlank()) return null

        var apkUrl: String? = null
        j.optJSONArray("assets")?.let { arr ->
            for (i in 0 until arr.length()) {
                val a = arr.optJSONObject(i) ?: continue
                if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                    apkUrl = a.optString("browser_download_url").takeIf { it.startsWith("http") }
                    break
                }
            }
        }

        val has = isNewer(tag, current)
        Log.i(TAG, "Releases API：当前 $current / 最新 $tag / 有更新=$has")
        return Result(
            currentVersion = current,
            latestVersion = tag,
            notes = j.optString("body").trim().take(1200),
            highlights = j.optString("body").lines()
                .map { it.trim() }
                .filter { it.startsWith("·") || it.startsWith("- ") || it.startsWith("* ") }
                .map { it.removePrefix("·").removePrefix("- ").removePrefix("* ")
                    .replace("**", "").trim() }
                .filter { it.isNotEmpty() && it.length <= 80 }
                .take(6),
            pageUrl = j.optString("html_url").ifBlank { RELEASE_PAGE },
            apkUrl = apkUrl,
            publishedAt = j.optString("published_at"),
            hasUpdate = has,
            message = if (has) "发现新版本 $tag" else "已经是最新版本"
        )
    }

    private fun httpText(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                instanceFollowRedirects = true
                // GitHub API 强制要求 UA，不带会 403
                setRequestProperty("User-Agent", "dingzhang-android")
                setRequestProperty("Accept", "application/json, text/plain, */*")
            }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "${conn.responseCode} <- $url")
                return null
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            Log.w(TAG, "拉取失败 $url: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    // ------------------------------------------------------------------ 版本比较

    /** 逐段比较，`v0.4.1` 比 `0.4.0` 新；解析不出来的当作不更新，宁可漏更也不要误提示。 */
    fun isNewer(latest: String, current: String): Boolean {
        val a = parse(latest)
        val b = parse(current)
        if (a.isEmpty()) return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun parse(v: String): List<Int> = v.trim()
        .removePrefix("v").removePrefix("V")
        .split('.')
        .mapNotNull { part -> part.takeWhile { it.isDigit() }.toIntOrNull() }
}
