package com.dingzhang.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 应用内更新：下载和安装都在叮账里完成。
 *
 * 以前是交给系统下载管理器 —— 进度在通知栏，下完还得去点那条通知进系统安装器。
 * 现在进度条就在更新弹窗里，下完直接点「安装更新」；系统要的「安装未知应用」
 * 授权没给的话，点安装会先跳到授权页，回来再点一次就行。
 *
 * 线路自己挑：直链和几个镜像一起「问一句」，谁先答话走谁（见 [Sources]）。
 * 下不动有「换条线路」：`skip` 就是换到下一条，转着圈试，不用用户去拼链接。
 */
object UpdateDownloader {

    private const val TAG = "Download"

    /**
     * 当前下载状态。空 version 表示没在下、也没下好。
     * progress 是 0..100，-1 表示拿不到总大小；ready 表示已经下好可以安装。
     */
    data class State(
        val version: String = "",
        val progress: Int = -1,
        val ready: Boolean = false,
        val error: String? = null
    ) {
        val active: Boolean get() = version.isNotEmpty()
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** 每开一次下载加一。旧线程发现自己的编号过期了就不再写状态 */
    @Volatile private var gen = 0
    @Volatile private var job: Thread? = null

    private fun apkFile(ctx: Context, version: String): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val dir = File(base, "updates")
        if (!dir.exists()) dir.mkdirs()
        val name = "dingzhang-" + version.trim().ifBlank { "latest" } + ".apk"
        return File(dir, name)
    }

    /**
     * 在后台下载新版本。进度写进 [state]，下完 ready = true。
     * @param skip 从第几条线路开始试（0 = 直链优先）
     * @param onDone 回主线程：下好了 true，失败 false
     */
    fun startAsync(
        ctx: Context,
        version: String,
        apkUrl: String,
        skip: Int = 0,
        onDone: (Boolean) -> Unit = {}
    ) {
        val app = ctx.applicationContext ?: ctx
        val v = version.trim()
        // 同一版本正在下、又不是「换线路」，就别重开
        if (skip == 0 && _state.value.version == v && _state.value.error == null &&
            !_state.value.ready && job?.isAlive == true
        ) return
        val myGen = ++gen
        _state.value = State(version = v, progress = -1)
        val t = Thread {
            var ok = false
            try {
                val file = apkFile(app, v)
                val url = runCatching { runBlocking { Sources.pickFastest(apkUrl, skip) } }
                    .getOrDefault(apkUrl)
                ok = download(url, file, v, myGen)
                if (myGen == gen) {
                    if (ok) {
                        _state.value = State(version = v, progress = 100, ready = true)
                    } else {
                        _state.value = State(version = v, error = "下载没成功，点下面换条线路试试")
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "下载出错：" + e.message)
                if (myGen == gen) {
                    _state.value = State(version = v, error = "下载没成功，点下面换条线路试试")
                }
            }
            Handler(Looper.getMainLooper()).post { onDone(ok) }
        }
        t.isDaemon = true
        t.name = "dz-download"
        job = t
        t.start()
    }

    private fun download(url: String, file: File, version: String, myGen: Int): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "dingzhang")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "下载失败 HTTP $code $url")
                return false
            }
            val total = conn.contentLengthLong
            val tmp = File(file.parentFile, file.name + ".part")
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastReport = 0L
                    while (true) {
                        if (myGen != gen) return false
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 150) {
                            lastReport = now
                            val p = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 99) else -1
                            if (myGen == gen) _state.value = State(version = version, progress = p)
                        }
                    }
                }
            }
            if (tmp.length() <= 0) {
                tmp.delete()
                return false
            }
            if (file.exists()) file.delete()
            val moved = tmp.renameTo(file)
            if (!moved) {
                tmp.delete()
                return false
            }
            true
        } catch (e: Throwable) {
            Log.w(TAG, "下载中断：" + e.message)
            false
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 安装已经下好的 APK。没有「安装未知应用」权限时先跳到系统授权页 */
    fun install(ctx: Context) {
        val s = _state.value
        if (!s.ready) return
        val app = ctx.applicationContext ?: ctx
        val f = apkFile(app, s.version)
        if (!f.exists() || f.length() <= 0) {
            _state.value = State()
            return
        }
        if (!app.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(app, "先打开「允许安装未知应用」，回来再点安装", Toast.LENGTH_LONG).show()
            runCatching {
                app.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + app.packageName)
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure { Log.w(TAG, "打不开授权页：" + it.message) }
            return
        }
        runCatching {
            val uri = FileProvider.getUriForFile(app, app.packageName + ".fileprovider", f)
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            app.startActivity(i)
        }.onFailure { Log.w(TAG, "打开安装器失败：" + it.message) }
    }

    /** 放弃当前这一版（用户跳过了版本、或者不再需要这份 APK） */
    fun clear() {
        gen++
        _state.value = State()
    }
}