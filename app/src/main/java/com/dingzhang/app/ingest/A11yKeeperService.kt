package com.dingzhang.app.ingest

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.dingzhang.app.MainActivity
import com.dingzhang.app.R

/**
 * 让无障碍服务别被系统顺手收走。
 *
 * 红米/澎湃这套系统有两条路会把无障碍弄死，而且都发生在用户毫不知情的时候：
 * 1. 进程被省电策略回收 —— 无障碍跟着一起停，系统设置里的开关还勾着；
 * 2. 后台闲置太久，系统直接把无障碍服务关掉。
 *
 * 拉个前台服务是最有效的一招：进程优先级上去了，就不会被随手清掉。
 * 代价是通知栏里常驻一行，所以做得尽量安静（最低优先级、不响、不亮屏、可折叠），
 * 并且「我的」页给了开关，嫌烦随时能关掉。
 *
 * 这个服务只做两件事：把自己挂住 + 定期检查无障碍还在不在。
 * 不碰账目、不联网、不读任何内容。
 */
class A11yKeeperService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var notify: NotificationManager? = null

    private val tick = object : Runnable {
        override fun run() {
            runCatching { checkA11y() }
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        notify = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 前台服务在 Android 14 上会校验类型声明，类型不对会直接抛异常。
        // 这里必须兜住：真抛出来时宁可不保活，也不能把 App 启动搞崩。
        val ok = runCatching {
            startForeground(ID, build(a11yOk = ChannelHealth.a11yEnabled(this)))
        }.onFailure { Log.w(TAG, "前台服务起不来：" + it.javaClass.simpleName) }.isSuccess
        if (!ok) {
            stopSelf()
            return START_NOT_STICKY
        }
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 定期看一眼无障碍。真被关掉了就先试着自己写回去
     * （只有 adb 授过 WRITE_SECURE_SETTINGS 才写得动），写不回去就把通知改成能点的一行。
     */
    private fun checkA11y() {
        val on = ChannelHealth.a11yEnabled(this)
        if (!on) {
            ChannelHealth.tryRestoreA11y(this)
            if (ChannelHealth.a11yEnabled(this)) {
                notify?.notify(ID, build(a11yOk = true))
                return
            }
        }
        notify?.notify(ID, build(a11yOk = on))
    }

    private fun build(a11yOk: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // 最低优先级 + 只在「掉了」的时候才有存在感
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(if (a11yOk) "叮账正在后台守着" else "无障碍被系统关掉了")
            .setContentText(
                if (a11yOk) "付完钱自动记账，这一行可以折叠但不能删"
                else "点这里重新打开，否则付款不会自动记"
            )
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .setOngoing(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .build()
    }

    private fun ensureChannel() {
        val nm = notify ?: return
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "后台守候", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
                // 折叠起来只占一行，别在通知栏里铺开
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
        )
    }

    companion object {
        private const val TAG = "Keeper"
        private const val CHANNEL = "keep_alive"
        private const val ID = 0x1001
        private const val INTERVAL_MS = 10 * 60 * 1000L

        /** 开关关掉、没开过无障碍，都不要把服务拉起来。 */
        fun startIfWanted(ctx: Context) {
            val settings = IngestPipeline.settings ?: return
            if (!settings.keeperEnabled) {
                stop(ctx)
                return
            }
            try {
                val i = Intent(ctx, A11yKeeperService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            } catch (t: Throwable) {
                // Android 12+ 在后台启动前台服务会被拦，用户下次打开 App 时会再拉一次
                Log.d(TAG, "保活服务没起来：${t.javaClass.simpleName}")
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, A11yKeeperService::class.java)) }
        }
    }
}
