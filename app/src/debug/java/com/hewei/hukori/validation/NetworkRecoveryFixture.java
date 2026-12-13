package com.hewei.hukori.validation;

import android.app.Service;
import android.content.Intent;
import android.os.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Debug-only, same-UID, self-exit fixture. No caller-selected process can be terminated. */
public final class NetworkRecoveryFixture extends Service {
    private static final String PACKAGE = "com.hewei.hukori.network.editorcheck";
    private static final String DESCRIPTOR = "hukori.owned.network.recovery";
    private final String nonce = UUID.randomUUID().toString();
    private final AtomicBoolean armed = new AtomicBoolean();
    private boolean validProcess;
    private boolean ownedProcess() throws IOException {
        if (!PACKAGE.equals(getPackageName()) && !"com.hewei.hukori.networkverify.editorcheck".equals(getPackageName())) return false;
        byte[] bytes = new byte[256];
        try (InputStream in = new FileInputStream("/proc/self/cmdline")) {
            int count = in.read(bytes); if (count <= 0) return false;
            int end = 0; while (end < count && bytes[end] != 0) end++;
            return (getPackageName() + ":network").equals(new String(bytes, 0, end, StandardCharsets.UTF_8));
        }
    }
    @Override public void onCreate() {
        super.onCreate();
        try { validProcess = ownedProcess(); } catch (IOException error) { validProcess = false; }
        if (!validProcess) return;
        Thread.setDefaultUncaughtExceptionHandler((thread, failure) -> {
            try (FileOutputStream out = new FileOutputStream(new File(getCacheDir(), "hukori-network-recovery-startup.txt"), true)) {
                out.write(android.util.Log.getStackTraceString(failure).getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) { }
            Runtime.getRuntime().halt(2);
        });
    }
    @Override public IBinder onBind(Intent intent) {
        if (!validProcess) return null;
        return new Binder() {
            private volatile IBinder verifiedEndpoint;
            @Override protected boolean onTransact(int code, Parcel input, Parcel reply, int flags) {
                try {
                    if (code != FIRST_CALL_TRANSACTION && code != FIRST_CALL_TRANSACTION + 1 && code != FIRST_CALL_TRANSACTION + 2) return false;
                    input.enforceInterface(DESCRIPTOR);
                    if (Binder.getCallingUid() != android.os.Process.myUid() || !ownedProcess()) throw new SecurityException("Not the owned network process");
                    if (reply == null) throw new IllegalArgumentException("Reply required");
                    if (code == FIRST_CALL_TRANSACTION) {
                        IBinder endpoint = input.readStrongBinder();
                        IInterface local = endpoint == null ? null : endpoint.queryLocalInterface("com.hewei.hukori.ipc.IHukoriNetworkHost");
                        if (!(endpoint instanceof Binder) || !(local instanceof com.hewei.hukori.ipc.IHukoriNetworkHost) || local.asBinder() != endpoint)
                            throw new SecurityException("Endpoint is not local to this owned network process");
                        verifiedEndpoint = endpoint;
                        reply.writeNoException(); reply.writeInt(android.os.Process.myPid()); reply.writeInt(android.os.Process.myUid()); reply.writeString(nonce); return true;
                    }
                    if (code == FIRST_CALL_TRANSACTION + 2) {
                        IBinder endpoint = input.readStrongBinder();
                        if (verifiedEndpoint == null || endpoint != verifiedEndpoint || !endpoint.isBinderAlive())
                            throw new SecurityException("Resource sample endpoint changed");
                        String[] descriptors = new File("/proc/self/fd").list(), threads = new File("/proc/self/task").list();
                        org.json.JSONObject sample = new org.json.JSONObject().put("pid", android.os.Process.myPid())
                                .put("uid", android.os.Process.myUid()).put("elapsedMs", SystemClock.elapsedRealtime())
                                .put("cpuMs", android.os.Process.getElapsedCpuTime()).put("pssKb", Debug.getPss())
                                .put("nativeAllocatedBytes", Debug.getNativeHeapAllocatedSize())
                                .put("fdCount", descriptors == null ? -1 : descriptors.length)
                                .put("threadCount", threads == null ? -1 : threads.length);
                        reply.writeNoException(); reply.writeString(sample.toString()); return true;
                    }
                    String session = input.readString(); String token = input.readString(); int pid = input.readInt();
                    IBinder endpoint = input.readStrongBinder();
                    if (verifiedEndpoint == null || endpoint != verifiedEndpoint || !endpoint.isBinderAlive())
                        throw new SecurityException("Self-exit endpoint changed");
                    if (session == null || !UUID.fromString(session).toString().equals(session) || !nonce.equals(token) || pid != android.os.Process.myPid())
                        throw new SecurityException("Owned session/nonce/PID mismatch");
                    if (!armed.compareAndSet(false, true)) throw new SecurityException("Self-exit already armed");
                    try (FileOutputStream out = new FileOutputStream(new File(getCacheDir(), "hukori-network-self-exit-" + session + ".txt"))) {
                        out.write((session + "\n" + pid + "\n" + android.os.Process.myUid() + "\n").getBytes(StandardCharsets.UTF_8)); out.getFD().sync();
                    }
                    reply.writeNoException();
                    new Handler(Looper.getMainLooper()).post(() -> android.os.Process.killProcess(android.os.Process.myPid()));
                    return true;
                } catch (Exception error) {
                    try (FileOutputStream out = new FileOutputStream(new File(getCacheDir(), "hukori-network-recovery-call.txt"), true)) {
                        out.write(android.util.Log.getStackTraceString(error).getBytes(StandardCharsets.UTF_8));
                    } catch (Exception ignored) { }
                    if (reply != null) reply.writeException(error instanceof SecurityException ? error :
                            new IllegalStateException("Owned recovery fixture rejected: " + error.getClass().getSimpleName()));
                    return true;
                }
            }
        };
    }
}
