package com.hewei.hukori.validation;

import android.content.ContentProvider;
import android.content.ClipDescription;
import android.content.res.AssetFileDescriptor;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.os.Process;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Framework-only source in the test APK's own UID; no target-app classes or user files. */
public final class CapabilityBlockingShareProvider extends ContentProvider {
    private static final String OWNER = "com.hewei.hukori.capabilitybatchhewei.editorcheck";
    private static final class Slot {
        final String nonce, mode;
        final ResultReceiver entered;
        final CountDownLatch releaseOpen = new CountDownLatch(1);
        boolean claimed, cancelled;
        ParcelFileDescriptor writer;
        Runnable expiry;
        Slot(String nonce, String mode, ResultReceiver entered) {
            this.nonce = nonce; this.mode = mode; this.entered = entered;
        }
    }
    private final Object lock = new Object();
    private final Handler main = new Handler(Looper.getMainLooper());
    private Slot slot;
    private String authority;

    @Override public boolean onCreate() {
        authority = getContext().getPackageName() + ".blocking-share";
        // The same androidTest source set serves other tasks; stay dormant in their packages.
        if (!(OWNER + ".test").equals(getContext().getPackageName())) return true;
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try (java.io.FileWriter out = new java.io.FileWriter(new File(getContext().getCacheDir(), "capability-source-uncaught.txt"))) {
                out.write(error.toString());
            } catch (Throwable ignored) { }
            Runtime.getRuntime().halt(2);
        });
        return true;
    }
    private void caller() {
        if (!(OWNER + ".test").equals(getContext().getPackageName())) throw new SecurityException("Wrong owned package");
        try {
            int uid = getContext().getPackageManager().getApplicationInfo(OWNER, 0).uid;
            if (Binder.getCallingUid() != uid && Binder.getCallingUid() != Process.myUid()) throw new SecurityException("Wrong owned caller");
        } catch (android.content.pm.PackageManager.NameNotFoundException error) { throw new SecurityException(error); }
    }
    private Slot selected(String nonce) {
        if (nonce == null || !nonce.matches("[0-9]+")) throw new IllegalArgumentException("Invalid owned nonce");
        synchronized (lock) {
            if (slot == null || !slot.nonce.equals(nonce)) throw new IllegalStateException("Owned source absent");
            return slot;
        }
    }
    private Slot selected(Uri uri) {
        if (!"content".equals(uri.getScheme()) || !authority.equals(uri.getAuthority()) ||
            uri.getQuery() != null || uri.getFragment() != null || uri.getPathSegments().size() != 1)
            throw new IllegalArgumentException("Invalid owned source URI");
        return selected(uri.getLastPathSegment());
    }
    private void release(Slot value) {
        ParcelFileDescriptor writer;
        synchronized (lock) {
            if (slot != value) return;
            if (value.expiry != null) main.removeCallbacks(value.expiry);
            value.expiry = null;
            value.cancelled = true;
            value.releaseOpen.countDown();
            writer = value.writer;
        }
        try { if (writer != null) writer.close(); }
        catch (IOException error) { throw new IllegalStateException("Owned writer did not close", error); }
        synchronized (lock) { if (slot == value) { value.writer = null; slot = null; } }
    }
    @Override public Bundle call(String method, String nonce, Bundle extras) {
        caller();
        if ("reserve".equals(method)) {
            if (nonce == null || !nonce.matches("[0-9]+") || extras == null) throw new IllegalArgumentException("Missing owned request");
            String mode = extras.getString("mode");
            if (!"open".equals(mode) && !"read".equals(mode)) throw new IllegalArgumentException("Invalid owned mode");
            ResultReceiver receiver = extras.getParcelable("entered");
            if (receiver == null) throw new IllegalArgumentException("Missing owned callback");
            Slot value = new Slot(nonce, mode, receiver);
            synchronized (lock) {
                if (slot != null) throw new IllegalStateException("Previous owned source still active");
                slot = value;
                // One deadline releases abandoned test resources; it never polls source state.
                value.expiry = () -> { try { release(value); } catch (Throwable error) { android.util.Log.e("HukoriOwnedSource", "Owned expiry failed", error); } };
                if (!main.postDelayed(value.expiry, 30000)) { slot = null; throw new IllegalStateException("Expiry rejected"); }
            }
            Bundle result = new Bundle(); result.putString("uri", "content://" + authority + "/" + nonce); return result;
        }
        Slot value = selected(nonce);
        if ("status".equals(method)) {
            synchronized (lock) {
                Bundle result = new Bundle();
                result.putInt("uid", Process.myUid());
                result.putBoolean("claimed", value.claimed);
                result.putBoolean("cancelled", value.cancelled);
                result.putBoolean("writerOpen", value.writer != null && value.writer.getFileDescriptor().valid());
                return result;
            }
        }
        if ("release".equals(method)) { release(value); return Bundle.EMPTY; }
        throw new IllegalArgumentException("Unknown owned test operation");
    }
    // ContentResolver routes read-only openFileDescriptor through openTypedAssetFile.
    // The framework defaults discard CancellationSignal before calling openFile; preserve it
    // explicitly so this fixture exercises real remote cancellation instead of failing setup.
    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        return openAssetFile(uri, mode, null);
    }
    @Override public AssetFileDescriptor openAssetFile(Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
        return new AssetFileDescriptor(openFile(uri, mode, signal), 0, AssetFileDescriptor.UNKNOWN_LENGTH);
    }
    @Override public AssetFileDescriptor openTypedAssetFile(Uri uri, String mime, Bundle options) throws FileNotFoundException {
        return openTypedAssetFile(uri, mime, options, null);
    }
    @Override public AssetFileDescriptor openTypedAssetFile(Uri uri, String mime, Bundle options, CancellationSignal signal) throws FileNotFoundException {
        if (!"*/*".equals(mime) && !ClipDescription.compareMimeTypes(getType(uri), mime))
            throw new FileNotFoundException("Unsupported owned MIME type");
        return openAssetFile(uri, "r", signal);
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException { return openFile(uri, mode, null); }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode, CancellationSignal signal) throws FileNotFoundException {
        caller();
        if (!"r".equals(mode)) throw new FileNotFoundException("Read only");
        Slot value = selected(uri);
        synchronized (lock) {
            if (slot != value || value.claimed || value.cancelled) throw new FileNotFoundException("Owned source unavailable");
            value.claimed = true;
        }
        if ("open".equals(value.mode)) {
            if (signal == null) throw new IllegalArgumentException("Missing cancellation");
            signal.setOnCancelListener(() -> {
                synchronized (lock) { value.cancelled = true; }
                value.releaseOpen.countDown();
            });
            try {
                value.entered.send(1, Bundle.EMPTY);
                if (!value.releaseOpen.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Open cancellation not delivered");
                signal.throwIfCanceled();
                throw new FileNotFoundException("Owned source released before open");
            } catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException(error); }
            finally { signal.setOnCancelListener(null); }
        }
        ParcelFileDescriptor[] pipe;
        try { pipe = ParcelFileDescriptor.createPipe(); }
        catch (IOException error) { throw new IllegalStateException(error); }
        try {
            synchronized (lock) {
                if (slot != value || value.cancelled) throw new IllegalStateException("Owned source was released");
                value.writer = pipe[1];
            }
            android.system.Os.write(pipe[1].getFileDescriptor(), new byte[] {42}, 0, 1);
            value.entered.send(1, Bundle.EMPTY);
            // Binder transfers and closes the returned descriptor; retain only the writer.
            return pipe[0];
        } catch (Throwable error) {
            for (ParcelFileDescriptor fd : pipe) try { fd.close(); } catch (Throwable close) { error.addSuppressed(close); }
            synchronized (lock) { if (value.writer == pipe[1]) value.writer = null; }
            throw new IllegalStateException(error);
        }
    }
    @Override public void shutdown() { Slot value; synchronized (lock) { value = slot; } if (value != null) release(value); super.shutdown(); }
    @Override public String getType(Uri uri) { caller(); selected(uri); return "application/octet-stream"; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) { caller(); selected(uri); return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("Read only"); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException("Read only"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException("Read only"); }
}
