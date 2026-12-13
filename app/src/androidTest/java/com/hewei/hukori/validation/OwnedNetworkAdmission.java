package com.hewei.hukori.validation;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.WindowManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Foreground admission for owned network fixtures; never changes network or background policy. */
final class OwnedNetworkAdmission implements AutoCloseable {
    private final Instrumentation runner;
    private final Context context;
    private final Application app;
    private final ConnectivityManager connectivity;
    private final JSONObject evidence;
    private final String owner = UUID.randomUUID().toString();
    private final JSONArray events = new JSONArray();
    private final CompletableFuture<Void> ready = new CompletableFuture<>(), destroyed = new CompletableFuture<>();
    private final CompletableFuture<Activity> created = new CompletableFuture<>();
    private volatile Activity activity;
    private boolean launchRequested, stopping;
    private Network observed;
    private NetworkCapabilities capabilities;
    private volatile boolean resumed;
    private boolean blocked = true, blockedKnown, registered, lifecycleRegistered, closed;
    private final ConnectivityManager.NetworkCallback network = new ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(Network value) {
            observed = value; capabilities = null; blockedKnown = false; record("available");
        }
        @Override public void onCapabilitiesChanged(Network value, NetworkCapabilities caps) {
            if (value.equals(observed)) { capabilities = new NetworkCapabilities(caps); record("capabilities"); admit(); }
        }
        @Override public void onBlockedStatusChanged(Network value, boolean valueBlocked) {
            if (value.equals(observed)) { blocked = valueBlocked; blockedKnown = true; record("blocked"); admit(); }
        }
        @Override public void onLost(Network value) {
            if (value.equals(observed)) { observed = null; capabilities = null; record("lost"); }
        }
    };
    private final Application.ActivityLifecycleCallbacks lifecycle = new Application.ActivityLifecycleCallbacks() {
        @Override public void onActivityCreated(Activity value, Bundle saved) {
            if (!owner.equals(value.getIntent().getStringExtra("hukoriNetworkAdmissionOwner"))) return;
            activity = value;
            created.complete(value);
            if (stopping) { value.finishAndRemoveTask(); return; }
            value.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (Build.VERSION.SDK_INT >= 27) { value.setTurnScreenOn(true); value.setShowWhenLocked(true); }
            else value.getWindow().addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        }
        @Override public void onActivityResumed(Activity value) { if (value == activity) { resumed = true; record("activity-resumed"); admit(); } }
        @Override public void onActivityPaused(Activity value) { if (value == activity) { resumed = false; record("activity-paused"); } }
        @Override public void onActivityDestroyed(Activity value) { if (value == activity) { resumed = false; destroyed.complete(null); } }
        @Override public void onActivityStarted(Activity value) { }
        @Override public void onActivityStopped(Activity value) { }
        @Override public void onActivitySaveInstanceState(Activity value, Bundle saved) { }
    };
    OwnedNetworkAdmission(Instrumentation runner, JSONObject evidence) {
        this.runner = runner; this.evidence = evidence; context = runner.getTargetContext();
        app = (Application) context.getApplicationContext();
        connectivity = context.getSystemService(ConnectivityManager.class);
    }
    private void onMain(Runnable work) throws Exception {
        java.util.concurrent.atomic.AtomicReference<Throwable> failure = new java.util.concurrent.atomic.AtomicReference<>();
        runner.runOnMainSync(() -> { try { work.run(); } catch (Throwable error) { failure.set(error); } });
        if (failure.get() != null) throw new Exception("Owned foreground main operation failed", failure.get());
    }
    void start() throws Exception {
        evidence.put("before", snapshot());
        onMain(() -> {
            app.registerActivityLifecycleCallbacks(lifecycle); lifecycleRegistered = true;
            connectivity.registerDefaultNetworkCallback(network, new Handler(Looper.getMainLooper())); registered = true;
        });
        // startActivitySync has an unbounded wait and can reuse a singleTop Activity whose
        // owner extra belongs to an earlier run. A separate owned task plus lifecycle events
        // gives this fixture a bounded admission and leaves other tasks untouched.
        onMain(() -> {
            context.startActivity(new Intent().setComponent(new ComponentName(context.getPackageName(), "com.hewei.hukori.MainActivity"))
                    .putExtra("hukoriNetworkAdmissionOwner", owner)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK));
            launchRequested = true;
        });
        ready.get(20, TimeUnit.SECONDS);
        if (activity == null) throw new IllegalStateException("Activity ownership was not observed");
        evidence.put("afterActivity", snapshot());
        JSONObject admitted = snapshot(); evidence.put("admitted", admitted);
        if (!admitted.getBoolean("internet") || !admitted.getBoolean("activityResumed"))
            throw new IllegalStateException("Foreground network admission changed: " + admitted);
    }
    private void admit() {
        // API 29+ supplies blocked status with the initial callback. No periodic status reads.
        if (!stopping && resumed && capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && (Build.VERSION.SDK_INT < 29 || (blockedKnown && !blocked))) ready.complete(null);
    }
    private void record(String event) {
        try {
            synchronized (events) {
                if (events.length() < 64) events.put(new JSONObject().put("event", event).put("elapsedMs", SystemClock.elapsedRealtime())
                        .put("network", observed == null ? JSONObject.NULL : observed.getNetworkHandle())
                        .put("blockedKnown", blockedKnown).put("blocked", blocked).put("activityResumed", resumed)
                        .put("capabilities", capabilities == null ? JSONObject.NULL : capabilities.toString()));
            }
        } catch (Exception error) { ready.completeExceptionally(error); }
    }
    private JSONObject snapshot() throws Exception {
        Network value = connectivity.getActiveNetwork();
        NetworkCapabilities caps = value == null ? null : connectivity.getNetworkCapabilities(value);
        ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo(); ActivityManager.getMyMemoryState(info);
        return new JSONObject().put("elapsedMs", SystemClock.elapsedRealtime()).put("uid", android.os.Process.myUid())
                .put("pid", android.os.Process.myPid()).put("importance", info.importance).put("activityResumed", resumed)
                .put("defaultNetwork", value == null ? JSONObject.NULL : value.getNetworkHandle())
                .put("internet", caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                .put("validated", caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                .put("vpn", caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN))
                .put("backgroundRestriction", connectivity.getRestrictBackgroundStatus());
    }
    Activity ownedActivity() { return activity; }
    JSONObject leaveForeground() throws Exception {
        if (activity == null || closed) throw new IllegalStateException("No owned Activity to finish");
        onMain(() -> activity.finishAndRemoveTask()); destroyed.get(10, TimeUnit.SECONDS);
        JSONObject value = snapshot().put("activityDestroyed", destroyed.isDone());
        evidence.put("afterOwnedActivityExit", value);
        if (resumed || !destroyed.isDone() || value.getInt("importance") < ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE)
            throw new IllegalStateException("Owned caller is still foreground: " + value);
        return value;
    }
    @Override public void close() throws Exception {
        if (closed) return;
        Throwable failure = null;
        try { evidence.put("after", snapshot()); } catch (Throwable error) { failure = error; }
        try { onMain(() -> stopping = true); }
        catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        try { if (registered) onMain(() -> { connectivity.unregisterNetworkCallback(network); registered = false; }); }
        catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        try {
            if (launchRequested && activity == null) created.get(10, TimeUnit.SECONDS);
            if (activity != null) { onMain(() -> activity.finishAndRemoveTask()); destroyed.get(10, TimeUnit.SECONDS); }
        } catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        try { if (lifecycleRegistered && (!launchRequested || destroyed.isDone())) onMain(() -> { app.unregisterActivityLifecycleCallbacks(lifecycle); lifecycleRegistered = false; }); }
        catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); }
        synchronized (events) { evidence.put("events", new JSONArray(events.toString())); }
        evidence.put("callbackReleased", !registered).put("lifecycleReleased", !lifecycleRegistered)
                .put("activityDestroyed", !launchRequested || destroyed.isDone());
        if (lifecycleRegistered && failure == null) failure = new IllegalStateException("Owned Activity cleanup remains pending");
        closed = failure == null;
        if (closed) activity = null;
        if (failure != null) throw new Exception("Owned network admission cleanup failed", failure);
    }
}
