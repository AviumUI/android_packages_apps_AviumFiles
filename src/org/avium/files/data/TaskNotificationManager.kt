// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import org.avium.files.R
import org.avium.files.ui.FilesActivity
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android 10–16 (API 29–36) system notification manager for long-running file operations
 * (archive extraction/compression, Brotli/EROFS/EXT4/OTA packing, partition dumps,
 * sparse image unsparsing, copy/move).
 *
 * Uses pure platform SDK `NotificationManager` + `Notification.Builder` with internal
 * 250ms throttling to avoid SystemUI notification rate limiting, tracks multiple active
 * tasks with unique per-task notification and cancel PendingIntent IDs, and uses
 * thread-safe listener registration so ViewModels are never leaked statically.
 */
class TaskNotificationManager(private val context: Context) {

    private val appContext: Context = context.applicationContext
    private val notificationManager: NotificationManager? =
        appContext.getSystemService(NotificationManager::class.java)
    private val lastNotifyTimeMs = ConcurrentHashMap<String, Long>()

    @Volatile
    private var channelsCreated: Boolean = false

    init {
        ensureChannels()
    }

    private fun ensureChannels() {
        if (channelsCreated) return
        val nm = notificationManager ?: return
        runCatching {
            val progressChannel = NotificationChannel(
                CHANNEL_ID,
                appContext.getString(R.string.task_notif_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            }
            val doneChannel = NotificationChannel(
                CHANNEL_DONE_ID,
                appContext.getString(R.string.task_notif_done_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                setShowBadge(true)
            }
            nm.createNotificationChannel(progressChannel)
            nm.createNotificationChannel(doneChannel)
            channelsCreated = true
        }
    }

    fun canPostNotifications(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Builds the rich progress notification (title, percentage subtext, live speed,
     * bytes / item counts, ETA, current file name, and per-task Cancel action).
     * Publicly exposed so [FileTaskService] can present the exact same notification
     * for `startForeground(...)`.
     */
    fun buildProgressNotification(progress: OperationProgress): Notification {
        ensureChannels()

        val taskId = cleanTaskId(progress.id)
        val cancelRequestCode = notificationIdFor(taskId)
        val contentText = buildProgressContentText(progress)
        val progressVal = (progress.fraction * PROGRESS_MAX).toInt().coerceIn(0, PROGRESS_MAX)

        val builder = Notification.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_archive)
            .setContentTitle(progress.label.ifBlank { appContext.getString(R.string.app_name) })
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setProgress(PROGRESS_MAX, progressVal, progress.isIndeterminate)
            .setContentIntent(buildOpenActivityIntent())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        if (!progress.isIndeterminate) {
            val pct = (progress.fraction * 100f).toInt().coerceIn(0, 100)
            builder.setSubText("$pct%")
        }

        if (progress.cancellable) {
            val cancelIntent = Intent(appContext, TaskCancelReceiver::class.java).apply {
                action = ACTION_CANCEL_TASK
                putExtra(EXTRA_TASK_ID, taskId)
                data = Uri.Builder()
                    .scheme("aviumfiles")
                    .authority("cancel")
                    .appendPath(taskId)
                    .build()
            }
            val cancelPendingIntent = PendingIntent.getBroadcast(
                appContext,
                cancelRequestCode,
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val cancelAction = Notification.Action.Builder(
                Icon.createWithResource(appContext, R.drawable.ic_close),
                appContext.getString(R.string.action_cancel),
                cancelPendingIntent,
            ).build()
            builder.addAction(cancelAction)
        }

        return builder.build()
    }

    fun showOrUpdateProgress(progress: OperationProgress) {
        val taskId = cleanTaskId(progress.id)
        val notifId = trackActiveTask(taskId)

        // If FileTaskService is already hosting this task in the foreground,
        // update the foreground notification in place instead of posting a duplicate.
        if (FileTaskService.isDisplayingTask(taskId)) {
            FileTaskService.updateRunningIfActive(progress)
            return
        }

        if (!canPostNotifications()) return
        val nm = notificationManager ?: return
        ensureChannels()

        val now = SystemClock.elapsedRealtime()
        val last = lastNotifyTimeMs[taskId] ?: 0L
        val isCompleteEdge = !progress.isIndeterminate && progress.fraction >= 1f
        if (last != 0L && !isCompleteEdge && (now - last) < NOTIFY_THROTTLE_MS) {
            return
        }
        lastNotifyTimeMs[taskId] = now

        val notification = buildProgressNotification(progress)
        runCatching { nm.notify(notifId, notification) }
    }

    fun showCompleted(
        taskId: String,
        title: String,
        message: String,
        isError: Boolean = false,
    ) {
        val cleanId = cleanTaskId(taskId)
        cancelNotification(cleanId)
        if (!canPostNotifications()) return
        val nm = notificationManager ?: return
        ensureChannels()

        val doneNotifId = completedNotificationId(cleanId)
        val builder = Notification.Builder(appContext, CHANNEL_DONE_ID)
            .setSmallIcon(if (isError) R.drawable.ic_info else R.drawable.ic_check)
            .setContentTitle(title.ifBlank { appContext.getString(R.string.app_name) })
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setOngoing(false)
            .setAutoCancel(true)
            .setCategory(if (isError) Notification.CATEGORY_ERROR else Notification.CATEGORY_STATUS)
            .setContentIntent(buildOpenActivityIntent())

        runCatching { nm.notify(doneNotifId, builder.build()) }
    }

    fun cancelNotification(taskId: String) {
        val cleanId = cleanTaskId(taskId)
        lastNotifyTimeMs.remove(cleanId)
        val notifId = activeTaskNotifIds.remove(cleanId) ?: stableProgressNotificationId(cleanId)
        val nm = notificationManager ?: return
        runCatching { nm.cancel(notifId) }
    }

    fun cancelAllProgressNotifications() {
        val nm = notificationManager
        val entries = activeTaskNotifIds.entries.toList()
        activeTaskNotifIds.clear()
        lastNotifyTimeMs.clear()
        if (nm != null) {
            for ((_, notifId) in entries) {
                runCatching { nm.cancel(notifId) }
            }
        }
    }

    fun activeTaskCount(): Int = activeTaskNotifIds.size

    fun activeTaskIds(): Set<String> = activeTaskNotifIds.keys.toSet()

    fun notificationIdFor(taskId: String): Int {
        val cleanId = cleanTaskId(taskId)
        return activeTaskNotifIds[cleanId] ?: stableProgressNotificationId(cleanId)
    }

    internal fun cancelStandaloneProgressOnly(taskId: String) {
        val cleanId = cleanTaskId(taskId)
        val notifId = activeTaskNotifIds[cleanId] ?: stableProgressNotificationId(cleanId)
        val nm = notificationManager ?: return
        runCatching { nm.cancel(notifId) }
    }

    private fun buildOpenActivityIntent(): PendingIntent {
        val intent = Intent(appContext, FilesActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            appContext,
            CONTENT_PI_REQ_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildProgressContentText(progress: OperationProgress): String {
        val parts = ArrayList<String>(4)
        if (progress.speedBytesPerSec > 0L) {
            parts.add(
                appContext.getString(
                    R.string.task_speed_format,
                    FileRepository.formatFileSize(progress.speedBytesPerSec),
                ),
            )
        }
        if (progress.totalBytes > 0L) {
            val doneStr = FileRepository.formatFileSize(progress.bytesProcessed.coerceAtLeast(0L))
            val totalStr = FileRepository.formatFileSize(progress.totalBytes)
            parts.add("$doneStr / $totalStr")
        } else if (progress.total > 0) {
            val pct = (progress.fraction * 100f).toInt().coerceIn(0, 100)
            parts.add("$pct% · ${progress.current}/${progress.total}")
        }
        if (progress.etaSeconds > 0L) {
            val etaStr = if (progress.etaSeconds >= 60L) {
                appContext.getString(
                    R.string.task_eta_minutes,
                    progress.etaSeconds / 60L,
                    progress.etaSeconds % 60L,
                )
            } else {
                appContext.getString(R.string.task_eta_seconds, progress.etaSeconds)
            }
            parts.add(etaStr)
        }
        if (progress.currentFileName.isNotBlank()) {
            parts.add(progress.currentFileName)
        }
        return if (parts.isNotEmpty()) {
            parts.joinToString(" · ")
        } else {
            progress.label
        }
    }

    private fun completedNotificationId(taskId: String): Int =
        DONE_ID_BASE + (taskId.hashCode() and 0x0FFF)

    companion object {
        const val CHANNEL_ID = "avium_files_task_progress"
        const val CHANNEL_DONE_ID = "avium_files_task_done"
        const val ACTION_CANCEL_TASK = "org.avium.files.ACTION_CANCEL_TASK"
        const val EXTRA_TASK_ID = "extra_task_id"
        const val DEFAULT_TASK_ID = "active"
        const val FOREGROUND_NOTIF_ID = 40_900

        private const val NOTIFY_THROTTLE_MS = 250L
        private const val PROGRESS_MAX = 1000
        private const val PROGRESS_ID_BASE = 41_000
        private const val PROGRESS_ID_SPAN = 4000
        private const val DONE_ID_BASE = 45_000
        private const val CONTENT_PI_REQ_CODE = 40_001

        private val cancelListeners = CopyOnWriteArraySet<(String) -> Unit>()
        private val activeTaskNotifIds = ConcurrentHashMap<String, Int>()
        private val nextNotifOffset = AtomicInteger(0)

        @Volatile
        private var legacyCancelListenerRef: WeakReference<(String) -> Unit>? = null

        @Deprecated(
            message = "Use registerCancelListener / unregisterCancelListener to avoid static ViewModel leaks.",
            replaceWith = ReplaceWith("registerCancelListener(listener)"),
        )
        var onCancelRequested: ((String) -> Unit)?
            get() = legacyCancelListenerRef?.get()
            set(value) {
                legacyCancelListenerRef = value?.let { WeakReference(it) }
            }

        fun registerCancelListener(listener: (String) -> Unit) {
            cancelListeners.add(listener)
        }

        fun unregisterCancelListener(listener: (String) -> Unit) {
            cancelListeners.remove(listener)
        }

        fun activeTaskCount(): Int = activeTaskNotifIds.size

        fun activeTaskIds(): Set<String> = activeTaskNotifIds.keys.toSet()

        internal fun cleanTaskId(taskId: String): String =
            taskId.ifBlank { DEFAULT_TASK_ID }

        internal fun trackActiveTask(taskId: String): Int {
            val cleanId = cleanTaskId(taskId)
            return activeTaskNotifIds.computeIfAbsent(cleanId) { allocateProgressNotifId() }
        }

        internal fun untrackActiveTask(taskId: String): Int? =
            activeTaskNotifIds.remove(cleanTaskId(taskId))

        internal fun dispatchCancel(taskId: String) {
            val cleanId = cleanTaskId(taskId)
            cancelListeners.forEach { listener ->
                runCatching { listener.invoke(cleanId) }
            }
            val legacy = legacyCancelListenerRef?.get()
            if (legacy != null && legacy !in cancelListeners) {
                runCatching { legacy.invoke(cleanId) }
            }
        }

        private fun allocateProgressNotifId(): Int {
            val usedIds = activeTaskNotifIds.values.toHashSet()
            repeat(PROGRESS_ID_SPAN) {
                val candidate = PROGRESS_ID_BASE +
                    ((nextNotifOffset.getAndIncrement() and 0x7FFF_FFFF) % PROGRESS_ID_SPAN)
                if (candidate !in usedIds) return candidate
            }
            return PROGRESS_ID_BASE + ((nextNotifOffset.getAndIncrement() and 0x7FFF_FFFF) % PROGRESS_ID_SPAN)
        }

        private fun stableProgressNotificationId(taskId: String): Int =
            PROGRESS_ID_BASE + (taskId.hashCode() and 0x0FFF)
    }
}

class TaskCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TaskNotificationManager.ACTION_CANCEL_TASK) return
        val taskId = intent.getStringExtra(TaskNotificationManager.EXTRA_TASK_ID)
            ?.takeIf { it.isNotBlank() }
            ?: TaskNotificationManager.DEFAULT_TASK_ID
        TaskNotificationManager.dispatchCancel(taskId)
    }
}
