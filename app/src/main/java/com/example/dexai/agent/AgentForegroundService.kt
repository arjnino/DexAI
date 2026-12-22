package com.example.dexai.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.example.MainActivity
import com.example.R

/**
 * Foreground service keeping long-running agent tasks alive across app switches
 * and Samsung DeX multi-window sessions. Includes a persistent Stop action.
 */
class AgentForegroundService : Service() {

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val isStop = intent?.action == ACTION_STOP_AGENT
        val statusText = if (isStop) {
            "Stopping DexAI task…"
        } else {
            intent?.getStringExtra(EXTRA_STATUS) ?: "Agent task active"
        }
        val notification = buildNotification(statusText)
        runCatching {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        }
        if (isStop) {
            onStopRequested?.invoke()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "DexAI Agent Tasks",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent status and emergency Stop button for running DexAI tasks."
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AgentForegroundService::class.java).setAction(ACTION_STOP_AGENT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("DexAI Running")
            .setContentText(statusText)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "STOP", stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "dexai_agent_channel"
        const val NOTIFICATION_ID = 4101
        const val ACTION_STOP_AGENT = "com.example.dexai.ACTION_STOP_AGENT"
        const val EXTRA_STATUS = "extra_status"

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        fun start(context: Context, statusText: String) {
            runCatching {
                val intent = Intent(context, AgentForegroundService::class.java)
                    .putExtra(EXTRA_STATUS, statusText)
                context.startForegroundService(intent)
            }
        }

        fun stop(context: Context) {
            runCatching {
                context.stopService(Intent(context, AgentForegroundService::class.java))
            }
        }
    }
}
