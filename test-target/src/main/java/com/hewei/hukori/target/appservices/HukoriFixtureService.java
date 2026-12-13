package com.hewei.hukori.target.appservices;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;

/** Never restarts itself. Bound/start lifetimes are observable independently. */
public class HukoriFixtureService extends Service {
    private final IBinder binder = new Binder();
    protected Intent lastIntent;
    @Override public void onCreate() { super.onCreate(); HukoriServiceFixture.verify(this); HukoriServiceFixture.record(this, "service-create", null, getClass().getSimpleName()); }
    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        lastIntent = intent; HukoriServiceFixture.record(this, "service-start", intent, Integer.toString(startId));
        return START_NOT_STICKY;
    }
    @Override public IBinder onBind(Intent intent) { lastIntent = intent; HukoriServiceFixture.record(this, "service-bind", intent, null); return binder; }
    @Override public boolean onUnbind(Intent intent) { HukoriServiceFixture.record(this, "service-unbind", intent, null); return false; }
    @Override public void onDestroy() {
        try { HukoriServiceFixture.record(this, "service-destroy", lastIntent, getClass().getSimpleName()); lastIntent = null; }
        finally { super.onDestroy(); }
    }
}
