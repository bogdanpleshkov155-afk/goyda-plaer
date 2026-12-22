package com.goyda.player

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

/** Держит процесс живым, пока идёт конвертация, и показывает прогресс в уведомлении. */
class ConvertKeepAliveService : Service() {
    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        startForeground(NOTIFICATION_ID, buildProgress(this, "Подготовка…", -1))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "goyda_audio_convert"
        private const val NOTIFICATION_ID = 5607
        private const val DONE_NOTIFICATION_ID = 5608

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= 26) {
                val channel = NotificationChannel(CHANNEL_ID, "Конвертация аудио", NotificationManager.IMPORTANCE_LOW)
                context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
            }
        }

        private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        private fun buildProgress(context: Context, text: String, percent: Int): Notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Goyda Player — конвертация")
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setContentIntent(openAppIntent(context))
                .setProgress(100, percent.coerceAtLeast(0), percent < 0)
                .build()

        fun updateProgress(context: Context, text: String, percent: Int) {
            try {
                ensureChannel(context)
                context.getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, buildProgress(context, text, percent))
            } catch (_: Exception) {}
        }

        fun notifyDone(context: Context, text: String) {
            try {
                ensureChannel(context)
                val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Goyda Player — конвертация")
                    .setContentText(text)
                    .setAutoCancel(true)
                    .setContentIntent(openAppIntent(context))
                    .build()
                context.getSystemService(NotificationManager::class.java).notify(DONE_NOTIFICATION_ID, notification)
            } catch (_: Exception) {}
        }
    }
}
