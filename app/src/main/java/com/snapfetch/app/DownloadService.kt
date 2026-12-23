package com.snapfetch.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

class DownloadService : Service() {

    companion object {
        const val CHANNEL_ID = "snapfetch_downloads"
        const val ACTION_PAUSE = "com.snapfetch.PAUSE"
        const val ACTION_CANCEL = "com.snapfetch.CANCEL"
        const val EXTRA_TASK_ID = "task_id"
        private const val FG_NOTIF_ID = 1001

        fun start(context: Context) {
            val intent = Intent(context, DownloadService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun updateProgressNotification(
            context: Context,
            taskId: String,
            title: String,
            progressInt: Int,
            statusText: String
        ) {
            ensureChannel(context)
            val pauseIntent = PendingIntent.getService(
                context,
                (taskId + "_p").hashCode(),
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_PAUSE
                    putExtra(EXTRA_TASK_ID, taskId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelIntent = PendingIntent.getService(
                context,
                (taskId + "_c").hashCode(),
                Intent(context, DownloadService::class.java).apply {
                    action = ACTION_CANCEL
                    putExtra(EXTRA_TASK_ID, taskId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val openAppIntent = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(statusText)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentIntent(openAppIntent)
                .setProgress(100, progressInt.coerceIn(0, 100), progressInt < 0)
                .addAction(0, "Pause", pauseIntent)
                .addAction(0, "Cancel", cancelIntent)
                .build()

            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify(FG_NOTIF_ID, notif)
        }

        fun showCompletedNotification(context: Context, taskId: String, title: String, uri: Uri?, mime: String) {
            ensureChannel(context)
            val viewIntent = if (uri != null) {
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else Intent(context, MainActivity::class.java)

            val pi = PendingIntent.getActivity(
                context,
                taskId.hashCode(),
                viewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Download Complete")
                .setContentText(title)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify(taskId.hashCode(), notif)
        }

        fun stopIfIdle(context: Context) {
            if (!DownloadEngine.hasActiveTasks()) {
                context.stopService(Intent(context, DownloadService::class.java))
            }
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java)
                if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(CHANNEL_ID, "Downloads", NotificationManager.IMPORTANCE_LOW)
                    )
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        val initial = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("SnapFetch")
            .setContentText("Preparing download...")
            .setOngoing(true)
            .build()

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else 0
        ServiceCompat.startForeground(this, FG_NOTIF_ID, initial, fgType)

        val taskId = intent?.getStringExtra(EXTRA_TASK_ID)
        when (intent?.action) {
            ACTION_PAUSE -> if (taskId != null) DownloadEngine.pauseTask(this, taskId)
            ACTION_CANCEL -> if (taskId != null) DownloadEngine.cancelTask(this, taskId)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
