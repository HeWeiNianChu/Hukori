package com.hewei.hukori.screentools.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject

internal class HukoriToolNotifications(private val context: Context) {
    fun enabled() = NotificationManagerCompat.from(context).areNotificationsEnabled()
    fun image(bitmap: Bitmap, image: JSONObject, preferences: JSONObject, ensureActive: () -> Unit): JSONObject {
        check(enabled()) { "请先允许应弦发送通知" }
        val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "钉图", NotificationManager.IMPORTANCE_HIGH))
        val uri = Uri.parse(image.getString("uri"))
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/png").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData("应弦图片", arrayOf("image/png"), ClipData.Item(uri))
        }
        val scale = minOf(1f, 1024f / maxOf(bitmap.width, bitmap.height))
        val preview = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1), true)
        try {
            val seconds = preferences.optInt("key_notification_image_display_seconds", 6).coerceIn(1, 300)
            val notification = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_gallery).setContentTitle("图片")
                .setStyle(NotificationCompat.BigPictureStyle().bigPicture(preview))
                .setAutoCancel(true).setTimeoutAfter(seconds * 1000L)
                .setContentIntent(PendingIntent.getActivity(context, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).build()
            ensureActive()
            manager.notify("hukori-tool-picture", 0, notification)
            return image.put("posted", true).put("displaySeconds", seconds)
        } finally { if (preview !== bitmap) preview.recycle() }
    }
    private companion object { const val CHANNEL = "hukori-screen-tools-pictures" }
}
