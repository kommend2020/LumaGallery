package com.luma.gallery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.luma.gallery.data.ScanManager
import com.luma.gallery.model.formatSize

/**
 * 相似项扫描的前台服务：把扫描进度放在通知栏，退出应用也会继续跑。
 * 通知中提供「取消」和「查看进度」两个动作。
 */
class ScanService : Service() {

    companion object {
        const val ACTION_START = "com.luma.gallery.action.SCAN_START"
        const val ACTION_CANCEL = "com.luma.gallery.action.SCAN_CANCEL"
        const val CHANNEL_ID = "luma_scan"
        const val NOTIF_ID = 4201

        fun start(ctx: Context) {
            val intent = Intent(ctx, ScanService::class.java).setAction(ACTION_START)
            runCatching { ContextCompat.startForegroundService(ctx, intent) }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, ScanService::class.java)) }
        }
    }

    private val listener: () -> Unit = { onStateChanged() }
    private var lastNotified = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        ScanManager.addListener(listener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            ScanManager.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, buildRunningNotification())
        if (!ScanManager.isRunning) {
            // 扫描可能在服务起来之前就结束了，补一次状态同步
            onStateChanged()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun onStateChanged() {
        when (ScanManager.phase) {
            ScanManager.Phase.RUNNING -> {
                val now = System.currentTimeMillis()
                if (now - lastNotified < 400 && ScanManager.percent < 100) return
                lastNotified = now
                notify(buildRunningNotification())
            }

            ScanManager.Phase.DONE -> {
                startForeground(NOTIF_ID, buildDoneNotification())
                stopForeground(false)
                stopSelf()
            }

            else -> {
                stopForeground(true)
                notifyManager().cancel(NOTIF_ID)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        ScanManager.removeListener(listener)
        super.onDestroy()
    }

    // ---------------------------------------------------------------- 通知

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = notifyManager()
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID, "相似项扫描", NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "查找相似照片与视频的后台进度"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun notifyManager(): NotificationManager =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun openIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_SCAN, true)
        }
        return PendingIntent.getActivity(
            this, 11, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun cancelIntent(): PendingIntent {
        val intent = Intent(this, ScanService::class.java).setAction(ACTION_CANCEL)
        return PendingIntent.getService(
            this, 12, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildRunningNotification(): Notification {
        val p = ScanManager.percent
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_dedupe)
            .setContentTitle("正在查找相似项 · $p%")
            .setContentText(
                "已检查 ${"%,d".format(ScanManager.done)} / ${"%,d".format(ScanManager.total)}，" +
                    "可以退出应用，扫描会继续"
            )
            .setProgress(100, p, ScanManager.total <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent())
            .addAction(0, "取消", cancelIntent())
            .addAction(0, "查看进度", openIntent())
            .build()
    }

    private fun buildDoneNotification(): Notification {
        val groups = ScanManager.result
        val reclaim = groups.sumOf { it.reclaimable }
        val title = if (groups.isEmpty()) "没有发现相似项"
        else "发现 ${groups.size} 组相似 · 可释放 ${formatSize(reclaim)}"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_dedupe)
            .setContentTitle(title)
            .setContentText("点按查看并逐一排查")
            .setOngoing(false)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(openIntent())
            .build()
    }

    private fun notify(n: Notification) {
        runCatching { notifyManager().notify(NOTIF_ID, n) }
    }
}
