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
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import org.avium.files.R
import org.avium.files.ui.FilesActivity
import java.util.concurrent.ConcurrentHashMap

/**
 * Android 10鈥?6 (API 29鈥?6) system notification manager for long-running file operations
 * (archive extraction/compression, partition dumps, sparse image unsparsing, copy/move).
 *
 * Uses pure platform SDK `NotificationManager` + `Notification.Builder` with internal
 * 250ms throttling to avoid SystemUI notification rate limiting.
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

    fun showOrUpdateProgress(progress: OperationProgress) {
        if (!canPostNotifications()) return
        val nm = notificationManager ?: return
        ensureChannels()

        val taskId = progress.id.ifBlank { DEFAULT_TASK_ID }
        val now = SystemClock.elapsedRealtime()
        val last = lastNotifyTimeMs[taskId] ?: 0L
        val isCompleteEdge = !progress.isIndeterminate && progress.fraction >= 1f
        if (last != 0L && !isCompleteEdge && (now - last) < NOTIFY_THROTTLE_MS) {
            return
        }
        lastNotifyTimeMs[taskId] = now

        val notifId = progressNotificationId(taskId)
        val contentText = buildProgressContentText(progress)
        val progressMax = 1000
        val progressVal = (progress.fraction * progressMax).toInt().coerceIn(0, progressMax)

        val builder = Notification.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_archive)
            .setContentTitle(progress.label.ifBlank { appContext.getString(R.string.app_name) })
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setProgress(progressMax, progressVal, progress.isIndeterminate)
            .setContentIntent(buildOpenActivityIntent())

        if (!progress.isIndeterminate) {
            val pct = (progress.fraction * 100f).toInt().coerceIn(0, 100)
            builder.setSubText("$pct%")
        }

        if (progress.cancellable) {
            val cancelIntent = Intent(appContext, TaskCancelReceiver::class.java).apply {
                action = ACTION_CANCEL_TASK
                putExtra(EXTRA_TASK_ID, taskId)
            }
            val cancelPendingIntent = PendingIntent.getBroadcast(
                appContext,
                notifId,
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

        runCatching { nm.notify(notifId, builder.build()) }
    }

    fun showCompleted(
        taskId: String,
        title: String,
        message: String,
        isError: Boolean = false,
    ) {
        val cleanId = taskId.ifBlank { DEFAULT_TASK_ID }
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
        val cleanId = taskId.ifBlank { DEFAULT_TASK_ID }
        lastNotifyTimeMs.remove(cleanId)
        val nm = notificationManager ?: return
        runCatching { nm.cancel(progressNotificationId(cleanId)) }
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
            parts.add("$pct% 路 ${progress.current}/${progress.total}")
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
            parts.joinToString(" 路 ")
        } else {
            progress.label
        }
    }

    private fun progressNotificationId(taskId: String): Int =
        PROGRESS_ID_BASE + (taskId.hashCode() and 0x0FFF)

    private fun completedNotificationId(taskId: String): Int =
        DONE_ID_BASE + (taskId.hashCode() and 0x0FFF)

    companion object {
        const val CHANNEL_ID = "avium_files_task_progress"
        const val CHANNEL_DONE_ID = "avium_files_task_done"
        const val ACTION_CANCEL_TASK = "org.avium.files.ACTION_CANCEL_TASK"
        const val EXTRA_TASK_ID = "extra_task_id"
        const val DEFAULT_TASK_ID = "active"

        private const val NOTIFY_THROTTLE_MS = 250L
        private const val PROGRESS_ID_BASE = 41_000
        private const val DONE_ID_BASE = 45_000
        private const val CONTENT_PI_REQ_CODE = 40_001

        @Volatile
        var onCancelRequested: ((String) -> Unit)? = null
    }
}

class TaskCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != TaskNotificationManager.ACTION_CANCEL_TASK) return
        val taskId = intent.getStringExtra(TaskNotificationManager.EXTRA_TASK_ID)
            ?: TaskNotificationManager.DEFAULT_TASK_ID
        TaskNotificationManager.onCancelRequested?.invoke(taskId)
    }
}
