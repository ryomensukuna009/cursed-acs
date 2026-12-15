package com.tom.rv2ide.artificial.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.tom.rv2ide.BuildConfig
import com.tom.rv2ide.R
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight Foreground Service (dataSync) that keeps active AI streaming TCP
 * connections alive when the app moves to background or the screen sleeps on Android 15+.
 */
class AIAgentForegroundService : Service() {

    private var notificationManager: NotificationManager? = null

    override fun onCreate() {
        super.onCreate()
        activeServiceRef.set(this)
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
        ensureNotificationChannel(this, notificationManager)
        promoteToForeground(currentStatusText)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        val status = intent?.getStringExtra(EXTRA_STATUS)?.takeIf { it.isNotBlank() }
            ?: currentStatusText
        currentStatusText = status

        // Android requires startForeground() after startForegroundService() even if stopping right after.
        promoteToForeground(status)

        if (!isRequestedActive.get()) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        isRequestedActive.set(false)
        stopSelfCleanly()
    }

    override fun onDestroy() {
        activeServiceRef.compareAndSet(this, null)
        removeForegroundAndNotification()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground(status: String) {
        try {
            ensureNotificationChannel(this, notificationManager)
            val notification = buildNotification(this, status)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (t: Throwable) {
            log.warn("AIAgentForegroundService: startForeground failed safely: {}", t.message)
        }
    }

    private fun stopSelfCleanly() {
        removeForegroundAndNotification()
        try {
            stopSelf()
        } catch (_: Throwable) {}
    }

    private fun removeForegroundAndNotification() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {}
        try {
            notificationManager?.cancel(NOTIFICATION_ID)
        } catch (_: Throwable) {}
    }

    companion object {
        private val log = LoggerFactory.getLogger(AIAgentForegroundService::class.java)

        private const val CHANNEL_ID = "ai_agent_execution_channel"
        private const val CHANNEL_NAME = "AI Agent Background Execution"
        private const val NOTIFICATION_ID = 17582

        private const val ACTION_START_OR_UPDATE = "com.tom.rv2ide.artificial.services.ACTION_START_OR_UPDATE"
        private const val ACTION_STOP = "com.tom.rv2ide.artificial.services.ACTION_STOP"
        private const val EXTRA_STATUS = "extra_status"

        private val isRequestedActive = AtomicBoolean(false)
        private val activeServiceRef = AtomicReference<AIAgentForegroundService?>(null)

        @Volatile
        private var currentStatusText: String = "AI Agent working..."

        @Volatile
        private var lastProgressUpdateMs: Long = 0L

        fun start(context: Context, status: String = "AI Agent working...") {
            val appCtx = context.applicationContext ?: context
            val cleanStatus = status.trim().ifBlank { "AI Agent working..." }.take(100)
            currentStatusText = cleanStatus
            isRequestedActive.set(true)
            lastProgressUpdateMs = System.currentTimeMillis()

            val intent = Intent(appCtx, AIAgentForegroundService::class.java).apply {
                action = ACTION_START_OR_UPDATE
                putExtra(EXTRA_STATUS, cleanStatus)
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (t: Throwable) {
                // Gracefully degrade on background start restrictions or denied permissions without crashing
                log.warn("AIAgentForegroundService: Unable to start foreground service: {}", t.message)
            }
        }

        fun updateProgress(context: Context, status: String) {
            if (!isRequestedActive.get()) return
            val cleanStatus = status.trim().ifBlank { return }.take(100)
            if (cleanStatus == currentStatusText) return

            val now = System.currentTimeMillis()
            if (now - lastProgressUpdateMs < 350L) {
                currentStatusText = cleanStatus
                return
            }
            lastProgressUpdateMs = now
            currentStatusText = cleanStatus

            val appCtx = context.applicationContext ?: context
            try {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ensureNotificationChannel(appCtx, nm)
                if (hasNotificationPermission(appCtx)) {
                    nm?.notify(NOTIFICATION_ID, buildNotification(appCtx, cleanStatus))
                }
            } catch (t: Throwable) {
                log.debug("AIAgentForegroundService: Failed to update notification: {}", t.message)
            }
        }

        fun stop(context: Context) {
            isRequestedActive.set(false)
            currentStatusText = "AI Agent working..."
            val appCtx = context.applicationContext ?: context

            activeServiceRef.get()?.stopSelfCleanly()

            try {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID)
                NotificationManagerCompat.from(appCtx).cancel(NOTIFICATION_ID)
            } catch (_: Throwable) {}

            try {
                appCtx.stopService(Intent(appCtx, AIAgentForegroundService::class.java))
            } catch (_: Throwable) {}
        }

        private fun hasNotificationPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }

        private fun ensureNotificationChannel(context: Context, nm: NotificationManager?) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            try {
                val manager = nm ?: (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                    ?: return
                if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ID,
                        CHANNEL_NAME,
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Keeps AI Agent streaming connections active while running in background"
                        setSound(null, null)
                        enableVibration(false)
                        setShowBadge(false)
                    }
                    manager.createNotificationChannel(channel)
                }
            } catch (_: Throwable) {}
        }

        private fun buildNotification(context: Context, status: String): Notification {
            val launchIntent = context.packageManager.getLaunchIntentForPackage(BuildConfig.APPLICATION_ID)
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pendingIntent = if (launchIntent != null) {
                PendingIntent.getActivity(context, 0, launchIntent, pendingFlags)
            } else {
                null
            }

            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_notification)
                .setContentTitle("AI Agent working...")
                .setContentText(status)
                .setStyle(NotificationCompat.BigTextStyle().bigText(status))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setProgress(0, 0, true)
                .apply {
                    if (pendingIntent != null) {
                        setContentIntent(pendingIntent)
                    }
                }
                .build()
        }
    }
}
