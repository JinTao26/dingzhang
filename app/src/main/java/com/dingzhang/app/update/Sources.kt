package com.dingzhang.app.update

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.HttpURLConnection
import java.net.URL

/**
 * 下载线路。
 *
 * GitHub 的 Release 资源实际在 `objects.githubusercontent.com` 上，
 * 国内经常连到一半就断 —— 表现就是「点了下载，通知栏那条进度条不动」。
 *
 * 做法是「谁先答话走谁」：把直链和几个镜像一起探一遍（只发 HEAD，几毫秒），
 * 哪条先回 200/206 就用哪条，都不通就退回直链。用户不需要知道镜像是什么，
 * 也不需要自己拼链接。
 *
 * 探不通就换：`skip` 是「换一条」的序号，点一次换下一条，转着圈试。
 */
object Sources {

    private const val TAG = "Sources"

    /** 只收实测能回 200 且拿到完整文件的那几家，凑数的镜像比没有更糟 */
    private val mirrors = listOf(
        "https://ghfast.top/",
        "https://gh-proxy.com/"
    )

    /** 除了直链，还有几条后备 */
    val mirrorCount: Int get() = mirrors.size

    /**
     * 一条链接的全部走法：直链在前，镜像依次跟上。
     * @param skip 从第几条开始试（0 = 先直链）
     */
    fun candidates(url: String, skip: Int = 0): List<String> {
        if (!url.startsWith("http")) return listOf(url)
        // 已经是镜像链接了就别再套一层
        if (mirrors.any { url.startsWith(it) }) return listOf(url)
        val all = ArrayList<String>(mirrors.size + 1)
        all.add(url)
        mirrors.forEach { all.add(it + url) }
        if (all.isEmpty()) return listOf(url)
        val k = ((skip % all.size) + all.size) % all.size
        return all.drop(k) + all.take(k)
    }

    /**
     * 探一遍，返回最先答话的那条。
     * 5 秒内谁都没答话，就返回「后备里第一条」（镜像），而不是直链 ——
     * 一条都不通的时候，直链基本就是被墙的那条。
     */
    suspend fun pickFastest(url: String, skip: Int = 0): String = withContext(Dispatchers.IO) {
        val list = candidates(url, skip)
        if (list.size == 1) return@withContext list[0]
        val first = coroutineScope {
            val ch = Channel<String>(Channel.UNLIMITED)
            list.forEach { u ->
                launch {
                    if (probe(u)) runCatching { ch.send(u) }
                }
            }
            val win = withTimeoutOrNull(5_000) { ch.receive() }
            ch.close()
            win
        }
        if (first != null) {
            Log.i(TAG, "线路：$first")
            return@withContext first
        }
        Log.w(TAG, "所有线路都没答话，改用后备")
        list.firstOrNull { it != list[0] } ?: list[0]
    }

    /** 只问一句「这条通不通、大小对不对」，不读正文 */
    private fun probe(url: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 3500
                readTimeout = 3500
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "dingzhang-android")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "$code <- $url")
                return false
            }
            val len = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            // 镜像有时先回一个「404 页面」也是 200，长度一看就知道不是安装包
            len < 0 || len > 300_000
        } catch (e: Exception) {
            Log.w(TAG, "不通 $url：${e.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }
}
