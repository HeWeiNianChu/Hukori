package com.hewei.hukori.data

import android.app.*
import android.content.Context
import android.content.Intent
import com.hewei.hukori.MainActivity
import com.hewei.hukori.model.*

internal object HukoriDownloadNotifications {
    private const val CHANNEL = "hukori.downloads"
    fun build(context: Context, task: HukoriDownloadTaskSnapshot, knownJobId: Int? = null): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "文件下载", NotificationManager.IMPORTANCE_LOW))
        val id = knownJobId ?: HukoriDownloadJobs.id(context, task.id)
        val content = PendingIntent.getActivity(context, id, Intent(context, MainActivity::class.java)
            .putExtra("hukori.downloads", true), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val active = task.state in setOf(HukoriDownloadState.QUEUED, HukoriDownloadState.RUNNING, HukoriDownloadState.VERIFYING, HukoriDownloadState.PUBLISHING)
        val builder = Notification.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(task.name.ifBlank { "文件下载" }).setContentText(task.state.label)
            .setContentIntent(content).setOnlyAlertOnce(true).setOngoing(active).setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
        if (active) builder.setProgress(1000, if (task.totalBytes > 0) ((task.downloadedBytes.toDouble() / task.totalBytes) * 1000).toInt().coerceIn(0, 1000) else 0, task.totalBytes <= 0)
        fun action(operation: HukoriDownloadOperation) {
            val intent = Intent(context, HukoriDownloadReceiver::class.java).setAction(HukoriDownloadJobs.CONTROL)
                .setData(android.net.Uri.parse("hukori-download://${task.id}/${operation.name}"))
                .putExtra("task", task.id).putExtra("operation", operation.name)
            val pending = PendingIntent.getBroadcast(context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(Notification.Action.Builder(null, operation.label, pending).build())
        }
        if (!task.state.terminal) {
            action(if (active) HukoriDownloadOperation.PAUSE else HukoriDownloadOperation.RESUME)
            action(HukoriDownloadOperation.CANCEL)
        }
        return builder.build()
    }
    fun publish(context: Context, task: HukoriDownloadTaskSnapshot) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.areNotificationsEnabled()) manager.notify(HukoriDownloadJobs.id(context, task.id), build(context, task))
    }
}
