package com.hewei.hukori.target.appservices;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.util.UUID;

/** Event-only fixture evidence in a separately installed, task-owned package. */
public final class HukoriServiceFixture extends Application {
    public static final String PACKAGE = "com.hewei.hukori.appservices.target";
    public static final String RUN = "hukori.fixture.run";
    private static final int MAX_EVENTS = 256;
    private static final int MAX_EXTRA_KEYS = 32;
    private static final int MAX_ARRAY_LENGTH = 64;
    private static final int MAX_VALUE_CHARS = 4096;
    private static volatile File root;

    @Override public void onCreate() {
        root = new File(getFilesDir(), "application-service-events");
        // Install before fixture component code; no RuntimeInit provider crash reporting.
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try { record(this, "uncaught", null, error.toString()); }
            finally { Runtime.getRuntime().halt(2); }
        });
        super.onCreate();
        if (!PACKAGE.equals(getPackageName())) throw new IllegalStateException("Unexpected fixture package");
        record(this, "application-create", null, null);
    }

    static void verify(Context context) {
        if (!PACKAGE.equals(context.getPackageName())) throw new IllegalStateException("Independent package required");
    }

    public static synchronized void record(Context context, String event, Intent intent, String detail) {
        verify(context);
        try {
            File directory = root;
            if (directory == null) directory = new File(context.getFilesDir(), "application-service-events");
            if (!directory.isDirectory() && !directory.mkdirs()) throw new IllegalStateException("Evidence directory unavailable");
            try (RandomAccessFile lockFile = new RandomAccessFile(new File(directory, "evidence.lock"), "rw");
                 FileLock ignored = lockFile.getChannel().lock()) {
                File[] files = directory.listFiles((parent, name) -> name.endsWith(".json"));
                if (files == null) throw new IllegalStateException("Cannot read own evidence directory");
                // Preserve earlier/failed evidence. Reaching the budget invalidates the run.
                if (files.length >= MAX_EVENTS) throw new IllegalStateException("Fixture evidence capacity exhausted");
                JSONObject row = new JSONObject().put("event", event).put("pid", Process.myPid())
                    .put("uid", Process.myUid()).put("elapsedNanos", SystemClock.elapsedRealtimeNanos());
                if (detail != null) row.put("detail", bounded(detail));
                if (intent != null) {
                    row.put("run", bounded(intent.getStringExtra(RUN)));
                    row.put("action", intent.getAction()); row.put("data", intent.getDataString()); row.put("mime", intent.getType());
                    row.put("flags", intent.getFlags()); row.put("component", intent.getComponent() == null ? JSONObject.NULL : intent.getComponent().flattenToString());
                    row.put("categories", new JSONArray(intent.getCategories() == null ? java.util.Collections.emptySet() : intent.getCategories()));
                    JSONObject extras = new JSONObject(); Bundle bundle = intent.getExtras();
                    if (bundle != null) {
                        if (bundle.size() > MAX_EXTRA_KEYS) throw new IllegalArgumentException("Extra key budget exceeded");
                        for (String key : bundle.keySet()) {
                            Object value = bundle.get(key);
                            JSONObject item = new JSONObject().put("class", value == null ? "null" : value.getClass().getName());
                            if (value != null && value.getClass().isArray()) {
                                int count = Array.getLength(value);
                                if (count > MAX_ARRAY_LENGTH) throw new IllegalArgumentException("Extra array budget exceeded");
                                JSONArray array = new JSONArray();
                                for (int i = 0; i < count; i++) array.put(scalar(Array.get(value, i)));
                                item.put("value", array);
                            } else item.put("value", scalar(value));
                            extras.put(bounded(key), item);
                        }
                    }
                    row.put("extras", extras);
                }
                byte[] bytes = row.toString().getBytes(StandardCharsets.UTF_8);
                if (bytes.length > 128 * 1024) throw new IllegalArgumentException("Evidence byte budget exceeded");
                File file = new File(directory, Process.myPid() + "-" + SystemClock.elapsedRealtimeNanos() + "-" + UUID.randomUUID() + ".json");
                try (FileOutputStream stream = new FileOutputStream(file)) { stream.write(bytes); }
            }
        } catch (Exception error) {
            // Evidence failure is explicit and stays local; don't trigger Android crash reporting.
            try {
                File firstFailure = new File(context.getFilesDir(), "application-service-fixture-error.txt");
                if (firstFailure.createNewFile()) {
                    try (FileOutputStream stream = new FileOutputStream(firstFailure)) {
                        stream.write(error.toString().getBytes(StandardCharsets.UTF_8));
                    }
                }
            } catch (Exception ignored) { }
        }
    }

    private static Object scalar(Object value) {
        if (value == null) return JSONObject.NULL;
        if (value instanceof String) return bounded((String) value);
        if (value instanceof Boolean || value instanceof Integer || value instanceof Long || value instanceof Float || value instanceof Double) return value;
        throw new IllegalArgumentException("Unsupported fixture Extra: " + value.getClass().getName());
    }
    private static String bounded(String value) {
        if (value != null && value.length() > MAX_VALUE_CHARS) throw new IllegalArgumentException("Evidence text budget exceeded");
        return value;
    }
}
