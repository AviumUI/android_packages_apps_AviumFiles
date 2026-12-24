// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.avium.files.R
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Android 10–16 (API 29–36) foreground task service (`dataSync`) that keeps
 * long-running file, archive, Brotli, EROFS/EXT4, OTA, and partition operations
 * alive in the background or with the screen off.
 *
 * Holds a single bounded partial [PowerManager.WakeLock] (30 min safety timeout,
 * released immediately on stop/destroy/timeout) and presents the rich progress
 * notification produced by [TaskNotificationManager.buildProgressNotification].
 */
class FileTaskService : Service() {

    private lateinit var taskNotifications: TaskNotificationManager
    private var notificationManager: NotificationManager? = null
    private val wakeLockGuard = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastWakeLockAcquireMs: Long = 0L

    @Volatile
    private var inForeground: Boolean = false

    override fun onCreate() {
        super.onCreate()
        taskNotifications = TaskNotificationManager(applicationContext)
        notificationManager = applicationContext.getSystemService(NotificationManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelfCleanly(startId)
            return START_NOT_STICKY
        }

        val progress = latestProgress.get()
        val notification = if (progress != null) {
            taskNotifications.buildProgressNotification(progress)
        } else {
            taskNotifications.buildProgressNotification(
                OperationProgress(
                    label = getString(R.string.task_notif_channel_name),
                    current = 0,
                    total = 0,
                    cancellable = false,
                ),
            )
        }

        // Always promote to foreground promptly to satisfy Android's FGS start contract.
        promoteToForeground(notification)

        if (progress == null) {
            stopSelfCleanly(startId)
            return START_NOT_STICKY
        }

        val cleanId = TaskNotificationManager.cleanTaskId(progress.id)
        activeService.set(this)
        activeTaskId.set(cleanId)
        lastForegroundNotifyMs.set(SystemClock.elapsedRealtime())
        acquireOrRefreshWakeLock()

        // Clear any standalone fallback progress notification for this task ID to avoid duplicates.
        taskNotifications.cancelStandaloneProgressOnly(cleanId)

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timeout reached (startId=$startId, fgsType=$fgsType); stopping")
        stopSelfCleanly(startId)
    }

    override fun onDestroy() {
        activeService.compareAndSet(this, null)
        activeTaskId.set(null)
        inForeground = false
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteToForeground(notification: Notification) {
        val startedWithType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                startForeground(
                    FOREGROUND_NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
                true
            }.getOrElse { err ->
                Log.w(TAG, "3-arg startForeground failed; falling back to 2-arg", err)
                false
            }
        } else {
            false
        }

        if (!startedWithType) {
            runCatching {
                startForeground(FOREGROUND_NOTIF_ID, notification)
            }.onFailure { err ->
                Log.e(TAG, "startForeground failed", err)
            }
        }
        inForeground = true
    }

    internal fun updateRunningNotification(progress: OperationProgress) {
        val cleanId = TaskNotificationManager.cleanTaskId(progress.id)
        val prevTaskId = activeTaskId.getAndSet(cleanId)
        val now = SystemClock.elapsedRealtime()
        val last = lastForegroundNotifyMs.get()
        val isCompleteEdge = !progress.isIndeterminate && progress.fraction >= 1f
        val taskChanged = prevTaskId != cleanId

        if (!taskChanged && !isCompleteEdge && last != 0L && (now - last) < NOTIFY_THROTTLE_MS) {
            return
        }
        lastForegroundNotifyMs.set(now)
        acquireOrRefreshWakeLock()

        if (!taskNotifications.canPostNotifications()) return
        val nm = notificationManager ?: return
        runCatching {
            val notification = taskNotifications.buildProgressNotification(progress)
            nm.notify(FOREGROUND_NOTIF_ID, notification)
        }
    }

