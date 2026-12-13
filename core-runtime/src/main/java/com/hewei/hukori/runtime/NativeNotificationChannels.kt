package com.hewei.hukori.runtime

import android.app.NotificationChannel
import android.app.NotificationManager
import android.media.AudioAttributes
import android.provider.Settings
import com.hewei.hukori.model.*

/** Finite channel presets. Existing channels belong to the user and are never rewritten. */
object NativeNotificationChannels {
    fun create(spec:NotificationSpec):NotificationChannel {
        val importance=when(spec.channel) {
            "SILENT"->NotificationManager.IMPORTANCE_LOW
            "IMPORTANT"->NotificationManager.IMPORTANCE_HIGH
            else->NotificationManager.IMPORTANCE_DEFAULT
        }
        val title=when(spec.channel) { "SILENT"->"自动化静默通知";"IMPORTANT"->"自动化重要通知";else->"自动化通知" }
        fun label(value:NotificationAlert)=when(value) { NotificationAlert.CHANNEL_DEFAULT->"默认";NotificationAlert.ON->"开";NotificationAlert.OFF->"关" }
        val customized=spec.sound!=NotificationAlert.CHANNEL_DEFAULT || spec.vibration!=NotificationAlert.CHANNEL_DEFAULT
        return NotificationChannel(NotificationSpecs.channelId(spec),if(customized)"$title · 声音${label(spec.sound)} / 振动${label(spec.vibration)}" else title,importance).apply {
            if(spec.sound!=NotificationAlert.CHANNEL_DEFAULT)setSound(
                if(spec.sound==NotificationAlert.ON)Settings.System.DEFAULT_NOTIFICATION_URI else null,
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            if(spec.vibration!=NotificationAlert.CHANNEL_DEFAULT)enableVibration(spec.vibration==NotificationAlert.ON)
        }
    }
}
