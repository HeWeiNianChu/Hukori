package com.hewei.hukori.target.appservices;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

/** Explicit short foreground-service fixture; no worker thread or recurring work. */
public final class HukoriFixtureForegroundService extends HukoriFixtureService {
    private static final String CHANNEL = "application-service-fixture";
    private boolean deadlineArmed;
    private final Handler deadlineHandler = new Handler(Looper.getMainLooper());
    private final Runnable deadline = () -> {
        HukoriServiceFixture.record(this, "foreground-fixture-deadline", lastIntent, "60000ms");
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
    };
    @Override public void onCreate() {
        super.onCreate();
        deadlineArmed = deadlineHandler.postDelayed(deadline, 60000);
        if (!deadlineArmed) {
            HukoriServiceFixture.record(this, "foreground-deadline-registration-failed", null, null);
            stopSelf();
        }
    }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!deadlineArmed) { stopSelf(startId); return START_NOT_STICKY; }
        try {
            getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(CHANNEL, "应弦服务验证", NotificationManager.IMPORTANCE_LOW));
            startForeground(23013, new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("应弦服务验证").setContentText("独立测试服务").build());
            return super.onStartCommand(intent, flags, startId);
        } catch (RuntimeException error) {
            HukoriServiceFixture.record(this, "foreground-rejected", intent, error.toString()); stopSelf(startId); return START_NOT_STICKY;
        }
    }
    @Override public void onTimeout(int startId) {
        HukoriServiceFixture.record(this, "foreground-timeout", lastIntent, Integer.toString(startId)); stopSelf(startId);
    }
    @Override public void onDestroy() {
        try { deadlineHandler.removeCallbacks(deadline); stopForeground(STOP_FOREGROUND_REMOVE); }
        finally { super.onDestroy(); }
    }
}
