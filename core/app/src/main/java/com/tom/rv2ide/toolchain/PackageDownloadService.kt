/*
 *  This file is part of AndroidCodeStudio (CURSED ACS).
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.toolchain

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
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.IDEConfigurations
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory

/**
 * Foreground Service (`dataSync`) backing [PackageDownloadManager] so Package Configuration
 * downloads/installs continue uninterrupted when leaving `IDEConfigurations` and display a live
 * progress notification with MB / speed and Cancel action.
 */
class PackageDownloadService : Service() {

  private var notificationManager: NotificationManager? = null

  override fun onCreate() {
    super.onCreate()
    activeServiceRef.set(this)
    notificationManager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
    ensureNotificationChannel(this, notificationManager)
    promoteToForeground(buildProgressNotification(this, PackageDownloadManager.activeDownloads.value))
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopSelfCleanly()
        return START_NOT_STICKY
      }
      ACTION_CANCEL_TASK -> {
        val taskKey = intent.getStringExtra(EXTRA_TASK_KEY)
        if (!taskKey.isNullOrBlank()) {
          PackageDownloadManager.cancel(taskKey)
        } else {
          PackageDownloadManager.cancelAll()
        }
      }
      ACTION_CANCEL_ALL -> {
        PackageDownloadManager.cancelAll()
      }
    }

    val active = PackageDownloadManager.activeDownloads.value
    promoteToForeground(buildProgressNotification(this, active))
    if (active.isEmpty()) {
      stopSelfCleanly()
    }
    return START_NOT_STICKY
  }

  override fun onTaskRemoved(rootIntent: Intent?) {
    super.onTaskRemoved(rootIntent)
    PackageDownloadManager.cancelAll()
    stopSelfCleanly()
  }

  override fun onDestroy() {
    activeServiceRef.compareAndSet(this, null)
    removeForegroundAndNotification()
    super.onDestroy()
  }

  override fun onBind(intent: Intent?): IBinder? = null

  private fun promoteToForeground(notification: Notification) {
    try {
      ensureNotificationChannel(this, notificationManager)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
      } else {
        startForeground(NOTIFICATION_ID, notification)
      }
    } catch (t: Throwable) {
      log.warn("PackageDownloadService: startForeground failed safely: {}", t.message)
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
    private val log = LoggerFactory.getLogger(PackageDownloadService::class.java)

    private const val CHANNEL_ID = "package_downloads_channel"
    private const val CHANNEL_NAME = "Toolchain & Package Downloads"
    private const val NOTIFICATION_ID = 17583
    private const val RESULT_NOTIFICATION_ID = 17584

    private const val ACTION_START_OR_UPDATE = "com.tom.rv2ide.toolchain.ACTION_START_OR_UPDATE"
    private const val ACTION_STOP = "com.tom.rv2ide.toolchain.ACTION_STOP"
    private const val ACTION_CANCEL_TASK = "com.tom.rv2ide.toolchain.ACTION_CANCEL_TASK"
    private const val ACTION_CANCEL_ALL = "com.tom.rv2ide.toolchain.ACTION_CANCEL_ALL"
    private const val EXTRA_TASK_KEY = "extra_task_key"

    private val activeServiceRef = AtomicReference<PackageDownloadService?>(null)

    @Volatile
    private var lastNotifyMs: Long = 0L

    fun startOrUpdate(context: Context) {
      val appCtx = context.applicationContext ?: context
      lastNotifyMs = System.currentTimeMillis()
      val intent =
          Intent(appCtx, PackageDownloadService::class.java).apply {
            action = ACTION_START_OR_UPDATE
          }
      try {
        ContextCompat.startForegroundService(appCtx, intent)
      } catch (t: Throwable) {
        log.warn("PackageDownloadService: Unable to start foreground service: {}", t.message)
      }
    }

    fun syncThrottled(context: Context) {
      val active = PackageDownloadManager.activeDownloads.value
      if (active.isEmpty()) return
      val now = System.currentTimeMillis()
      if (now - lastNotifyMs < 400L) return
      lastNotifyMs = now
      val appCtx = context.applicationContext ?: context
      try {
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        ensureNotificationChannel(appCtx, nm)
        if (hasNotificationPermission(appCtx)) {
          nm?.notify(NOTIFICATION_ID, buildProgressNotification(appCtx, active))
        }
      } catch (_: Throwable) {}
    }

    fun sync(context: Context, completedEvent: DownloadCompletionEvent? = null) {
      val appCtx = context.applicationContext ?: context
      val active = PackageDownloadManager.activeDownloads.value
      if (active.isEmpty()) {
        stop(appCtx)
      } else {
        try {
          val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
          ensureNotificationChannel(appCtx, nm)
          if (hasNotificationPermission(appCtx)) {
            nm?.notify(NOTIFICATION_ID, buildProgressNotification(appCtx, active))
          }
        } catch (_: Throwable) {}
      }

      if (completedEvent != null && !completedEvent.cancelled) {
        postCompletionNotification(appCtx, completedEvent)
      }
    }

    fun stop(context: Context) {
      val appCtx = context.applicationContext ?: context
      activeServiceRef.get()?.stopSelfCleanly()
      try {
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        nm?.cancel(NOTIFICATION_ID)
        NotificationManagerCompat.from(appCtx).cancel(NOTIFICATION_ID)
      } catch (_: Throwable) {}
      try {
        appCtx.stopService(Intent(appCtx, PackageDownloadService::class.java))
      } catch (_: Throwable) {}
    }

    private fun postCompletionNotification(context: Context, event: DownloadCompletionEvent) {
      if (!hasNotificationPermission(context)) return
      try {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureNotificationChannel(context, nm)
        val openIntent =
            Intent(context, IDEConfigurations::class.java).apply {
              flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
              putExtra(
                  IDEConfigurations.EXTRA_TARGET_TAB,
                  when (event.category) {
                    DownloadCategory.TOOLCHAIN ->
                        when (event.kind) {
                          ToolchainKind.SDK_PLATFORM,
                          ToolchainKind.SDK_BUILD_TOOLS,
                          ToolchainKind.CMAKE -> 1
                          else -> 0
                        }
                    DownloadCategory.OFFLINE_NDK_IMPORT -> 2
                    DownloadCategory.UTILITY_GIT,
                    DownloadCategory.UTILITY_OPENSSH -> 0
                    else -> 3
                  },
              )
            }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentPi = PendingIntent.getActivity(context, 11, openIntent, piFlags)
        val title =
            if (event.success) "${event.title} ready"
            else "${event.title} failed"
        val notif =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_notification)
                .setContentTitle(title)
                .setContentText(event.message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(event.message))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(contentPi)
                .build()
        nm.notify(RESULT_NOTIFICATION_ID, notif)
      } catch (_: Throwable) {}
    }

    private fun hasNotificationPermission(context: Context): Boolean {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
      return ContextCompat.checkSelfPermission(
          context,
          android.Manifest.permission.POST_NOTIFICATIONS,
      ) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    private fun ensureNotificationChannel(context: Context, nm: NotificationManager?) {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
      try {
        val manager =
            nm ?: (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
          val channel =
              NotificationChannel(
                      CHANNEL_ID,
                      CHANNEL_NAME,
                      NotificationManager.IMPORTANCE_LOW,
                  )
                  .apply {
                    description = "Shows progress for background toolchain and package downloads"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                  }
          manager.createNotificationChannel(channel)
        }
      } catch (_: Throwable) {}
    }

    private fun buildProgressNotification(
        context: Context,
        active: Map<String, ActiveDownloadState>,
    ): Notification {
      val list = active.values.toList()
      val primary = list.firstOrNull()
      val title =
          when {
            list.isEmpty() -> "Preparing download..."
            list.size == 1 -> "Downloading ${primary!!.title}"
            else -> "Downloading ${list.size} packages"
          }
      val text =
          when {
            list.isEmpty() -> "Working in background..."
            list.size == 1 -> primary!!.formattedProgressText()
            else -> list.joinToString(" · ") { "${it.title} (${it.percentage}%)" }
          }

      val openIntent =
          Intent(context, IDEConfigurations::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (primary != null) {
              putExtra(IDEConfigurations.EXTRA_TARGET_TAB, primary.targetTab)
              putExtra(IDEConfigurations.EXTRA_OPEN_TASK_KEY, primary.taskKey)
            }
          }
      val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
      val contentPi = PendingIntent.getActivity(context, 10, openIntent, piFlags)

      val cancelIntent =
          Intent(context, PackageDownloadService::class.java).apply {
            if (list.size == 1 && primary != null) {
              action = ACTION_CANCEL_TASK
              putExtra(EXTRA_TASK_KEY, primary.taskKey)
            } else {
              action = ACTION_CANCEL_ALL
            }
          }
      val cancelPi = PendingIntent.getService(context, 12, cancelIntent, piFlags)
      val cancelLabel = if (list.size <= 1) "Cancel" else "Cancel All"

      val pct = primary?.percentage ?: 0
      val indeterminate = list.size != 1 || pct <= 0 || primary?.isCancelling == true

      return NotificationCompat.Builder(context, CHANNEL_ID)
          .setSmallIcon(R.drawable.ic_launcher_notification)
          .setContentTitle(title)
          .setContentText(text)
          .setStyle(NotificationCompat.BigTextStyle().bigText(text))
          .setOngoing(true)
          .setOnlyAlertOnce(true)
          .setSilent(true)
          .setPriority(NotificationCompat.PRIORITY_LOW)
          .setCategory(NotificationCompat.CATEGORY_PROGRESS)
          .setProgress(if (indeterminate) 0 else 100, if (indeterminate) 0 else pct, indeterminate)
          .setContentIntent(contentPi)
          .addAction(0, cancelLabel, cancelPi)
          .build()
    }
  }
}