    internal fun stopSelfCleanly(startId: Int? = null) {
        activeService.compareAndSet(this, null)
        activeTaskId.set(null)
        if (inForeground) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            inForeground = false
        }
        releaseWakeLock()
        runCatching {
            if (startId != null) {
                stopSelf(startId)
            } else {
                stopSelf()
            }
        }
    }

    private fun acquireOrRefreshWakeLock() {
        synchronized(wakeLockGuard) {
            val now = SystemClock.elapsedRealtime()
            val existing = wakeLock
            if (existing != null && existing.isHeld &&
                (now - lastWakeLockAcquireMs) < WAKE_LOCK_REFRESH_INTERVAL_MS
            ) {
                return
            }
            runCatching {
                val wl = existing ?: applicationContext
                    .getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    ?.apply { setReferenceCounted(false) }
                    ?.also { wakeLock = it }
                wl?.acquire(WAKE_LOCK_TIMEOUT_MS)
                lastWakeLockAcquireMs = now
            }.onFailure { err ->
                Log.w(TAG, "Unable to acquire task WakeLock", err)
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockGuard) {
            val wl = wakeLock
            wakeLock = null
            lastWakeLockAcquireMs = 0L
            if (wl != null) {
                runCatching {
                    if (wl.isHeld) wl.release()
                }.onFailure { err ->
                    Log.w(TAG, "Unable to release task WakeLock", err)
                }
            }
        }
    }

    companion object {
        private const val TAG = "FileTaskService"

        const val FOREGROUND_NOTIF_ID: Int = TaskNotificationManager.FOREGROUND_NOTIF_ID
        const val ACTION_START_OR_UPDATE = "org.avium.files.action.TASK_START_OR_UPDATE"
        const val ACTION_STOP = "org.avium.files.action.TASK_STOP"

        private const val WAKE_LOCK_TAG = "aviumfiles:task_wakelock"
        private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L
        private const val WAKE_LOCK_REFRESH_INTERVAL_MS = 5L * 60L * 1000L
        private const val NOTIFY_THROTTLE_MS = 250L
        private const val START_DEBOUNCE_MS = 500L

        private val latestProgress = AtomicReference<OperationProgress?>(null)
        private val activeService = AtomicReference<FileTaskService?>(null)
        private val activeTaskId = AtomicReference<String?>(null)
        private val lastForegroundNotifyMs = AtomicLong(0L)
        private val lastStartRequestMs = AtomicLong(0L)

        internal fun isDisplayingTask(taskId: String): Boolean {
            val cleanId = TaskNotificationManager.cleanTaskId(taskId)
            return activeService.get() != null && activeTaskId.get() == cleanId
        }

        internal fun updateRunningIfActive(progress: OperationProgress) {
            latestProgress.set(progress)
            activeService.get()?.updateRunningNotification(progress)
        }

        /**
         * Starts or updates the foreground task service for [progress].
         * Completely safe to call on Android 10–16 even if `POST_NOTIFICATIONS` is denied
         * or Android 12+ background foreground-service restrictions apply; falls back
         * seamlessly to [TaskNotificationManager.showOrUpdateProgress].
         */
        fun startOrUpdate(context: Context, progress: OperationProgress) {
            val appContext = context.applicationContext
            latestProgress.set(progress)

            val running = activeService.get()
            if (running != null) {
                running.updateRunningNotification(progress)
                return
            }

            val now = SystemClock.elapsedRealtime()
            val prevReq = lastStartRequestMs.get()
            if (prevReq != 0L && (now - prevReq) < START_DEBOUNCE_MS) {
                return
            }

            val intent = Intent(appContext, FileTaskService::class.java).apply {
                action = ACTION_START_OR_UPDATE
            }

            val started = runCatching {
                appContext.startForegroundService(intent)
                true
            }.getOrElse { err ->
                if (isFgsStartNotAllowed(err)) {
                    Log.w(TAG, "Background FGS start restricted; falling back to progress notification", err)
                } else {
                    Log.w(TAG, "Unable to start FileTaskService; falling back to progress notification", err)
                }
                false
            }

            if (started) {
                lastStartRequestMs.set(now)
            } else {
                lastStartRequestMs.set(0L)
                runCatching {
                    TaskNotificationManager(appContext).showOrUpdateProgress(progress)
                }
            }
        }

        /**
         * Stops the foreground service and releases the WakeLock when no other tracked
         * tasks remain active.
         */
        fun stopIfIdle(context: Context) {
            if (TaskNotificationManager.activeTaskCount() > 0) return

            val appContext = context.applicationContext
            latestProgress.set(null)
            lastStartRequestMs.set(0L)
            lastForegroundNotifyMs.set(0L)
            activeTaskId.set(null)

            activeService.getAndSet(null)?.stopSelfCleanly()
            runCatching {
                appContext.stopService(Intent(appContext, FileTaskService::class.java))
            }
        }

        private fun isFgsStartNotAllowed(err: Throwable): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                err is ForegroundServiceStartNotAllowedException
    }
}
