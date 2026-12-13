package com.hewei.hukori.screentools.worker

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject

/** A pin deadline is one business alarm, not periodic database scanning. */
internal class HukoriToolReminders(private val context: Context, private val repository: HukoriToolRepository) {
    private val alarm get() = requireNotNull(context.getSystemService(AlarmManager::class.java))
    private fun intent(id: String, time: Long) = Intent(context, HukoriPinReminderReceiver::class.java).apply {
        action = ACTION_FIRE
        data = Uri.Builder().scheme("hukori-pin").authority("reminder").appendPath(id).build()
        putExtra("pinId", id); putExtra("triggerAt", time)
    }
    private fun pending(id: String, time: Long) = PendingIntent.getBroadcast(context, 0, intent(id, time), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun set(id: String, time: Long): JSONObject = HukoriToolItemLocks.withItem("pin:$id") { setLocked(id, time) }
    private fun setLocked(id: String, time: Long): JSONObject {
        require(time >= 0)
        if (time > 0) {
            check(NotificationManagerCompat.from(context).areNotificationsEnabled()) { "请先允许应弦发送通知，再设置 Pin 提醒" }
            require(repository.reminders().count { it.getString("id") != id } < 128) { "Pin 提醒数量已达到上限" }
        }
        val old = requireNotNull(repository.find(id)) { "Pin 已不存在" }.getLong("reminderAt")
        repository.update(id, "reminderAt", time)
        try { if (time == 0L) cancel(id) else schedule(id, time) }
        catch (error: Throwable) {
            // A stale alarm is harmless: delivery checks the exact stored deadline before posting.
            try { if (repository.find(id)?.optLong("reminderAt") == time) repository.update(id, "reminderAt", old) }
            catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
        return requireNotNull(repository.find(id)).put("reminderTiming", "ONE_SHOT_INEXACT")
    }
    private fun schedule(id: String, time: Long) {
        // GestureEVO's OneTimeWorkRequest is best-effort too. Do not silently require exact-alarm
        // privileges or claim an exact wall-clock guarantee unavailable to this app identity.
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, pending(id, time))
    }
    fun cancel(id: String) {
        pending(id, 0).also { alarm.cancel(it); it.cancel() }
        context.getSystemService(NotificationManager::class.java)?.cancel("hukori-pin-$id", 0)
    }
    fun restore() {
        var failure: Throwable? = null
        repository.reminders().forEach { pin ->
            try { HukoriToolItemLocks.withItem("pin:${pin.getString("id")}") {
                val current = repository.find(pin.getString("id"))
                if (current != null && current.getLong("reminderAt") > 0) schedule(current.getString("id"), current.getLong("reminderAt"))
            } } catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error) }
        }
        failure?.let { throw it }
    }
    fun fire(id: String, expected: Long) = HukoriToolItemLocks.withItem("pin:$id") { fireLocked(id, expected) }
    private fun fireLocked(id: String, expected: Long) {
        val item = repository.find(id) ?: return
        if (expected <= 0 || item.getLong("reminderAt") != expected) return
        check(NotificationManagerCompat.from(context).areNotificationsEnabled()) { "Pin 提醒到期，但通知权限不可用" }
        if (Build.VERSION.SDK_INT >= 33) check(context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) { "未授予通知权限" }
        if (!repository.claimReminder(id, expected)) return
        val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Pin 提醒", NotificationManager.IMPORTANCE_HIGH))
        val launch = requireNotNull(context.packageManager.getLaunchIntentForPackage(context.packageName)).apply {
            putExtra("hukoriScreenToolPinId", id)
            data = Uri.Builder().scheme("hukori-pin").authority("open").appendPath(id).build()
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val builder = NotificationCompat.Builder(context, CHANNEL).setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("Pin 提醒").setContentText(if (item.getString("type") == "TEXT") item.getString("text").take(4096) else "图片提醒")
            .setAutoCancel(true).setContentIntent(PendingIntent.getActivity(context, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        var preview: android.graphics.Bitmap? = null
        try {
            if (item.getString("type") == "IMAGE") {
                val file = HukoriToolImageStore(context).file(item.getString("imageId"))
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, bounds)
                var sample = 1
                while (bounds.outWidth / sample > 1024 || bounds.outHeight / sample > 1024) sample *= 2
                preview = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
                preview?.let { builder.setStyle(NotificationCompat.BigPictureStyle().bigPicture(it)) }
            } else builder.setStyle(NotificationCompat.BigTextStyle().bigText(item.getString("text").take(8192)))
            manager.notify("hukori-pin-$id", 0, builder.build())
        } finally { preview?.recycle() }
    }
    companion object {
        const val ACTION_FIRE = "com.hewei.hukori.screen_tools.PIN_REMINDER"
        private const val CHANNEL = "hukori-screen-tools-pin-reminders"
    }
}

/** Receipt only: database, image decoding and notification Binder work belongs to JobService. */
class HukoriPinReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val diagnostics = HukoriWorkerDiagnostics(context.applicationContext)
        try {
            val event = Intent().apply { action = intent.action }
            when (intent.action) {
                HukoriToolReminders.ACTION_FIRE -> {
                    val id = requireNotNull(intent.getStringExtra("pinId"))
                    require(id.matches(HukoriToolRepository.IMAGE_ID))
                    event.putExtra("pinId", id); event.putExtra("triggerAt", intent.getLongExtra("triggerAt", -1))
                }
                HukoriToolGallery.ACTION_EXPIRE -> {
                    val id = requireNotNull(intent.getStringExtra("exportId"))
                    require(id.matches(HukoriToolRepository.IMAGE_ID))
                    event.putExtra("exportId", id); event.putExtra("deleteAt", intent.getLongExtra("deleteAt", -1))
                }
                Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_USER_UNLOCKED, Intent.ACTION_TIME_CHANGED -> Unit
                else -> return
            }
            HukoriToolDeadlineService.enqueue(context, event)
        } catch (error: Throwable) { diagnostics.record(error) }
    }
}
