package app.aiyixia

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/** 有任务在下载时保持在前台（锁屏 / 切到后台也继续下），通知栏显示总进度；没任务了自己停。 */
class DownloadService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ServiceCompat.startForeground(
            this, NID, build(), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "aiyixia:dl").apply {
            setReferenceCounted(false); acquire(6 * 3600_000L)
        }
        @Suppress("DEPRECATION")
        wifi = (applicationContext.getSystemService(WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "aiyixia:dl").apply { setReferenceCounted(false); acquire() }
        main.postDelayed(loop, 1500)
    }

    private val loop = object : Runnable {
        override fun run() {
            val d = App.downloads
            if (d.active().isEmpty()) {
                stopSelf()
                return
            }
            getSystemService(android.app.NotificationManager::class.java).notify(NID, build())
            main.postDelayed(this, 2000)
        }
    }

    private fun build(): android.app.Notification {
        val d = App.downloads
        val act = d.jobs.filter { it.state.value == "下载中" }
        val done = act.sumOf { it.done }
        val total = act.sumOf { it.total }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).putExtra("tab", 1),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, App.CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(act.firstOrNull()?.name?.let { if (act.size > 1) "$it 等 ${act.size} 个" else it } ?: "正在准备下载")
            .setContentText(d.summary())
            .setProgress(maxOf(total, 1), done, total == 0)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(pi)
            .build()
    }

    override fun onDestroy() {
        main.removeCallbacks(loop)
        wake?.release()
        wifi?.release()
        super.onDestroy()
    }

    companion object {
        const val NID = 7001
        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, DownloadService::class.java))
            } catch (e: Exception) {
                // 后台时不允许启动前台服务（Android 12+）：等用户回到 App 时再启动
            }
        }
    }
}
