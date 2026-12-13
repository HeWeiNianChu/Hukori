package com.hewei.hukori.target.appservices;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;

/** Blank owned window with explicit bind/unbind commands for lifecycle evidence. */
public final class HukoriFixtureActivity extends Activity {
    private boolean bound;
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) { HukoriServiceFixture.record(HukoriFixtureActivity.this, "service-connected", getIntent(), name.flattenToString()); }
        @Override public void onServiceDisconnected(ComponentName name) { HukoriServiceFixture.record(HukoriFixtureActivity.this, "service-disconnected", getIntent(), name.flattenToString()); }
        @Override public void onBindingDied(ComponentName name) { HukoriServiceFixture.record(HukoriFixtureActivity.this, "binding-died", getIntent(), name.flattenToString()); }
        @Override public void onNullBinding(ComponentName name) { HukoriServiceFixture.record(HukoriFixtureActivity.this, "null-binding", getIntent(), name.flattenToString()); }
    };
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved); HukoriServiceFixture.verify(this);
        HukoriServiceFixture.record(this, "activity-create", getIntent(), null); command(getIntent());
    }
    @Override public void onNewIntent(Intent intent) {
        super.onNewIntent(intent); setIntent(intent);
        HukoriServiceFixture.record(this, "activity-new-intent", intent, null); command(intent);
    }
    @Override public void onResume() { super.onResume(); HukoriServiceFixture.record(this, "activity-resume", getIntent(), null); }
    @Override public void onPause() { HukoriServiceFixture.record(this, "activity-pause", getIntent(), null); super.onPause(); }
    @Override public void onWindowFocusChanged(boolean focused) { super.onWindowFocusChanged(focused); HukoriServiceFixture.record(this, "window-focus", getIntent(), Boolean.toString(focused)); }
    private void command(Intent intent) {
        String command = intent == null ? null : intent.getStringExtra("hukori.fixture.command");
        if ("bind".equals(command) && !bound) {
            Intent service = new Intent(this, HukoriFixtureService.class);
            service.putExtra(HukoriServiceFixture.RUN, intent.getStringExtra(HukoriServiceFixture.RUN));
            bound = bindService(service, connection, BIND_AUTO_CREATE);
            HukoriServiceFixture.record(this, "bind-submitted", intent, Boolean.toString(bound));
        } else if ("unbind".equals(command)) releaseBinding();
        else if ("finish".equals(command)) finish();
    }
    private void releaseBinding() {
        if (bound) { unbindService(connection); bound = false; HukoriServiceFixture.record(this, "unbind-submitted", getIntent(), null); }
    }
    @Override public void onDestroy() {
        try { releaseBinding(); HukoriServiceFixture.record(this, "activity-destroy", getIntent(), null); }
        finally { super.onDestroy(); }
    }
}
