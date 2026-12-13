package com.hewei.hukori.validation;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import com.hewei.hukori.ipc.IHukoriNetworkCallback;
import com.hewei.hukori.ipc.IHukoriNetworkHost;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Exercises the minified Release through its existing AIDL boundary. No optimized internals,
 * coordinator operations, framework connection, SystemUI request or global network change. */
final class NetworkReleaseChecks {
    private final Instrumentation runner;
    private final Context context;
    private final boolean background;
    private final boolean recovery;
    private final AtomicReference<IBinder> expectedDisconnect = new AtomicReference<>();
    private final CompletableFuture<Void> recoveryDisconnected = new CompletableFuture<>();
    private volatile IBinder connectedBinder;
    private final CompletableFuture<IHukoriNetworkHost> reconnected = new CompletableFuture<>();
    private final List<RecoveryWatch> recoveryWatches = new ArrayList<>();
    private ServiceConnection recoveryConnection;
    private boolean recoveryBound;
    private Bundle tlsArgs, providerArgs;
    private final Set<Uri> externalDocuments = new LinkedHashSet<>();
    private OwnedNetworkAdmission admission;
    private final Set<String> downloads = new LinkedHashSet<>();
    private final File root;
    private final JSONObject result = new JSONObject();
    private final JSONArray cases = new JSONArray(), cleanup = new JSONArray();
    private final AtomicReference<Throwable> asyncFailure = new AtomicReference<>();
    private final ThreadPoolExecutor readers = lane("hukori-network-release-read", 4);
    private final ConcurrentHashMap<String, Pending> pending = new ConcurrentHashMap<>();
    private final List<Pending> ownedCallbacks = new ArrayList<>();
    private final Set<String> sessions = new LinkedHashSet<>();
    private final Map<String, JSONObject> leases = new LinkedHashMap<>();
    private final CompletableFuture<IHukoriNetworkHost> connected = new CompletableFuture<>();
    private final String owner = UUID.randomUUID().toString();
    private IHukoriNetworkHost host;
    private boolean bound, treeAttempted, treePersisted;
    private Uri tree;
    private Server server, redirect;
    private Throwable failure;
    private static final int FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private final ServiceConnection connection = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            connectedBinder = binder;
            IHukoriNetworkHost next = IHukoriNetworkHost.Stub.asInterface(binder);
            if (!connected.complete(next)) reconnected.complete(next);
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            IBinder previous = connectedBinder;
            if (previous != null && !previous.isBinderAlive() && expectedDisconnect.compareAndSet(previous, null)) {
                recoveryDisconnected.complete(null); return;
            }
            IllegalStateException error = new IllegalStateException("Owned network service disconnected");
            asyncFailure.compareAndSet(null, error);
            for (Pending call : pending.values()) {
                call.fail(error);
                if (host != null && !host.asBinder().isBinderAlive()) call.retire();
            }
        }
        @Override public void onNullBinding(ComponentName name) { connected.completeExceptionally(new IllegalStateException("Null network binding")); }
        @Override public void onBindingDied(ComponentName name) {
            expectedDisconnect.set(null); onServiceDisconnected(name);
            reconnected.completeExceptionally(new IllegalStateException("Network binding died; automatic reconnect unavailable"));
        }
    };
    private NetworkReleaseChecks(Instrumentation runner, boolean background) throws Exception { this(runner, background, false); }
    private NetworkReleaseChecks(Instrumentation runner, boolean background, boolean recovery) throws Exception {
        this.runner = runner; this.background = background; this.recovery = recovery; context = runner.getTargetContext();
        require(background ? ownedPackage(context.getPackageName()) : context.getPackageName().equals("com.hewei.hukori"), "Expected owned test or formal package");
        root = new File(context.getCacheDir(), "hukori-network-release-" + owner);
        require(root.mkdir(), "Owned evidence directory creation failed");
        result.put("scope", background ? "owned independent app / actual network service and JobScheduler / loopback tasks" : "minified Release / app UID / existing Binder endpoint / owned loopback and files")
                .put("uid", android.os.Process.myUid()).put("root", root.getPath()).put("cases", cases).put("cleanup", cleanup);
    }
    static boolean ownedPackage(String value) { return value.equals("com.hewei.hukori.network.editorcheck") || value.equals("com.hewei.hukori.networkverify.editorcheck"); }
    static void run(Instrumentation runner) throws Exception { new NetworkReleaseChecks(runner, false).run(); }
    static void runBackground(Instrumentation runner) throws Exception { new NetworkReleaseChecks(runner, true).run(); }
    static void runTls(Instrumentation runner, Bundle arguments) throws Exception {
        NetworkReleaseChecks checks = new NetworkReleaseChecks(runner, true);
        checks.tlsArgs = new Bundle(arguments);
        checks.result.put("scope", "owned independent app network process / TLS HTTP2 through owned adb reverse / host loopback server");
        checks.run();
    }
    static void runProvider(Instrumentation runner, Bundle arguments) throws Exception {
        NetworkReleaseChecks checks = new NetworkReleaseChecks(runner, true);
        checks.providerArgs = new Bundle(arguments);
        checks.result.put("scope", "owned app / real DocumentsUI result and ExternalStorageProvider / exact new Documents subtree / existing network Binder");
        checks.run();
    }
    static void runRecovery(Instrumentation runner) throws Exception { new NetworkReleaseChecks(runner, true, true).run(); }
    private interface Work { void run() throws Exception; }
    private void checkCase(String name, Work work) throws Exception {
        long start = System.nanoTime(); JSONObject row = new JSONObject().put("name", name);
        try { work.run(); if (asyncFailure.get() != null) throw new AssertionError(asyncFailure.get()); row.put("passed", true); }
        catch (Throwable error) { row.put("passed", false).put("error", trace(error)); throw error; }
        finally {
            row.put("elapsedNs", System.nanoTime() - start); cases.put(row);
            Bundle status = new Bundle(); status.putString("releaseNetworkCase", row.toString()); runner.sendStatus(0, status);
        }
    }
    private void clean(String name, Work work) {
        JSONObject row = new JSONObject();
        try { row.put("step", name); work.run(); row.put("passed", true); }
        catch (Throwable error) {
            if (failure == null) failure = error; else if (error != failure) failure.addSuppressed(error);
            try { row.put("passed", false).put("error", trace(error)); } catch (Exception ignored) { }
        } finally { cleanup.put(row); }
    }
    private void run() throws Exception {
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            asyncFailure.compareAndSet(null, error);
            try { Files.write(new File(root, "uncaught.txt").toPath(), trace(error).getBytes(StandardCharsets.UTF_8)); } catch (Exception ignored) { }
        });
        try {
            server = new Server("primary"); redirect = new Server("redirect"); server.redirect = redirect.url("/echo");
            JSONObject admissionEvidence = new JSONObject(); result.put("admission", admissionEvidence);
            admission = new OwnedNetworkAdmission(runner, admissionEvidence); admission.start();
            checkCase("binder_service_version", () -> {
                Intent intent = new Intent().setComponent(new ComponentName(context.getPackageName(), "com.hewei.hukori.data.HukoriNetworkService"));
                runner.runOnMainSync(() -> bound = context.bindService(intent, connection, Context.BIND_AUTO_CREATE));
                require(bound, "bindService rejected"); host = connected.get(15, TimeUnit.SECONDS);
                require(host.getVersion() == 1, "Unexpected network wire version");
                require(host.asBinder().queryLocalInterface("com.hewei.hukori.ipc.IHukoriNetworkHost") == null, "Expected cross-process Binder");
            });
            if (providerArgs != null) providerCases(); else if (tlsArgs != null) tlsCases(); else if (recovery) recoveryCases(); else if (background) backgroundCases(); else {
            checkCase("http_json_pointer_duplicate_headers", () -> {
                JSONArray outputs = new JSONArray().put(output("number", "/n", true)).put(output("nothing", "/nil", true)).put(output("missing", "/missing", false));
                JSONObject value = http(request("/json").put("outputs", outputs), owner);
                require(value.getBoolean("success") && value.getInt("status") == 200, value.toString());
                JSONObject extractions = value.getJSONObject("extractions");
                require(extractions.getJSONObject("number").getLong("value") == 7, "Numeric extraction changed");
                require(extractions.getJSONObject("nothing").getString("state").equals("VALUE") && extractions.getJSONObject("nothing").isNull("value"), "JSON null lost");
                require(extractions.getJSONObject("missing").getString("state").equals("MISSING"), "Missing field lost");
                JSONObject headers = value.getJSONObject("headers"); String repeated = null;
                for (Iterator<String> names = headers.keys(); names.hasNext();) {
                    String name = names.next(); if (name.equalsIgnoreCase("x-repeat")) { require(repeated == null, "Split case-insensitive response header"); repeated = name; }
                }
                require(repeated != null && headers.getJSONArray(repeated).length() == 2, "Duplicate headers lost");
            });
            checkCase("http_redirect_sensitive_headers", () -> {
                JSONArray headers = new JSONArray().put(field("Authorization", "Bearer owned", true)).put(field("Cookie", "secret=owned", true)).put(field("X-Secret", "owned", true));
                JSONObject value = http(request("/redirect").put("headers", headers), owner);
                require(value.getBoolean("success") && value.getJSONArray("redirects").length() == 1, value.toString());
                JSONObject seen = new JSONObject(value.getString("body"));
                require(!seen.has("authorization") && !seen.has("cookie") && !seen.has("x-secret"), "Redirect leaked sensitive headers");
            });
            checkCase("http_post_body_and_basic_auth", () -> {
                JSONObject spec = request("/body").put("method", "POST").put("body", json("kind", "TEXT", "text", "owned-文本"));
                require(http(spec, owner).getString("body").equals("owned-文本"), "POST body changed");
                JSONObject auth = http(request("/echo").put("auth", json("kind", "BASIC", "username", "owned", "password", "fixture")), owner);
                require(new JSONObject(auth.getString("body")).getString("authorization").equals("Basic b3duZWQ6Zml4dHVyZQ=="), "Basic auth changed");
            });
            checkCase("http_cookie_session_isolation", () -> {
                String first = owner + "-cookie", other = owner + "-other";
                JSONObject cookie = json("mode", "ACTION");
                require(http(request("/cookie").put("cookies", cookie), first).getBoolean("success"), "Cookie response failed");
                JSONObject seen = new JSONObject(http(request("/echo").put("cookies", cookie), first).getString("body"));
                require(seen.getString("cookie").contains("fixture=owned"), "Action cookie missing");
                require(!new JSONObject(http(request("/echo").put("cookies", cookie), other).getString("body")).has("cookie"), "Cookie crossed action owner");
                endSession(first); endSession(other);
            });
            checkCase("http_body_budget_failure", () -> {
                JSONObject value = http(request("/large").put("maximumBodyBytes", 16), owner);
                require(!value.getBoolean("success") && value.isNull("body") && !value.isNull("error"), "Truncated body reported success");
            });
            checkCase("http_parallel_binder_callbacks", () -> {
                List<Pending> calls = new ArrayList<>();
                for (int i = 0; i < 4; i++) calls.add(start("HTTP", json("spec", request("/parallel").put("method", "POST").put("body", json("kind", "TEXT", "text", "" + i)), "session", owner).toString(), null));
                for (int i = 0; i < calls.size(); i++) {
                    try (Reply reply = calls.get(i).await()) { require(reply.kind.equals("http") && reply.data.getBoolean("success") && reply.data.getString("body").equals("" + i), "Concurrent response mismatch"); }
                }
                require(server.parallel.getCount() == 0, "Concurrent server barrier not reached");
            });
            checkCase("http_cancel_has_terminal_callback", () -> {
                Pending call = start("HTTP", json("spec", request("/hold"), "session", owner).toString(), null);
                try {
                    require(server.hold.await(10, TimeUnit.SECONDS), "Request never reached owned server"); host.cancel(call.id);
                    try (Reply reply = call.await()) {
                        result.put("httpCancellation", json("kind", reply.kind, "value", reply.data));
                        boolean cancelled = reply.kind.equals("error") && reply.data.optString("code").equals("CANCELLED")
                                || reply.kind.equals("http") && !reply.data.optBoolean("success", true)
                                && reply.data.getJSONObject("error").optString("code").equals("CANCELLED");
                        require(cancelled, "Expected authenticated cancellation terminal: " + reply.kind + " " + reply.data);
                    }
                } finally { server.releaseHold.countDown(); }
            });
            checkCase("http_large_reply_pipe", () -> {
                JSONObject value = http(request("/large"), owner);
                require(value.getBoolean("success") && value.getString("body").length() == 131089, "Large result pipe changed body");
            });
            checkCase("http_connection_reuse_samples", () -> {
                JSONArray samples = new JSONArray(); boolean reused = false;
                for (int i = 0; i < 12; i++) { JSONObject value = http(request("/json"), owner); require(value.getBoolean("success"), value.toString()); JSONObject timing = value.getJSONObject("timing"); samples.put(timing); reused |= timing.optBoolean("connectionReused"); }
                require(reused, "No reused connection observed"); result.put("httpSamples", samples);
            });
            checkCase("download_segments_hash_publish", () -> {
                JSONObject spec = download("segmented.bin"); String task = UUID.randomUUID().toString();
                try (Reply opened = open(task, spec); Reply transferred = call("TRANSFER", json("spec", spec, "taskId", task, "checkpoint", new JSONObject()), opened.file)) {
                    require(transferred.kind.equals("transferred"), transferred.data.toString());
                    JSONObject value = transferred.data; require(value.getJSONObject("checkpoint").getJSONArray("segments").length() == 4, "Expected four ranges");
                    require(value.getLong("bytes") == server.data.length && value.getString("sha256").equals(sha(server.data)), "Transfer digest mismatch");
                    JSONObject saved = commit(task, opened.data, value.getLong("bytes"), value.getString("sha256"));
                    verifyFile(saved, server.data);
                    try (Reply reopened = open(task, spec)) { require(reopened.kind.equals("saved") && reopened.file == null && reopened.data.getString("uri").equals(saved.getString("uri")), "Publication reopened a stage"); }
                }
            });
            checkCase("download_persisted_lease_resume", () -> {
                JSONObject spec = download("resumed.bin"); String task = UUID.randomUUID().toString(); JSONObject first;
                int half = server.data.length / 2;
                try (Reply opened = open(task, spec)) {
                    first = opened.data;
                    try (OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(opened.file.getFileDescriptor()))) { output.write(server.data, 0, half); }
                }
                JSONObject checkpoint = json("requestDigest", first.getString("requestDigest"), "finalUrl", server.url("/file"), "etag", "\"owned-v1\"", "total", server.data.length,
                        "segments", new JSONArray().put(json("start", 0, "end", server.data.length - 1, "completed", half)));
                try (Reply reopened = open(task, spec); Reply transferred = call("TRANSFER", json("spec", spec, "taskId", task, "checkpoint", checkpoint), reopened.file)) {
                    require(transferred.kind.equals("transferred"), transferred.data.toString());
                    require(server.ranges.contains("bytes=" + half + "-" + (server.data.length - 1)), "Missing resumed range");
                    verifyFile(commit(task, reopened.data, transferred.data.getLong("bytes"), transferred.data.getString("sha256")), server.data);
                }
            });
            checkCase("directory_collision_abort_preserves_original", () -> {
                File original = new File(root, "collision.bin"); byte[] bytes = "owned original".getBytes(StandardCharsets.UTF_8); Files.write(original.toPath(), bytes);
                JSONObject spec = download("collision.bin"); spec.getJSONObject("destination").put("collision", "ERROR");
                String task = UUID.randomUUID().toString();
                try (Reply opened = open(task, spec)) {
                    write(opened, bytes);
                    try (Reply reply = call("COMMIT", commitSpec(task, opened.data, bytes.length, sha(bytes)), null)) {
                        require(reply.kind.equals("error") && reply.data.getString("code").equals("FILE_EXISTS"), reply.data.toString());
                    }
                    abort(task, opened.data); require(Arrays.equals(Files.readAllBytes(original.toPath()), bytes), "Original changed");
                    require(!new File(opened.data.getString("stage")).exists(), "Owned stage remains");
                }
            });
            checkCase("saf_cross_uid_grant", () -> {
                treeAttempted = true; Bundle value = provider("begin", ""); tree = Uri.parse(value.getString("tree"));
                require(value.getInt("providerUid") != android.os.Process.myUid(), "Provider must be cross UID");
                require(tree.getAuthority().equals(runner.getContext().getPackageName() + ".network.documents") && DocumentsContract.getTreeDocumentId(tree).equals(owner), "Unexpected tree ownership");
                context.getContentResolver().takePersistableUriPermission(tree, FLAGS); treePersisted = true;
                result.put("providerUid", value.getInt("providerUid")).put("tree", tree.toString());
                require(documents().isEmpty(), "Owned tree was not empty");
            });
            checkCase("saf_publish_reopen_and_collision", () -> {
                byte[] bytes = "owned SAF Release bytes".getBytes(StandardCharsets.UTF_8); JSONObject spec = saf("owned.bin");
                String task = UUID.randomUUID().toString(); String original;
                try (Reply opened = open(task, spec)) {
                    write(opened, bytes); JSONObject saved = commit(task, opened.data, bytes.length, sha(bytes)); original = saved.getString("uri");
                    require(saved.getBoolean("published") && !saved.getBoolean("atomicPublication") && saved.isNull("path"), saved.toString());
                    require(Arrays.equals(readUri(Uri.parse(original)), bytes), "SAF bytes differ");
                    try (Reply reopened = open(task, spec)) { require(reopened.kind.equals("saved") && reopened.file == null && reopened.data.getString("uri").equals(original), "SAF duplicate publication"); }
                }
                JSONObject errorSpec = saf("owned.bin"); errorSpec.getJSONObject("destination").put("collision", "ERROR"); String second = UUID.randomUUID().toString();
                try (Reply opened = open(second, errorSpec)) {
                    write(opened, bytes);
                    try (Reply reply = call("COMMIT", commitSpec(second, opened.data, bytes.length, sha(bytes)), null)) { require(reply.kind.equals("error") && reply.data.getString("code").equals("FILE_EXISTS"), reply.data.toString()); }
                    abort(second, opened.data); require(documents().size() == 1 && Arrays.equals(readUri(Uri.parse(original)), bytes), "Collision damaged original");
                }
            });
            checkCase("saf_rename_committed_error_recovery", () -> {
                byte[] bytes = "owned SAF stable-id recovery".getBytes(StandardCharsets.UTF_8); JSONObject spec = saf("recovered.bin"); String task = UUID.randomUUID().toString();
                try (Reply opened = open(task, spec)) {
                    write(opened, bytes); provider("fault", "rename-after");
                    try (Reply reply = call("COMMIT", commitSpec(task, opened.data, bytes.length, sha(bytes)), null)) { require(reply.kind.equals("error"), "Expected injected provider failure"); }
                    finally { provider("fault", ""); }
                    try (Reply reopened = open(task, spec)) {
                        require(reopened.kind.equals("saved") && reopened.file == null && reopened.data.getBoolean("published"), "Stable ID not recovered");
                        require(Arrays.equals(readUri(Uri.parse(reopened.data.getString("uri"))), bytes), "Recovered data differ");
                        require(documents().size() == 2, "Recovery duplicated document");
                    }
                }
            });
            }
        } catch (Throwable error) { failure = error; }
        finally {
            // Real jobs belong only to UUIDs created by this fixture. Cancel before retiring waiters.
            for (String task : new ArrayList<>(downloads)) clean("download-retire-" + task, () -> {
                operation(task, "CANCEL"); operation(task, "WAIT"); operation(task, "FORGET"); downloads.remove(task);
            });
            clean("owned-downloads-retired", () -> require(downloads.isEmpty(), "Owned background tasks remain"));
            clean("calls-terminal", () -> {
                List<Pending> active = new ArrayList<>(pending.values());
                for (Pending call : active) try { host.cancel(call.id); } catch (Throwable error) { asyncFailure.compareAndSet(null, error); }
                for (Pending call : active) clean("call-terminal-" + call.id, () -> {
                    call.settled.get(10, TimeUnit.SECONDS);
                    if (!call.done.isCompletedExceptionally()) { Reply reply = call.done.get(); reply.close(); }
                });
                require(pending.isEmpty(), "Network calls still in flight");
            });
            for (String session : new ArrayList<>(sessions)) clean("action-session-ended-" + session, () -> { require(pending.isEmpty(), "Retain session for uncertain call"); endSession(session); });
            clean("action-sessions-ended", () -> require(sessions.isEmpty(), "Owned sessions remain"));
            // Each UUID lease is retired separately; one failed retirement cannot skip another.
            for (Map.Entry<String, JSONObject> entry : new ArrayList<>(leases.entrySet())) clean("lease-abort-" + entry.getKey(), () -> { require(pending.isEmpty(), "Retain lease for uncertain call"); abort(entry.getKey(), entry.getValue()); });
            if (providerArgs != null) clean("external-provider-owned-documents", () -> {
                require(pending.isEmpty() && leases.isEmpty() && downloads.isEmpty(), "Retain provider evidence for unsettled work");
                for (Uri document : new ArrayList<>(externalDocuments)) {
                    require(DocumentsContract.deleteDocument(context.getContentResolver(), document), "Owned document not removed");
                    externalDocuments.remove(document);
                }
            });
            clean("persisted-tree-release", () -> { if (treePersisted) { require(pending.isEmpty() && leases.isEmpty(), "Retain grant for uncertain work"); context.getContentResolver().releasePersistableUriPermission(tree, FLAGS); treePersisted = false; } });
            clean("owned-provider-tree-remove", () -> { if (treeAttempted) { require(pending.isEmpty() && leases.isEmpty(), "Retain provider tree for uncertain work"); require(provider("end", "").getBoolean("removed"), "Provider tree not removed"); } });
            clean("owned-grant-absent", () -> { for (android.content.UriPermission grant : context.getContentResolver().getPersistedUriPermissions()) require(!grant.getUri().equals(tree), "Owned grant remains"); });
            for (RecoveryWatch watch : recoveryWatches) clean("recovery-observer-cancel-requested-" + watch.id, watch::close);
            clean("recovery-fixture-unbound", () -> { if (recoveryBound) runner.runOnMainSync(() -> { context.unbindService(recoveryConnection); recoveryBound = false; }); });
            clean("owned-foreground-released", () -> { if (admission != null) admission.close(); });
            clean("service-unbound", () -> { if (bound) runner.runOnMainSync(() -> { context.unbindService(connection); bound = false; }); });
            if (server != null) server.closeOwned(); if (redirect != null) redirect.closeOwned();
            clean("readers-shutdown", readers::shutdown);
            clean("readers-terminated", () -> require(readers.awaitTermination(10, TimeUnit.SECONDS), "Reply readers did not exit"));
            clean("callback-references", () -> { require(pending.isEmpty(), "Callbacks remain active"); ownedCallbacks.clear(); recoveryWatches.clear(); });
            clean("async-errors", () -> { if (asyncFailure.get() != null) throw new AssertionError(asyncFailure.get()); });
            Thread.setDefaultUncaughtExceptionHandler(previous);
            result.put("passed", failure == null).put("testCount", cases.length()).put("remainingLeaseCount", leases.size()).put("pendingCallCount", pending.size()).put("remainingDownloadCount", downloads.size());
            if (failure != null) result.put("error", trace(failure));
            try { Files.write(new File(root, "result.json").toPath(), result.toString(2).getBytes(StandardCharsets.UTF_8)); }
            catch (Throwable error) { result.put("exportError", trace(error)).put("passed", false); if (failure == null) failure = error; }
            Bundle output = new Bundle(); output.putString("stream", (providerArgs != null ? "HUKORI_NETWORK_PROVIDER" : tlsArgs != null ? "HUKORI_NETWORK_TLS" : recovery ? "HUKORI_NETWORK_RECOVERY" : background ? "HUKORI_NETWORK_BACKGROUND" : "HUKORI_NETWORK_RELEASE") + " passed=" + (failure == null) + " cases=" + cases.length() + "\n" + result);
            runner.finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, output);
        }
    }
    private JSONObject operation(String task, String operation) throws Exception {
        try (Reply reply = call("USER_DOWNLOAD", json("operation", operation, "taskId", task), null)) {
            require(reply.kind.equals("snapshot"), reply.data.toString()); return reply.data;
        }
    }
    private JSONObject create(JSONObject spec) throws Exception {
        try (Reply reply = call("USER_DOWNLOAD", spec, null)) {
            require(reply.kind.equals("snapshot"), reply.data.toString()); return reply.data;
        }
    }
    private void forget(String task, File preserved) throws Exception {
        operation(task, "FORGET"); downloads.remove(task);
        try (Reply reply = call("USER_DOWNLOAD", json("operation", "QUERY", "taskId", task), null)) {
            require(reply.kind.equals("error") && reply.data.getString("code").equals("TASK_MISSING"), "Forgotten task still queryable");
        }
        if (preserved != null) require(preserved.isFile() && Arrays.equals(Files.readAllBytes(preserved.toPath()), server.data), "Forget deleted or changed published file");
        for (android.app.job.JobInfo job : context.getSystemService(android.app.job.JobScheduler.class).getAllPendingJobs())
            require(!task.equals(job.getExtras().getString("task")), "Owned system job remains");
    }
    private void providerCases() throws Exception {
        String directory = providerArgs.getString("networkProviderDirectory", "");
        require(directory.matches("hukori-network-provider-[a-f0-9-]{36}"), "Owned directory required");
        UUID.fromString(directory.substring("hukori-network-provider-".length()));
        String documentId = "primary:Documents/" + directory;
        checkCase("real_documentsui_persistable_tree", () -> {
            Uri initial = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", documentId);
            Bundle status = new Bundle(); status.putString("networkProviderPicker", documentId); runner.sendStatus(0, status);
            tree = NetworkTreePicker.choose(runner, admission.ownedActivity(), initial, result);
            require("com.android.externalstorage.documents".equals(tree.getAuthority()) && documentId.equals(DocumentsContract.getTreeDocumentId(tree)), "Picker returned a different subtree");
            context.getContentResolver().takePersistableUriPermission(tree, FLAGS); treePersisted = true;
            boolean found = false;
            for (android.content.UriPermission grant : context.getContentResolver().getPersistedUriPermissions())
                if (grant.getUri().equals(tree)) found = grant.isReadPermission() && grant.isWritePermission();
            require(found && documents().isEmpty(), "Grant missing or owned tree not empty");
            result.put("tree", tree.toString()).put("providerPackage", context.getPackageManager().resolveContentProvider(tree.getAuthority(), 0).packageName);
        });
        checkCase("real_provider_download_hash_and_forget", () -> {
            JSONObject spec = download("owned-provider.bin");
            spec.put("destination", json("identity", "APPLICATION", "storage", "SAF", "directory", tree.toString(), "fileName", "owned-provider.bin"));
            JSONObject value = create(spec); result.put("providerDownload", value);
            require(value.getString("state").equals("COMPLETED") && value.isNull("path"), value.toString());
            Uri published = Uri.parse(value.getString("uri"));
            require(published.getAuthority().equals(tree.getAuthority()) && DocumentsContract.getDocumentId(published).startsWith(documentId + "/"), "Publication escaped owned tree");
            externalDocuments.add(published);
            require(Arrays.equals(readUri(published), server.data) && value.getString("sha256").equals(sha(server.data)), "Real provider bytes/hash differ");
            forget(value.getString("id"), null);
            require(Arrays.equals(readUri(published), server.data) && documents().size() == 1, "Forget damaged published file");
        });
        checkCase("real_provider_persisted_grant_release", () -> {
            for (Uri document : new ArrayList<>(externalDocuments)) {
                require(DocumentsContract.deleteDocument(context.getContentResolver(), document), "Owned document not removed");
                externalDocuments.remove(document);
            }
            require(documents().isEmpty(), "Owned subtree not empty after document deletion");
            context.getContentResolver().releasePersistableUriPermission(tree, FLAGS); treePersisted = false;
            for (android.content.UriPermission grant : context.getContentResolver().getPersistedUriPermissions())
                require(!grant.getUri().equals(tree), "Persisted grant still present");
        });
    }
    private void recoveryCases() throws Exception {
        checkCase("owned_process_death_checkpoint_recovery", () -> {
            RecoveryWatch oldWatch = new RecoveryWatch(host);
            recoveryWatches.add(oldWatch); oldWatch.begin();
            require(oldWatch.initial.get(15, TimeUnit.SECONDS).length() == 0, "Independent task store is not empty; refusing process exit");
            CompletableFuture<IBinder> fixture = new CompletableFuture<>(), replacementFixture = new CompletableFuture<>();
            recoveryConnection = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder binder) {
                    if (!fixture.complete(binder)) replacementFixture.complete(binder);
                }
                @Override public void onServiceDisconnected(ComponentName name) { }
                @Override public void onNullBinding(ComponentName name) { fixture.completeExceptionally(new IllegalStateException("Null recovery fixture")); }
            };
            Intent intent = new Intent().setComponent(new ComponentName(context.getPackageName(), "com.hewei.hukori.validation.NetworkRecoveryFixture"));
            runner.runOnMainSync(() -> recoveryBound = context.bindService(intent, recoveryConnection, Context.BIND_AUTO_CREATE));
            require(recoveryBound, "Recovery fixture binding rejected");
            IBinder self = fixture.get(15, TimeUnit.SECONDS);
            RecoveryIdentity identity = recoveryIdentity(self, host);
            int pid = identity.pid; String nonce = identity.nonce;
            result.put("recoveryIdentityBefore", json("pid", pid, "uid", identity.uid, "endpointLocal", true));
            android.os.Parcel request, answer;
            JSONObject spec = download("process-recovered.bin").put("mode", "BACKGROUND").put("connections", 1).put("automaticRecovery", true);
            spec.getJSONObject("request").put("url", server.url("/recovery-file"));
            String task = UUID.randomUUID().toString(); oldWatch.task = task;
            JSONObject accepted;
            try (Reply reply = start("USER_DOWNLOAD", spec.toString(), null, task).await()) {
                require(reply.kind.equals("snapshot"), reply.data.toString()); accepted = reply.data;
            }
            require(accepted.getString("id").equals(task) && !accepted.getString("state").equals("FAILED"), accepted.toString());
            JSONObject checkpoint = oldWatch.checkpoint.get(40, TimeUnit.SECONDS);
            require(checkpoint.getString("id").equals(task) && checkpoint.getLong("downloadedBytes") >= 4 * 1024 * 1024 &&
                    checkpoint.getLong("downloadedBytes") < server.data.length, "Expected partial durable checkpoint");
            result.put("recoveryCheckpoint", checkpoint).put("oldNetworkPid", pid);
            result.put("recoveryJobsBeforeExit", recoveryJobs(task));
            CountDownLatch died = new CountDownLatch(1); IBinder oldBinder = host.asBinder(); IBinder.DeathRecipient death = died::countDown;
            require(pending.isEmpty(), "No unrelated Binder request may be active at self-exit");
            oldBinder.linkToDeath(death, 0); expectedDisconnect.set(oldBinder);
            try {
                request = android.os.Parcel.obtain(); answer = android.os.Parcel.obtain();
                try {
                    request.writeInterfaceToken("hukori.owned.network.recovery"); request.writeString(owner); request.writeString(nonce); request.writeInt(pid); request.writeStrongBinder(oldBinder);
                    require(self.transact(IBinder.FIRST_CALL_TRANSACTION + 1, request, answer, 0), "Self-exit request rejected"); answer.readException();
                } catch (android.os.DeadObjectException expected) { /* Actual death below is required. */ }
                finally { request.recycle(); answer.recycle(); }
                require(died.await(20, TimeUnit.SECONDS) && !oldBinder.isBinderAlive(), "Old process death not established");
                recoveryDisconnected.get(20, TimeUnit.SECONDS);
                host = reconnected.get(40, TimeUnit.SECONDS);
                require(host.asBinder() != oldBinder && host.getVersion() == 1, "Network endpoint did not reconnect");
            } finally { expectedDisconnect.compareAndSet(oldBinder, null); try { oldBinder.unlinkToDeath(death, 0); } catch (Exception ignored) { } }
            oldWatch.close();
            RecoveryWatch resumed = new RecoveryWatch(host); resumed.task = task; recoveryWatches.add(resumed); resumed.begin();
            JSONArray loaded = resumed.initial.get(15, TimeUnit.SECONDS);
            require(loaded.length() == 1 && loaded.getJSONObject(0).getString("id").equals(task), "Persisted task identity changed");
            RecoveryIdentity replacement = recoveryIdentity(replacementFixture.get(40, TimeUnit.SECONDS), host);
            require(replacement.pid != pid && !replacement.nonce.equals(nonce), "Expected a new owned network process and fixture generation");
            result.put("recoveryIdentityAfter", json("pid", replacement.pid, "uid", replacement.uid, "endpointLocal", true));
            require(loaded.getJSONObject(0).getLong("downloadedBytes") >= checkpoint.getLong("downloadedBytes"), "Durable checkpoint regressed after real process death");
            result.put("newNetworkPid", replacement.pid).put("reloadedTask", loaded.getJSONObject(0));
            result.put("recoveryJobsAfterReconnect", recoveryJobs(task));
            server.releaseRecovery.countDown();
            JSONObject completed;
            try { completed = resumed.complete.get(120, TimeUnit.SECONDS); }
            catch (TimeoutException timeout) {
                result.put("recoveryJobsAtDeadline", recoveryJobs(task));
                result.put("recoveryLastObserved", resumed.latest.get());
                try { result.put("recoverySystemJobDump", ownedJobDump()); }
                catch (Exception diagnostic) { result.put("recoveryDumpError", diagnostic.toString()); timeout.addSuppressed(diagnostic); }
                throw timeout;
            }
            require(completed.getString("state").equals("COMPLETED") && completed.getString("sha256").equals(sha(server.data)), completed.toString());
            require(server.ranges.stream().anyMatch(range -> {
                try { return Long.parseLong(range.substring(6).split("-")[0]) >= checkpoint.optLong("downloadedBytes") && "\"owned-v1\"".equals(server.rangeValidators.get(range)); }
                catch (Exception error) { return false; }
            }), "No Range resume from the durable checkpoint");
            result.put("recoveryComplete", completed).put("recoveryRanges", new JSONArray(server.ranges)).put("recoveryValidators", new JSONObject(server.rangeValidators));
            JSONObject settled = operation(task, "WAIT"); require(settled.getString("state").equals("COMPLETED"), settled.toString());
            forget(task, new File(completed.getString("path")));
        });
    }
    private String ownedJobDump() throws Exception {
        require(ownedPackage(context.getPackageName()), "Owned diagnostic package required");
        // Read-only fixed package filter. No job run/cancel, policy write or arbitrary command.
        ParcelFileDescriptor descriptor = runner.getUiAutomation(android.app.UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand(
                "dumpsys jobscheduler " + context.getPackageName());
        require(descriptor != null, "Job diagnostic descriptor unavailable");
        try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) {
            return new String(read(input, 2 * 1024 * 1024), StandardCharsets.UTF_8);
        }
    }
    /** Three event-boundary samples only; never drives scheduling or polls for completion. */
    private JSONObject recoveryJobs(String task) throws Exception {
        android.app.job.JobScheduler scheduler = context.getSystemService(android.app.job.JobScheduler.class);
        JSONArray jobs = new JSONArray();
        for (android.app.job.JobInfo job : scheduler.getAllPendingJobs()) {
            if (!task.equals(job.getExtras().getString("task")) && !job.getExtras().getBoolean("recover", false)) continue;
            JSONObject item = json("id", job.getId(), "task", job.getExtras().getString("task"),
                    "recovery", job.getExtras().getBoolean("recover", false), "persisted", job.isPersisted(),
                    "minLatencyMs", job.getMinLatencyMillis(), "backoffMs", job.getInitialBackoffMillis());
            if (Build.VERSION.SDK_INT >= 34) item.put("userInitiated", job.isUserInitiated())
                    .put("pendingReason", scheduler.getPendingJobReason(job.getId()));
            if (Build.VERSION.SDK_INT >= 36) {
                JSONArray reasons = new JSONArray();
                for (int reason : scheduler.getPendingJobReasons(job.getId())) reasons.put(reason);
                item.put("pendingReasons", reasons);
            }
            jobs.put(item);
        }
        return json("elapsedMs", android.os.SystemClock.elapsedRealtime(), "jobs", jobs);
    }
    private static final class RecoveryIdentity {
        final int pid, uid; final String nonce;
        RecoveryIdentity(int pid, int uid, String nonce) { this.pid = pid; this.uid = uid; this.nonce = nonce; }
    }
    private RecoveryIdentity recoveryIdentity(IBinder fixture, IHukoriNetworkHost source) throws Exception {
        android.os.Parcel request = android.os.Parcel.obtain(), answer = android.os.Parcel.obtain();
        try {
            request.writeInterfaceToken("hukori.owned.network.recovery"); request.writeStrongBinder(source.asBinder());
            require(fixture.transact(IBinder.FIRST_CALL_TRANSACTION, request, answer, 0), "Recovery handshake rejected"); answer.readException();
            int pid = answer.readInt(), uid = answer.readInt(); String nonce = answer.readString();
            require(uid == android.os.Process.myUid() && pid > 0 && pid != android.os.Process.myPid() && nonce != null,
                    "Recovery identity must be the owned, separate network process");
            return new RecoveryIdentity(pid, uid, nonce);
        } finally { request.recycle(); answer.recycle(); }
    }
    private final class RecoveryWatch implements AutoCloseable {
        final String id = UUID.randomUUID().toString(); final IHukoriNetworkHost source;
        final AtomicBoolean open = new AtomicBoolean(true);
        final CompletableFuture<JSONArray> initial = new CompletableFuture<>();
        final CompletableFuture<JSONObject> checkpoint = new CompletableFuture<>(), complete = new CompletableFuture<>();
        volatile String task;
        final AtomicReference<JSONObject> latest = new AtomicReference<>();
        final IHukoriNetworkCallback callback = new IHukoriNetworkCallback.Stub() {
            @Override public void event(String requestId, String kind, String payload, ParcelFileDescriptor incoming) {
                ParcelFileDescriptor owned = null;
                try {
                    require(Binder.getCallingUid() == android.os.Process.myUid() && id.equals(requestId), "Recovery observer identity mismatch");
                    if (incoming != null) owned = ParcelFileDescriptor.dup(incoming.getFileDescriptor());
                    final ParcelFileDescriptor descriptor = owned; owned = null;
                    try { readers.execute(() -> {
                        try {
                            String value = payload;
                            if (descriptor != null) try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor)) { value = new String(read(input, 12 * 1024 * 1024), StandardCharsets.UTF_8); }
                            if (!open.get()) return;
                            if (kind.equals("list")) { JSONArray list = new JSONArray(value); initial.complete(list); for (int i = 0; i < list.length(); i++) accept(list.getJSONObject(i)); }
                            else if (kind.equals("snapshot")) accept(new JSONObject(value));
                            else if (!kind.equals("removed")) throw new IllegalStateException("Unexpected recovery event: " + kind + "/" + value);
                        } catch (Throwable error) { fail(error); }
                    }); } catch (Throwable error) { if (descriptor != null) descriptor.close(); throw error; }
                } catch (Throwable error) { fail(error); }
                finally {
                    try { if (owned != null) owned.close(); } catch (Exception error) { fail(error); }
                    try { if (incoming != null) incoming.close(); } catch (Exception error) { fail(error); }
                }
            }
        };
        RecoveryWatch(IHukoriNetworkHost source) { this.source = source; }
        void accept(JSONObject value) throws Exception {
            if (task == null || !task.equals(value.getString("id"))) return;
            latest.set(value);
            if (value.getLong("downloadedBytes") >= 4 * 1024 * 1024) checkpoint.complete(value);
            String state = value.getString("state");
            if (Arrays.asList("COMPLETED", "CANCELLED", "FAILED", "STOPPED").contains(state)) complete.complete(value);
        }
        void fail(Throwable error) { asyncFailure.compareAndSet(null, error); initial.completeExceptionally(error); checkpoint.completeExceptionally(error); complete.completeExceptionally(error); }
        void begin() throws Exception { source.invoke(id, "OBSERVE", "", null, callback); }
        @Override public void close() throws Exception { open.set(false); if (source.asBinder().isBinderAlive()) source.cancel(id); }
    }
    private void backgroundCases() throws Exception {
        checkCase("wait_download_query_forget_preserves_file", () -> {
            JSONObject value = create(download("wait.bin")); String task = value.getString("id");
            require(value.getString("state").equals("COMPLETED") && value.getString("sha256").equals(sha(server.data)), value.toString());
            JSONObject queried = operation(task, "QUERY"); require(queried.getString("state").equals("COMPLETED"), queried.toString());
            forget(task, new File(value.getString("path")));
        });
        checkCase("background_job_pause_resume_complete", () -> {
            JSONObject spec = download("background-resume.bin").put("mode", "BACKGROUND").put("connections", 1);
            spec.getJSONObject("request").put("url", server.url("/slow-file"));
            JSONObject accepted = create(spec); String task = accepted.getString("id");
            require(!accepted.getString("state").equals("FAILED"), accepted.toString());
            require(server.slowStarted.await(30, TimeUnit.SECONDS), "JobScheduler did not start owned background transfer");
            Pending stopped = start("USER_DOWNLOAD", json("operation", "WAIT", "taskId", task).toString(), null);
            JSONObject paused = operation(task, "PAUSE"); require(paused.getString("state").equals("PAUSED"), paused.toString());
            server.releaseSlow.countDown();
            try (Reply settled = stopped.await()) { require(settled.kind.equals("snapshot") && settled.data.getString("state").equals("PAUSED"), "Pause did not reach the existing waiter's physical completion barrier"); }
            JSONObject resumed = operation(task, "RESUME"); require(!resumed.getString("state").equals("FAILED"), resumed.toString());
            JSONObject completed = operation(task, "WAIT");
            require(completed.getString("state").equals("COMPLETED") && completed.getString("sha256").equals(sha(server.data)), completed.toString());
            result.put("backgroundPause", paused).put("backgroundComplete", completed);
            forget(task, new File(completed.getString("path")));
        });
        checkCase("background_job_cancel_forget", () -> {
            JSONObject spec = download("background-cancel.bin").put("mode", "BACKGROUND").put("connections", 1);
            spec.getJSONObject("request").put("url", server.url("/cancel-file"));
            JSONObject accepted = create(spec); String task = accepted.getString("id");
            require(!accepted.getString("state").equals("FAILED"), accepted.toString());
            require(server.cancelStarted.await(30, TimeUnit.SECONDS), "Cancel task did not start");
            Pending stopped = start("USER_DOWNLOAD", json("operation", "WAIT", "taskId", task).toString(), null);
            JSONObject cancelled = operation(task, "CANCEL"); require(cancelled.getString("state").equals("CANCELLED"), cancelled.toString());
            server.releaseCancel.countDown();
            try (Reply settled = stopped.await()) { require(settled.kind.equals("snapshot") && settled.data.getString("state").equals("CANCELLED"), "Cancel did not reach existing waiter completion"); }
            forget(task, null); require(!new File(root, "background-cancel.bin").exists(), "Cancelled file published");
        });
        checkCase("checksum_failure_does_not_publish", () -> {
            JSONObject value = create(download("checksum-failed.bin").put("expectedSha256", String.join("", Collections.nCopies(64, "0"))));
            require(value.getString("state").equals("FAILED"), value.toString());
            require(!new File(root, "checksum-failed.bin").exists(), "Wrong checksum published");
            result.put("checksumFailure", value); forget(value.getString("id"), null);
        });
        checkCase("background_transfer_after_owned_activity_exit", () -> {
            JSONObject spec = download("background-activity-exit.bin").put("mode", "BACKGROUND").put("connections", 1);
            spec.getJSONObject("request").put("url", server.url("/background-exit-file"));
            // Automatic-rule submission must not request UIDT/foreground privileges.
            JSONObject accepted;
            try (Reply reply = call("DOWNLOAD", spec, null)) {
                require(reply.kind.equals("snapshot"), reply.data.toString()); accepted = reply.data;
            }
            String task = accepted.getString("id");
            for (android.app.job.JobInfo job : context.getSystemService(android.app.job.JobScheduler.class).getAllPendingJobs())
                if (task.equals(job.getExtras().getString("task")) && Build.VERSION.SDK_INT >= 34)
                    require(!job.isUserInitiated(), "Automatic background fixture became a UIDT job");
            result.put("backgroundSubmission", "DOWNLOAD/ordinary-job");
            require(!accepted.getString("state").equals("FAILED"), accepted.toString());
            require(server.backgroundExitStarted.await(30, TimeUnit.SECONDS), "Owned background transfer did not start");
            result.put("backgroundActivityExit", admission.leaveForeground());
            server.releaseBackgroundExit.countDown();
            JSONObject completed = operation(task, "WAIT");
            require(completed.getString("state").equals("COMPLETED") && completed.getString("sha256").equals(sha(server.data)), completed.toString());
            result.put("backgroundAfterActivityExit", completed);
            forget(task, new File(completed.getString("path")));
        });
    }
    private void tlsCases() throws Exception {
        int port = Integer.parseInt(tlsArgs.getString("networkTlsPort", "0"));
        require(port >= 1024 && port <= 65535, "Expected owned reverse port");
        int idleMs = Integer.parseInt(tlsArgs.getString("networkTlsIdleMs", "0"));
        require(idleMs == 0 || idleMs == 60_000, "Owned idle window must be exactly 60 seconds");
        String pem = new String(android.util.Base64.decode(tlsArgs.getString("networkTlsCa", ""), android.util.Base64.DEFAULT), StandardCharsets.UTF_8);
        require(pem.length() < 16384 && pem.startsWith("-----BEGIN CERTIFICATE-----"), "Expected bounded owned CA certificate");
        JSONObject trusted = request("/").put("url", "https://localhost:" + port + "/json");
        trusted.getJSONObject("network").put("tls", json("caPem", pem));
        checkCase("tls_rejects_untrusted_ca", () -> {
            JSONObject value = http(request("/").put("url", "https://localhost:" + port + "/json"), owner);
            require(!value.getBoolean("success") && value.getJSONObject("error").getString("code").equals("TLS"), value.toString());
        });
        checkCase("trusted_tls_negotiates_http2", () -> {
            JSONObject value = http(trusted, owner);
            require(value.getBoolean("success") && value.getString("protocol").equals("h2") && value.getInt("status") == 200, value.toString());
            result.put("trustedTls", value);
        });
        checkCase("tls_preserves_hostname_verification", () -> {
            JSONObject wrongHost = new JSONObject(trusted.toString()).put("url", "https://127.0.0.1:" + port + "/json");
            JSONObject value = http(wrongHost, owner);
            require(!value.getBoolean("success") && value.getJSONObject("error").getString("code").equals("TLS"), value.toString());
        });
        checkCase("http2_parallel_streams", () -> {
            JSONObject parallel = new JSONObject(trusted.toString()).put("url", "https://localhost:" + port + "/parallel");
            JSONObject invocation = json("spec", parallel, "session", owner);
            Pending first = start("HTTP", invocation.toString(), null), second = start("HTTP", invocation.toString(), null);
            try (Reply one = first.await(); Reply two = second.await()) {
                for (Reply reply : Arrays.asList(one, two)) require(reply.kind.equals("http") && reply.data.getBoolean("success") && reply.data.getString("protocol").equals("h2"), reply.data.toString());
            }
        });
        checkCase("http2_reuse_256_requests_owned_resources", () -> {
            CompletableFuture<IBinder> boundFixture = new CompletableFuture<>();
            recoveryConnection = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder binder) { boundFixture.complete(binder); }
                @Override public void onServiceDisconnected(ComponentName name) { asyncFailure.compareAndSet(null, new IllegalStateException("Owned metrics fixture disconnected")); }
            };
            Intent intent = new Intent().setComponent(new ComponentName(context.getPackageName(), "com.hewei.hukori.validation.NetworkRecoveryFixture"));
            runner.runOnMainSync(() -> recoveryBound = context.bindService(intent, recoveryConnection, Context.BIND_AUTO_CREATE));
            require(recoveryBound, "Owned metric binding rejected"); IBinder fixture = boundFixture.get(15, TimeUnit.SECONDS);
            RecoveryIdentity identity = recoveryIdentity(fixture, host);
            JSONArray samples = new JSONArray(), resources = new JSONArray();
            result.put("http2Samples", samples).put("networkProcessResources", resources);
            resources.put(resourceSample(fixture, identity.pid));
            for (int round = 0; round < 4; round++) {
                for (int index = 0; index < 64; index++) {
                    JSONObject value = http(trusted, owner);
                    JSONObject sample = new JSONObject(value.getJSONObject("timing").toString())
                            .put("observedElapsedMs", android.os.SystemClock.elapsedRealtime());
                    samples.put(sample);
                    require(value.getBoolean("success") && value.getString("protocol").equals("h2") && sample.getBoolean("connectionReused"), value.toString());
                }
                resources.put(resourceSample(fixture, identity.pid));
            }
            result.put("http2Samples", samples).put("networkProcessResources", resources);
            // The first 64 requests finish lazy startup of the bounded 16-worker pool.
            // Keep the cold sample, but judge retained growth from the warmed round.
            result.put("resourceWarmupRequests", 64);
            int fd = resources.getJSONObject(1).getInt("fdCount"), threads = resources.getJSONObject(1).getInt("threadCount");
            require(fd > 0 && threads > 0, "Resource counters unavailable");
            for (int index = 2; index < resources.length(); index++) {
                JSONObject value = resources.getJSONObject(index);
                require(value.getInt("fdCount") <= fd + 4 && value.getInt("threadCount") <= threads + 4,
                        "FD/thread growth exceeded the fixed workload budget: " + value);
            }
            if (idleMs != 0) {
                JSONObject beforeIdle = resourceSample(fixture, identity.pid);
                CountDownLatch deadline = new CountDownLatch(1);
                android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
                Runnable finished = deadline::countDown;
                try {
                    require(main.postDelayed(finished, idleMs), "Owned idle deadline rejected");
                    require(deadline.await(idleMs + 5_000L, TimeUnit.MILLISECONDS), "Owned idle deadline did not arrive");
                } finally { main.removeCallbacks(finished); }
                JSONObject afterIdle = resourceSample(fixture, identity.pid);
                long elapsed = afterIdle.getLong("elapsedMs") - beforeIdle.getLong("elapsedMs");
                long cpu = afterIdle.getLong("cpuMs") - beforeIdle.getLong("cpuMs");
                result.put("idleResources", new JSONObject().put("before", beforeIdle).put("after", afterIdle)
                        .put("elapsedMs", elapsed).put("cpuMs", cpu).put("requestedMs", idleMs)
                        .put("timerRemoved", true).put("measurement", "single deadline; no interval HTTP or sampling"));
                require(elapsed >= idleMs && elapsed <= idleMs + 10_000L && cpu >= 0 && cpu <= 1_200,
                        "Idle timing/CPU budget exceeded: " + result.getJSONObject("idleResources"));
                require(afterIdle.getInt("fdCount") <= beforeIdle.getInt("fdCount") + 4 &&
                        afterIdle.getInt("threadCount") <= beforeIdle.getInt("threadCount") + 4,
                        "Idle FD/thread growth exceeded budget");
            }
        });
    }
    private JSONObject resourceSample(IBinder fixture, int pid) throws Exception {
        android.os.Parcel request = android.os.Parcel.obtain(), answer = android.os.Parcel.obtain();
        try {
            request.writeInterfaceToken("hukori.owned.network.recovery"); request.writeStrongBinder(host.asBinder());
            require(fixture.transact(IBinder.FIRST_CALL_TRANSACTION + 2, request, answer, 0), "Resource sample rejected"); answer.readException();
            JSONObject value = new JSONObject(answer.readString());
            require(value.getInt("pid") == pid && value.getInt("uid") == android.os.Process.myUid(), "Resource process identity changed"); return value;
        } finally { request.recycle(); answer.recycle(); }
    }
    private JSONObject request(String path) throws Exception {
        return json("id", UUID.randomUUID().toString(), "url", server.url(path), "network", json("identity", "APPLICATION", "proxy", json("mode", "NONE")),
                "cookies", json("mode", "NONE"), "timeouts", json("overallMs", 10000), "outputs", new JSONArray());
    }
    private JSONObject download(String name) throws Exception {
        return json("request", request("/file"), "checksum", true, "connections", 4, "segmentThresholdBytes", 1048576,
                "destination", json("identity", "APPLICATION", "directory", root.getPath(), "fileName", name), "outputs", new JSONArray());
    }
    private JSONObject saf(String name) throws Exception {
        JSONObject spec = download(name); spec.getJSONObject("destination").put("storage", "SAF").put("directory", tree.toString()); return spec;
    }
    private JSONObject http(JSONObject spec, String session) throws Exception {
        if (spec.getJSONObject("cookies").getString("mode").equals("ACTION")) sessions.add(session);
        try (Reply reply = call("HTTP", json("spec", spec, "session", session), null)) { require(reply.kind.equals("http"), reply.data.toString()); return reply.data; }
    }
    private Reply open(String task, JSONObject spec) throws Exception {
        Reply reply = call("OPEN", json("taskId", task, "spec", spec), null);
        if (!reply.kind.equals("opened") && !reply.kind.equals("saved")) { reply.close(); throw new AssertionError(reply.data.toString()); }
        leases.put(task, reply.data); return reply;
    }
    private JSONObject commitSpec(String task, JSONObject lease, long size, String digest) throws Exception { return json("taskId", task, "token", lease.getString("token"), "size", size, "sha256", digest); }
    private JSONObject commit(String task, JSONObject lease, long size, String digest) throws Exception {
        try (Reply reply = call("COMMIT", commitSpec(task, lease, size, digest), null)) { require(reply.kind.equals("saved"), reply.data.toString()); leases.put(task, reply.data); return reply.data; }
    }
    private void abort(String task, JSONObject lease) throws Exception {
        try (Reply reply = call("ABORT", json("taskId", task, "token", lease.getString("token")), null)) { require(reply.kind.equals("done"), reply.data.toString()); leases.remove(task); }
    }
    private void endSession(String session) throws Exception {
        try (Reply reply = start("END_SESSION", JSONObject.quote(session), null).await()) { require(reply.kind.equals("done"), reply.data.toString()); sessions.remove(session); }
    }
    private static void write(Reply opened, byte[] bytes) throws Exception {
        require(opened.file != null, "No writable stage descriptor");
        try (OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(opened.file.getFileDescriptor()))) { output.write(bytes); }
    }
    private static void verifyFile(JSONObject saved, byte[] expected) throws Exception {
        require(saved.getBoolean("published") && saved.getString("sha256").equals(sha(expected)), "Publication not verified");
        require(Arrays.equals(Files.readAllBytes(new File(saved.getString("path")).toPath()), expected), "Published bytes differ");
    }
    private Bundle provider(String method, String fault) {
        Bundle extras = new Bundle(); extras.putString("fault", fault);
        return Objects.requireNonNull(context.getContentResolver().call(Uri.parse("content://" + runner.getContext().getPackageName() + ".network.fixture"), method, owner, extras));
    }
    private Set<String> documents() throws Exception {
        Set<String> result = new HashSet<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        try (android.database.Cursor cursor = context.getContentResolver().query(children, new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID}, null, null, null)) {
            require(cursor != null, "Missing document cursor"); while (cursor.moveToNext()) { require(result.size() < 64, "Owned document budget exceeded"); result.add(cursor.getString(0)); }
        }
        return result;
    }
    private byte[] readUri(Uri uri) throws Exception { try (InputStream input = context.getContentResolver().openInputStream(uri)) { return read(input, 4 * 1024 * 1024); } }
    private Reply call(String operation, JSONObject payload, ParcelFileDescriptor file) throws Exception { return start(operation, payload.toString(), file).await(); }
    private Pending start(String operation, String payload, ParcelFileDescriptor file) throws Exception {
        return start(operation, payload, file, UUID.randomUUID().toString());
    }
    private Pending start(String operation, String payload, ParcelFileDescriptor file, String id) throws Exception {
        require(host != null && pending.size() < 32, "Binder unavailable or fixture budget exceeded");
        Pending call = new Pending(operation, id); pending.put(call.id, call); ownedCallbacks.add(call);
        if ((operation.equals("DOWNLOAD") || operation.equals("USER_DOWNLOAD")) && new JSONObject(payload).optString("operation", "CREATE").equals("CREATE")) downloads.add(call.id);
        try { host.invoke(call.id, operation, payload, file, call.callback); }
        catch (Throwable error) { call.fail(error); if (error instanceof android.os.DeadObjectException) call.retire(); throw error; }
        return call;
    }
    private final class Pending {
        final String id, operation;
        final CompletableFuture<Reply> done = new CompletableFuture<>();
        final CompletableFuture<Void> settled = new CompletableFuture<>();
        final AtomicBoolean terminal = new AtomicBoolean();
        final IHukoriNetworkCallback callback = new IHukoriNetworkCallback.Stub() {
            @Override public void event(String requestId, String kind, String payload, ParcelFileDescriptor incoming) {
                ParcelFileDescriptor captured = null;
                try {
                    require(Binder.getCallingUid() == android.os.Process.myUid() && requestId.equals(id), "Callback owner mismatch");
                    if (incoming != null) captured = ParcelFileDescriptor.dup(incoming.getFileDescriptor());
                    if (kind.equals("progress")) { if (captured != null) captured.close(); return; }
                    if (!terminal.compareAndSet(false, true)) { if (captured != null) captured.close(); throw new IllegalStateException("Duplicate terminal callback"); }
                    final ParcelFileDescriptor file = captured;
                    try { readers.execute(() -> {
                        try {
                            String value = payload;
                            if (kind.equals("http") && file != null) try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(file)) { value = new String(read(input, 12 * 1024 * 1024), StandardCharsets.UTF_8); }
                            Reply reply = new Reply(kind, value.isEmpty() ? new JSONObject() : new JSONObject(value), kind.equals("http") ? null : file);
                            if (!done.complete(reply)) reply.close();
                            retire();
                        } catch (Throwable error) { if (file != null) try { file.close(); } catch (IOException close) { error.addSuppressed(close); } fail(error); }
                    }); } catch (Throwable error) { if (file != null) file.close(); throw error; }
                } catch (Throwable error) { asyncFailure.compareAndSet(null, error); fail(error); }
                finally { if (incoming != null) try { incoming.close(); } catch (IOException error) { asyncFailure.compareAndSet(null, error); } }
            }
        };
        Pending(String operation, String id) { this.operation = operation; this.id = id; }
        void fail(Throwable error) { done.completeExceptionally(error); }
        void retire() { pending.remove(id, this); settled.complete(null); }
        Reply await() throws Exception {
            try { Reply reply = done.get(40, TimeUnit.SECONDS); settled.get(10, TimeUnit.SECONDS); return reply; }
            catch (TimeoutException timeout) {
                try { host.cancel(id); } catch (Throwable error) { timeout.addSuppressed(error); }
                // A deadline is a failure, not evidence that the peer has stopped.
                throw timeout;
            }
        }
    }
    private static final class Reply implements AutoCloseable {
        final String kind; final JSONObject data; final ParcelFileDescriptor file;
        Reply(String kind, JSONObject data, ParcelFileDescriptor file) { this.kind = kind; this.data = data; this.file = file; }
        @Override public void close() throws IOException { if (file != null) file.close(); }
    }
    private final class Server {
        final String name; final byte[] data;
        final Set<String> ranges = ConcurrentHashMap.newKeySet();
        final Map<String,String> rangeValidators = new ConcurrentHashMap<>();
        final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        final CountDownLatch hold = new CountDownLatch(1), releaseHold = new CountDownLatch(1), parallel = new CountDownLatch(4);
        final CountDownLatch slowStarted = new CountDownLatch(1), releaseSlow = new CountDownLatch(1), cancelStarted = new CountDownLatch(1), releaseCancel = new CountDownLatch(1);
        final AtomicBoolean closing = new AtomicBoolean();
        final AtomicBoolean recoveryHeld = new AtomicBoolean();
        final CountDownLatch backgroundExitStarted = new CountDownLatch(1), releaseBackgroundExit = new CountDownLatch(1);
        final CountDownLatch releaseRecovery = new CountDownLatch(1);
        final ServerSocket listener;
        final ThreadPoolExecutor workers;
        final Thread acceptor;
        String redirect = "";
        Server(String name) throws Exception {
            this.name = name; data = new byte[recovery && name.equals("primary") ? 12 * 1024 * 1024 + 57 : 2 * 1024 * 1024 + 17]; for (int i = 0; i < data.length; i++) data[i] = (byte)(i % 251);
            listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")); workers = lane("hukori-network-release-server-" + name, 8);
            acceptor = new Thread(() -> {
                try { while (!closing.get()) {
                    Socket socket = listener.accept(); sockets.add(socket);
                    if (closing.get()) { sockets.remove(socket); socket.close(); continue; }
                    try { workers.execute(() -> serve(socket)); } catch (Throwable error) { sockets.remove(socket); socket.close(); if (!closing.get()) throw error; }
                } } catch (Throwable error) { if (!closing.get()) asyncFailure.compareAndSet(null, error); }
            }, "hukori-network-release-accept-" + name);
            acceptor.setDaemon(true); acceptor.start();
        }
        String url(String path) { return "http://127.0.0.1:" + listener.getLocalPort() + path; }
        void serve(Socket socket) {
            try (Socket owned = socket) {
                InputStream input = new BufferedInputStream(owned.getInputStream()); OutputStream output = new BufferedOutputStream(owned.getOutputStream());
                while (!closing.get()) {
                    String first = line(input); if (first == null) return; String path = first.split(" ")[1].split("\\?", 2)[0];
                    Map<String,String> headers = new LinkedHashMap<>();
                    while (true) { String row = line(input); if (row == null) return; if (row.isEmpty()) break; int colon = row.indexOf(':'); require(colon > 0 && headers.size() < 128, "Invalid fixture header"); headers.put(row.substring(0, colon).toLowerCase(Locale.ROOT), row.substring(colon + 1).trim()); }
                    int size = Integer.parseInt(headers.getOrDefault("content-length", "0")); require(size >= 0 && size <= 1048576, "Body budget exceeded");
                    byte[] body = new byte[size]; new DataInputStream(input).readFully(body); int status = 200; String extra = ""; byte[] response;
                    switch (path) {
                        case "/json": response = "{\"n\":7,\"nil\":null}".getBytes(StandardCharsets.UTF_8); extra = "X-Repeat: one\r\nX-Repeat: two\r\n"; break;
                        case "/echo": response = new JSONObject(headers).toString().getBytes(StandardCharsets.UTF_8); break;
                        case "/body": response = body; break;
                        case "/parallel": parallel.countDown(); require(parallel.await(10, TimeUnit.SECONDS), "Parallel barrier timed out"); response = body; break;
                        case "/cookie": response = new byte[0]; extra = "Set-Cookie: fixture=owned; Path=/\r\n"; break;
                        case "/redirect": status = 302; response = new byte[0]; extra = "Location: " + redirect + "\r\n"; break;
                        case "/large": response = new byte[131089]; Arrays.fill(response, (byte)'A'); break;
                        case "/hold": hold.countDown(); require(releaseHold.await(15, TimeUnit.SECONDS), "Hold deadline"); response = new byte[0]; break;
                        case "/background-exit-file": case "/recovery-file": case "/slow-file": case "/cancel-file": case "/file":
                            extra = "ETag: \"owned-v1\"\r\n"; String range = headers.get("range");
                            if (range == null) response = data;
                            else { ranges.add(range); rangeValidators.put(range, headers.getOrDefault("if-match", "")); String[] ends = range.substring(6).split("-"); int from = Integer.parseInt(ends[0]), to = Integer.parseInt(ends[1]); status = 206;
                                extra += "Content-Range: bytes " + from + "-" + to + "/" + data.length + "\r\n"; response = Arrays.copyOfRange(data, from, to + 1); }
                            break;
                        default: status = 404; response = new byte[0];
                    }
                    output.write(("HTTP/1.1 " + status + " Fixture\r\nContent-Length: " + response.length + "\r\nConnection: keep-alive\r\n" + extra + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    if (path.equals("/recovery-file") && response.length > 6 * 1024 * 1024 && recoveryHeld.compareAndSet(false, true)) {
                        output.write(response, 0, 6 * 1024 * 1024); output.flush();
                        require(releaseRecovery.await(120, TimeUnit.SECONDS), "Owned recovery hold deadline");
                        output.write(response, 6 * 1024 * 1024, response.length - 6 * 1024 * 1024);
                    } else if ((path.equals("/slow-file") || path.equals("/cancel-file") || path.equals("/background-exit-file")) && response.length > 65536) {
                        CountDownLatch begun = path.equals("/background-exit-file") ? backgroundExitStarted : path.equals("/slow-file") ? slowStarted : cancelStarted;
                        CountDownLatch release = path.equals("/background-exit-file") ? releaseBackgroundExit : path.equals("/slow-file") ? releaseSlow : releaseCancel;
                        output.write(response, 0, 65536); output.flush(); begun.countDown();
                        require(release.await(40, TimeUnit.SECONDS), "Owned download hold deadline");
                        output.write(response, 65536, response.length - 65536);
                    } else output.write(response);
                    output.flush();
                }
            } catch (IOException expectedClose) { /* The owned client closes sockets on cancellation and shutdown. */ }
            catch (Throwable error) { asyncFailure.compareAndSet(null, error); }
            finally { sockets.remove(socket); }
        }
        void closeOwned() {
            closing.set(true); releaseBackgroundExit.countDown(); releaseRecovery.countDown(); releaseHold.countDown(); releaseSlow.countDown(); releaseCancel.countDown();
            clean("server-" + name + "-listener-close", listener::close);
            clean("server-" + name + "-acceptor-terminated", () -> { acceptor.join(5000); require(!acceptor.isAlive(), "Acceptor did not exit"); });
            clean("server-" + name + "-sockets-close", () -> {
                IOException error = null;
                for (Socket socket : new ArrayList<>(sockets)) try { socket.close(); } catch (IOException e) { if (error == null) error = e; else error.addSuppressed(e); }
                if (error != null) throw error;
            });
            clean("server-" + name + "-workers-shutdown", workers::shutdown);
            clean("server-" + name + "-workers-terminated", () -> require(workers.awaitTermination(10, TimeUnit.SECONDS), "Server workers did not exit"));
        }
    }
    private static ThreadPoolExecutor lane(String name, int threads) {
        return new ThreadPoolExecutor(threads, threads, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), work -> { Thread thread = new Thread(work, name); thread.setDaemon(true); return thread; });
    }
    private static JSONObject field(String name, String value, boolean sensitive) throws Exception { return json("name", name, "value", value, "sensitive", sensitive); }
    private static JSONObject output(String id, String pointer, boolean required) throws Exception { return json("id", id, "field", "JSON_POINTER", "name", id, "pointer", pointer, "required", required); }
    private static JSONObject json(Object... pairs) throws Exception { JSONObject result = new JSONObject(); for (int i = 0; i < pairs.length; i += 2) result.put((String)pairs[i], pairs[i + 1]); return result; }
    private static void require(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static String trace(Throwable error) { return android.util.Log.getStackTraceString(error); }
    private static String sha(byte[] bytes) throws Exception { StringBuilder text = new StringBuilder(); for (byte b : MessageDigest.getInstance("SHA-256").digest(bytes)) text.append(String.format(Locale.ROOT, "%02x", b & 255)); return text.toString(); }
    private static byte[] read(InputStream input, int maximum) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(); byte[] buffer = new byte[8192]; int count;
        while ((count = input.read(buffer)) != -1) { if (count > maximum - bytes.size()) throw new IOException("Fixture input budget exceeded"); bytes.write(buffer, 0, count); }
        return bytes.toByteArray();
    }
    private static String line(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (bytes.size() <= 8192) { int b = input.read(); if (b < 0) return null; if (b == 10) { String text = bytes.toString("ISO-8859-1"); return text.endsWith("\r") ? text.substring(0, text.length() - 1) : text; } bytes.write(b); }
        throw new IOException("Fixture header exceeds budget");
    }
}
