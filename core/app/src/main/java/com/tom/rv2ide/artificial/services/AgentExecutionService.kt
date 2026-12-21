package com.tom.rv2ide.artificial.services

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
 * Lightweight Foreground Service (dataSync) that keeps CURSED / Hermes turns and
 * 127.0.0.1 proxy sockets alive on ColorOS / OPlus / MIUI / Android 14-16 when backgrounded.
 */
class AgentExecutionService : Service() {

    private var notificationManager: NotificationManager? = null

    override fun onCreate() {
        super.onCreate()
        activeServiceRef.set(this)
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
        ensureProgressChannel(this, notificationManager)
        promoteToForeground(currentStatusText)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            isRequestedActive.set(false)
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        val status = intent?.getStringExtra(EXTRA_STATUS)?.takeIf { it.isNotBlank() }
            ?: currentStatusText
        currentStatusText = status

        // Always call startForeground() after startForegroundService() before stopping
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
            ensureProgressChannel(this, notificationManager)
            val notification = buildProgressNotification(this, status)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID_PROGRESS,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(NOTIFICATION_ID_PROGRESS, notification)
            }
        } catch (e: SecurityException) {
            log.warn("AgentExecutionService: startForeground SecurityException: {}", e.message)
        } catch (t: Throwable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is ForegroundServiceStartNotAllowedException) {
                log.warn("AgentExecutionService: Foreground start not allowed: {}", t.message)
            } else {
                log.warn("AgentExecutionService: startForeground failed safely: {}", t.message)
            }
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
            notificationManager?.cancel(NOTIFICATION_ID_PROGRESS)
        } catch (_: Throwable) {}
    }

    companion object {
        private val log = LoggerFactory.getLogger(AgentExecutionService::class.java)

        const val CHANNEL_PROGRESS_ID = "cursed_agent_execution_channel"
        private const val CHANNEL_PROGRESS_NAME = "CURSED Agent Execution"
        const val CHANNEL_ALERTS_ID = "cursed_agent_alerts_channel"
        private const val CHANNEL_ALERTS_NAME = "CURSED Agent Approvals & Alerts"

        private const val NOTIFICATION_ID_PROGRESS = 17601
        private const val NOTIFICATION_ID_COMPLETION = 17602

        private const val ACTION_START_OR_UPDATE = "com.tom.rv2ide.artificial.services.AGENT_EXEC_START"
        private const val ACTION_STOP = "com.tom.rv2ide.artificial.services.AGENT_EXEC_STOP"
        private const val EXTRA_STATUS = "extra_status"

        private val isRequestedActive = AtomicBoolean(false)
        private val activeServiceRef = AtomicReference<AgentExecutionService?>(null)

        @Volatile
        private var currentStatusText: String = "CURSED ACS · Working..."

        @Volatile
        private var lastProgressUpdateMs: Long = 0L

        @Volatile
        var onStopRequestedListener: (() -> Unit)? = null

        fun triggerStopRequested(context: Context) {
            try {
                onStopRequestedListener?.invoke()
            } catch (_: Throwable) {}
            stop(context)
        }

        fun hasNotificationPermission(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
            return ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        }

        fun start(context: Context, status: String = "CURSED ACS · Working...") {
            val appCtx = context.applicationContext ?: context
            val cleanStatus = status.trim().ifBlank { "CURSED ACS · Working..." }.take(120)
            currentStatusText = cleanStatus
            isRequestedActive.set(true)
            lastProgressUpdateMs = System.currentTimeMillis()

            val intent = Intent(appCtx, AgentExecutionService::class.java).apply {
                action = ACTION_START_OR_UPDATE
                putExtra(EXTRA_STATUS, cleanStatus)
            }
            try {
                ContextCompat.startForegroundService(appCtx, intent)
            } catch (e: SecurityException) {
                log.warn("AgentExecutionService: SecurityException starting service: {}", e.message)
            } catch (t: Throwable) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is ForegroundServiceStartNotAllowedException) {
                    log.warn("AgentExecutionService: ForegroundServiceStartNotAllowedException: {}", t.message)
                } else {
                    log.warn("AgentExecutionService: Unable to start foreground service: {}", t.message)
                }
            }
        }

        fun updateProgress(context: Context, status: String) {
            if (!isRequestedActive.get()) return
            val cleanStatus = status.trim().ifBlank { return }.take(120)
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
                if (!hasNotificationPermission(appCtx)) return
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ensureProgressChannel(appCtx, nm)
                nm?.notify(NOTIFICATION_ID_PROGRESS, buildProgressNotification(appCtx, cleanStatus))
            } catch (t: Throwable) {
                log.debug("AgentExecutionService: Failed to update notification: {}", t.message)
            }
        }

        fun stop(context: Context) {
            isRequestedActive.set(false)
            currentStatusText = "CURSED ACS · Working..."
            val appCtx = context.applicationContext ?: context

            activeServiceRef.get()?.stopSelfCleanly()

            try {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID_PROGRESS)
                NotificationManagerCompat.from(appCtx).cancel(NOTIFICATION_ID_PROGRESS)
            } catch (_: Throwable) {}

            try {
                appCtx.stopService(Intent(appCtx, AgentExecutionService::class.java))
            } catch (_: Throwable) {}
        }

        fun postCompletionNotification(
            context: Context,
            title: String,
            body: String
        ) {
            val appCtx = context.applicationContext ?: context
            if (!hasNotificationPermission(appCtx)) return
            try {
                val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
                ensureAlertsChannel(appCtx, nm)
                val launchIntent = appCtx.packageManager.getLaunchIntentForPackage(BuildConfig.APPLICATION_ID)
                val contentIntent = if (launchIntent != null) {
                    PendingIntent.getActivity(
                        appCtx,
                        NOTIFICATION_ID_COMPLETION,
                        launchIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                } else null

                val notification = NotificationCompat.Builder(appCtx, CHANNEL_ALERTS_ID)
                    .setSmallIcon(R.drawable.ic_launcher_notification)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setCategory(NotificationCompat.CATEGORY_STATUS)
                    .apply {
                        if (contentIntent != null) setContentIntent(contentIntent)
                    }
                    .build()
                nm.notify(NOTIFICATION_ID_COMPLETION, notification)
            } catch (t: Throwable) {
                log.debug("AgentExecutionService: Failed to post completion notification: {}", t.message)
            }
        }

        fun ensureProgressChannel(context: Context, nm: NotificationManager?) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            try {
                val manager = nm ?: (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager) ?: return
                if (manager.getNotificationChannel(CHANNEL_PROGRESS_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_PROGRESS_ID,
                        CHANNEL_PROGRESS_NAME,
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Keeps CURSED/Hermes agent runs and local proxy sockets active in background"
                        setSound(null, null)
                        enableVibration(false)
                        setShowBadge(false)
                    }
                    manager.createNotificationChannel(channel)
                }
            } catch (_: Throwable) {}
        }

        fun ensureAlertsChannel(context: Context, nm: NotificationManager?) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            try {
                val manager = nm ?: (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager) ?: return
                if (manager.getNotificationChannel(CHANNEL_ALERTS_ID) == null) {
                    val channel = NotificationChannel(
                        CHANNEL_ALERTS_ID,
                        CHANNEL_ALERTS_NAME,
                        NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        description = "Actionable Approve/Deny prompts and completion alerts while app is backgrounded"
                        enableVibration(true)
                    }
                    manager.createNotificationChannel(channel)
                }
            } catch (_: Throwable) {}
        }

        private fun buildProgressNotification(context: Context, status: String): Notification {
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val launchIntent = context.packageManager.getLaunchIntentForPackage(BuildConfig.APPLICATION_ID)
            val contentIntent = if (launchIntent != null) {
                PendingIntent.getActivity(context, 0, launchIntent, pendingFlags)
            } else null

            val stopIntent = Intent(context, AttentionActionReceiver::class.java).apply {
                action = AttentionActionReceiver.ACTION_STOP_AGENT
            }
            val stopPendingIntent = PendingIntent.getBroadcast(
                context,
                NOTIFICATION_ID_PROGRESS,
                stopIntent,
                pendingFlags
            )

            return NotificationCompat.Builder(context, CHANNEL_PROGRESS_ID)
                .setSmallIcon(R.drawable.ic_launcher_notification)
                .setContentTitle("CURSED ACS")
                .setContentText(status)
                .setStyle(NotificationCompat.BigTextStyle().bigText(status))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setProgress(0, 0, true)
                .addAction(R.drawable.ic_stop, "Stop", stopPendingIntent)
                .apply {
                    if (contentIntent != null) setContentIntent(contentIntent)
                }
                .build()
        }
    }
}
