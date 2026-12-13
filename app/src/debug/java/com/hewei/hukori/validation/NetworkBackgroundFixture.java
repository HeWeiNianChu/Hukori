package com.hewei.hukori.validation;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.*;
import android.os.*;
import com.hewei.hukori.ipc.IHukoriNetworkCallback;
import com.hewei.hukori.ipc.IHukoriNetworkHost;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Debug-only ordinary Activity. No instrumentation, foreground service, system binding or policy write. */
public final class NetworkBackgroundFixture extends Activity {
    private static boolean ownedPackage(String value) {
        return "com.hewei.hukori.network.editorcheck".equals(value)
            || "com.hewei.hukori.networkverify.editorcheck".equals(value);
    }
    private static final AtomicBoolean ACTIVE = new AtomicBoolean();
    private final CompletableFuture<Void> resumed = new CompletableFuture<>(), destroyed = new CompletableFuture<>();
    private Probe probe;
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        try {
            if (!ownedPackage(getPackageName()) || !ACTIVE.compareAndSet(false, true)) { finish(); return; }
            String owner = getIntent().getStringExtra("owner");
            require(owner != null && UUID.fromString(owner).toString().equals(owner), "Owned UUID required");
            int port = getIntent().getIntExtra("port", 0);
            require(port >= 1024 && port <= 65535, "Owned loopback port required");
            probe = new Probe(getApplicationContext(), owner, port, resumed, destroyed);
            // This reference is cleared immediately after finishing; work only retains application context.
            probe.activity = this;
            new Thread(probe, "hukori-background-acceptance").start();
        } catch (Throwable error) {
            try (FileOutputStream out = new FileOutputStream(new File(getCacheDir(), "hukori-background-startup.txt"), true)) {
                out.write(android.util.Log.getStackTraceString(error).getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) { }
            ACTIVE.set(false); finish();
        }
    }
    @Override public void onResume() { super.onResume(); resumed.complete(null); }
    @Override public void onDestroy() { super.onDestroy(); destroyed.complete(null); }
    private static void require(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
    private static JSONObject json(Object... values) throws JSONException {
        JSONObject object = new JSONObject(); for (int i = 0; i < values.length; i += 2) object.put((String) values[i], values[i + 1]); return object;
    }
    private static final class Reply {
        final String kind; final JSONObject value;
        Reply(String kind, String payload) throws JSONException { this.kind = kind; value = new JSONObject(payload); }
    }
    private static final class Probe implements Runnable {
        final Context context; final String owner, base; final File root;
        final CompletableFuture<Void> resumed, destroyed;
        final Handler main = new Handler(Looper.getMainLooper());
        final CompletableFuture<IHukoriNetworkHost> connected = new CompletableFuture<>();
        final Map<String, CompletableFuture<Reply>> calls = new ConcurrentHashMap<>();
        final AtomicReference<Throwable> asynchronous = new AtomicReference<>();
        final JSONObject result = new JSONObject(); final JSONArray cleanup = new JSONArray();
        volatile Activity activity; boolean bound, attempted, forgotten, directoryOwned;
        IHukoriNetworkHost host; Throwable failure;
        Thread.UncaughtExceptionHandler prior;
        final ServiceConnection connection = new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder binder) { connected.complete(IHukoriNetworkHost.Stub.asInterface(binder)); }
            @Override public void onServiceDisconnected(ComponentName name) { failAsync(new IllegalStateException("Owned service disconnected")); }
            @Override public void onNullBinding(ComponentName name) { connected.completeExceptionally(new IllegalStateException("Owned binding is null")); }
            @Override public void onBindingDied(ComponentName name) { onServiceDisconnected(name); }
        };
        Probe(Context context, String owner, int port, CompletableFuture<Void> resumed, CompletableFuture<Void> destroyed) {
            this.context = context; this.owner = owner; this.resumed = resumed; this.destroyed = destroyed;
            base = "http://127.0.0.1:" + port + "/" + owner; root = new File(context.getCacheDir(), "hukori-background-" + owner);
        }
        void failAsync(Throwable error) { asynchronous.compareAndSet(null, error); for (CompletableFuture<Reply> call : calls.values()) call.completeExceptionally(error); }
        interface Work { void run() throws Exception; }
        void onMain(Work work) throws Exception {
            CompletableFuture<Void> done = new CompletableFuture<>();
            require(main.post(() -> { try { work.run(); done.complete(null); } catch (Throwable error) { done.completeExceptionally(error); } }), "Main handler rejected");
            done.get(10, TimeUnit.SECONDS);
        }
        void clean(String name, Work work) {
            JSONObject row = new JSONObject();
            try { work.run(); row.put("passed", true); }
            catch (Throwable error) { if (failure == null) failure = error; else failure.addSuppressed(error); try { row.put("passed", false).put("error", error.toString()); } catch (Exception ignored) { } }
            finally { try { row.put("step", name); cleanup.put(row); } catch (Exception ignored) { } }
        }
        CompletableFuture<Reply> start(JSONObject spec, String id) throws Exception {
            CompletableFuture<Reply> done = new CompletableFuture<>(); require(calls.putIfAbsent(id, done) == null, "Duplicate call");
            try { host.invoke(id, "DOWNLOAD", spec.toString(), null, new IHukoriNetworkCallback.Stub() {
                @Override public void event(String requestId, String kind, String payload, ParcelFileDescriptor file) {
                    try {
                        require(Binder.getCallingUid() == android.os.Process.myUid() && requestId.equals(id), "Callback owner changed");
                        require(file == null && payload.length() < 65536, "Unexpected large result");
                        if (kind.equals("progress")) return;
                        Reply reply = new Reply(kind, payload); calls.remove(id);
                        require(done.complete(reply), "Duplicate terminal result");
                    } catch (Throwable error) { calls.remove(id); done.completeExceptionally(error); failAsync(error); }
                    finally { if (file != null) try { file.close(); } catch (IOException error) { failAsync(error); } }
                }
            }); } catch (Throwable error) { calls.remove(id); done.completeExceptionally(error); throw error; }
            return done;
        }
        Reply call(JSONObject spec) throws Exception { return start(spec, UUID.randomUUID().toString()).get(45, TimeUnit.SECONDS); }
        JSONObject operation(String operation) throws Exception {
            Reply reply = call(json("operation", operation, "taskId", owner)); require(reply.kind.equals("snapshot"), reply.kind + ":" + reply.value); return reply.value;
        }
        JSONObject sample() throws Exception {
            ActivityManager.RunningAppProcessInfo value = new ActivityManager.RunningAppProcessInfo(); ActivityManager.getMyMemoryState(value);
            return json("pid", android.os.Process.myPid(), "uid", android.os.Process.myUid(), "importance", value.importance,
                    "elapsedMs", SystemClock.elapsedRealtime(), "activityDestroyed", destroyed.isDone());
        }
        void signal(String path, JSONObject value) throws Exception {
            HttpURLConnection connection = (HttpURLConnection) new URL(base + path).openConnection(Proxy.NO_PROXY);
            connection.setConnectTimeout(10000); connection.setReadTimeout(10000); connection.setRequestMethod("POST"); connection.setDoOutput(true);
            byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8); require(bytes.length < 131072, "Evidence budget"); connection.setFixedLengthStreamingMode(bytes.length);
            try { try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
                require(connection.getResponseCode() == 200, "Host rejected evidence");
                try (InputStream in = connection.getInputStream()) { require(in.read() == 'O' && in.read() == 'K' && in.read() == -1, "Host acknowledgement changed"); }
            } finally { connection.disconnect(); }
        }
        static String sha(File file) throws Exception {
            MessageDigest digest = MessageDigest.getInstance("SHA-256"); byte[] buffer = new byte[32768];
            try (InputStream in = new FileInputStream(file)) { int count; while ((count = in.read(buffer)) != -1) digest.update(buffer, 0, count); }
            StringBuilder text = new StringBuilder(); for (byte b : digest.digest()) text.append(String.format(Locale.ROOT, "%02x", b & 255)); return text.toString();
        }
        @Override public void run() {
            prior = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, error) -> { failAsync(error); try { write("uncaught.txt", android.util.Log.getStackTraceString(error)); } catch (Throwable ignored) { } });
            try {
                require(root.mkdir(), "Owned directory must be new"); directoryOwned = true;
                result.put("owner", owner).put("scope", "ordinary Activity / APPLICATION identity / real JobScheduler / no instrumentation").put("cleanup", cleanup);
                resumed.get(15, TimeUnit.SECONDS); result.put("before", sample());
                onMain(() -> bound = context.bindService(new Intent().setComponent(new ComponentName(context.getPackageName(), "com.hewei.hukori.data.HukoriNetworkService")), connection, Context.BIND_AUTO_CREATE));
                require(bound, "Owned bind rejected"); host = connected.get(15, TimeUnit.SECONDS); require(host.getVersion() == 1, "Protocol changed");
                JSONObject spec = json("mode", "BACKGROUND", "connections", 1, "checksum", true, "automaticRecovery", false,
                    "request", json("id", UUID.randomUUID().toString(), "url", base + "/file", "network", json("identity", "APPLICATION", "proxy", json("mode", "NONE")),
                        "cookies", json("mode", "NONE"), "timeouts", json("overallMs", 120000, "readMs", 120000), "outputs", new JSONArray()),
                    "destination", json("identity", "APPLICATION", "directory", root.getPath(), "fileName", "payload.bin"), "outputs", new JSONArray());
                attempted = true; Reply accepted = start(spec, owner).get(30, TimeUnit.SECONDS);
                require(accepted.kind.equals("snapshot") && !accepted.value.getString("state").equals("FAILED"), accepted.value.toString());
                result.put("accepted", accepted.value); boolean found = false;
                for (JobInfo job : context.getSystemService(JobScheduler.class).getAllPendingJobs()) if (owner.equals(job.getExtras().getString("task"))) {
                    found = true; require(Build.VERSION.SDK_INT < 34 || !job.isUserInitiated(), "Expected ordinary job"); result.put("jobId", job.getId()).put("ordinaryJob", true);
                }
                require(found, "Persisted ordinary job missing");
                CompletableFuture<Reply> completed = start(json("operation", "WAIT", "taskId", owner), UUID.randomUUID().toString());
                signal("/submitted", json("owner", owner, "uid", android.os.Process.myUid()));
                onMain(() -> { Activity owned = activity; activity = null; require(owned != null, "Owned Activity lost"); owned.finish(); });
                destroyed.get(10, TimeUnit.SECONDS); result.put("afterActivityExit", sample());
                signal("/destroyed", json("owner", owner, "activityDestroyed", true));
                Reply completion = completed.get(120, TimeUnit.SECONDS);
                require(completion.kind.equals("snapshot") && completion.value.getString("state").equals("COMPLETED"), completion.value.toString());
                // Ordinary JobScheduler work may be TRANSIENT_BACKGROUND, mapped by
                // ActivityManager to IMPORTANCE_PERCEPTIBLE. The host also checks
                // the UID's actual symbolic background state before releasing bytes.
                JSONObject after = sample(); require(after.getInt("importance") >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE
                    && after.getBoolean("activityDestroyed"), "Caller still foreground: " + after);
                File file = new File(root, "payload.bin"); require(file.getCanonicalPath().equals(completion.value.getString("path")), "Published path changed");
                require(file.length() == 2 * 1024 * 1024 + 17 && sha(file).equals(completion.value.getString("sha256")), "Published bytes differ");
                result.put("complete", completion.value).put("afterCompletion", after).put("fileSha256", sha(file));
                require(asynchronous.get() == null, "Asynchronous failure: " + asynchronous.get());
            } catch (Throwable error) { failure = error; }
            finally {
                clean("owned-download-retired", () -> {
                    if (!attempted || host == null) return;
                    Reply query = call(json("operation", "QUERY", "taskId", owner));
                    if (query.kind.equals("error") && query.value.optString("code").equals("TASK_MISSING")) { forgotten = true; return; }
                    require(query.kind.equals("snapshot"), query.value.toString());
                    String state = query.value.getString("state");
                    if (!Arrays.asList("COMPLETED", "CANCELLED", "FAILED", "STOPPED").contains(state)) operation("CANCEL");
                    operation("WAIT"); operation("FORGET"); forgotten = true;
                    Reply removed = call(json("operation", "QUERY", "taskId", owner));
                    require(removed.kind.equals("error") && removed.value.optString("code").equals("TASK_MISSING"), "Task remains");
                    for (JobInfo job : context.getSystemService(JobScheduler.class).getAllPendingJobs()) require(!owner.equals(job.getExtras().getString("task")), "Job remains");
                });
                clean("callbacks-terminal", () -> { require(calls.isEmpty(), "Pending callbacks remain: " + calls.keySet()); });
                clean("binding-released", () -> { if (bound) onMain(() -> { context.unbindService(connection); bound = false; }); });
                clean("activity-destroyed", () -> { if (activity != null) onMain(() -> { activity.finish(); activity = null; }); destroyed.get(10, TimeUnit.SECONDS); });
                clean("owned-payload-removed", () -> { File file = new File(root, "payload.bin"); if (file.exists()) { require(forgotten, "Retain unknown owned output"); require(file.delete(), "Owned output deletion failed"); } });
                clean("async-errors", () -> { require(asynchronous.get() == null, "Asynchronous failure: " + asynchronous.get()); });
                Thread.setDefaultUncaughtExceptionHandler(prior); ACTIVE.set(false);
                try {
                    result.put("passed", failure == null).put("callsRemaining", calls.size()).put("bound", bound).put("activityDestroyed", destroyed.isDone());
                    if (failure != null) result.put("error", android.util.Log.getStackTraceString(failure));
                    write("result.json", result.toString(2)); signal("/result", result);
                } catch (Throwable export) { try { write("export-error.txt", android.util.Log.getStackTraceString(export)); } catch (Throwable ignored) { } }
            }
        }
        void write(String name, String value) throws IOException {
            if (!directoryOwned) throw new IOException("Evidence directory not owned");
            try (FileOutputStream out = new FileOutputStream(new File(root, name))) { out.write(value.getBytes(StandardCharsets.UTF_8)); out.getFD().sync(); }
        }
    }
}
