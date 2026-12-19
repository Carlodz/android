package app.speeding.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat

object Notifier {
    const val CH_RUN = "speeding_run"
    const val CH_DONE = "speeding_done"

    fun channels(c: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = c.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_RUN, "Downloads in progress", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CH_DONE, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    fun open(c: Context): PendingIntent =
        PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun done(j: Job) {
        try {
            val c = JobManager.app
            channels(c)
            val n = NotificationCompat.Builder(c, CH_DONE)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Download finished")
                .setContentText(j.name)
                .setContentIntent(open(c))
                .setAutoCancel(true)
                .build()
            c.getSystemService(NotificationManager::class.java).notify(j.id.hashCode(), n)
        } catch (e: Throwable) {
            // no notification permission: nothing to do
        }
    }
}

/** Keeps the app (and its downloads) alive while the screen is off or the app is in the background. */
class DownloadService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var lock: PowerManager.WakeLock? = null

    private val tick = object : Runnable {
        override fun run() {
            val active = JobManager.activeCount()
            if (active == 0 && JobManager.waitingCount() == 0) {
                stopForeground(true)
                stopSelf()
                return
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(ID, build(active))
            handler.postDelayed(this, 1000)
        }
    }

    private fun build(active: Int): Notification {
        var speed = 0L
        for (j in JobManager.list()) if (j.active) speed += j.speed
        val text = if (active > 0) active.toString() + " running  ·  " + String.format("%.1f", speed / 1048576.0) + " MB/s" else "Waiting..."
        return NotificationCompat.Builder(this, Notifier.CH_RUN)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("SPEEDING")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(Notifier.open(this))
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notifier.channels(this)
        val n = build(JobManager.activeCount())
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(ID, n)
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "speeding:downloads")
            lock?.acquire(6 * 3600 * 1000L)
        } catch (e: Throwable) {
            lock = null
        }
        handler.postDelayed(tick, 1000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        try {
            if (lock?.isHeld == true) lock?.release()
        } catch (e: Throwable) {
        }
        super.onDestroy()
    }

    companion object {
        const val ID = 4711
    }
}
