package com.hewei.hukori.validation;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.UUID;

/** Test-APK-only, owned documents. No target APK, user directory or system process is modified. */
public final class NetworkStorageProvider extends DocumentsProvider {
    private static final Object LOCK = new Object();
    private static final int FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final String[] COLUMNS = { DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_FLAGS };

    private static String uuid(String value) {
        if (value == null || !UUID.fromString(value).toString().equals(value)) throw new IllegalArgumentException("Expected owned UUID");
        return value;
    }
    private static File root(Context context) { return new File(context.getNoBackupFilesDir(), "hukori-network-document-fixture"); }
    private static File run(Context context, String id) throws FileNotFoundException {
        File result = new File(root(context), uuid(id));
        if (!result.isDirectory()) throw new FileNotFoundException("Unknown owned run");
        return result;
    }
    private File directory(String documentId) throws FileNotFoundException {
        return run(getContext(), documentId.split("/", -1)[0]);
    }
    private File data(String documentId) throws FileNotFoundException {
        String[] parts = documentId.split("/", -1);
        if (parts.length != 2) throw new FileNotFoundException("Not an owned file");
        File file = new File(directory(documentId), uuid(parts[1]) + ".data");
        if (!file.isFile()) throw new FileNotFoundException("Unknown owned document");
        return file;
    }
    private static File meta(File data) { return new File(data.getParentFile(), data.getName().replace(".data", ".name")); }
    private static String text(File file) throws IOException { return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8); }
    private static void text(File file, String value) throws IOException { Files.write(file.toPath(), value.getBytes(StandardCharsets.UTF_8)); }
    private static FileNotFoundException failure(Exception error) {
        FileNotFoundException result = new FileNotFoundException(error.toString()); result.initCause(error); return result;
    }
    private static void name(String value) {
        if (value == null || value.isEmpty() || value.length() > 240 || value.contains("/") || value.contains("\\") || value.equals(".") || value.equals(".."))
            throw new IllegalArgumentException("Invalid fixture name");
    }
    private static boolean startup(Context context) {
        // This unprivileged test APK has no target-app dependencies; catch startup failures locally.
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try { text(new File(context.getFilesDir(), "network-provider-uncaught.txt"), android.util.Log.getStackTraceString(error)); }
            catch (Throwable ignored) { }
            Runtime.getRuntime().halt(2);
        });
        try { File root = root(context); return root.isDirectory() || root.mkdirs(); }
        catch (Throwable error) {
            try { text(new File(context.getFilesDir(), "network-provider-startup.txt"), android.util.Log.getStackTraceString(error)); }
            catch (Throwable ignored) { }
            return false;
        }
    }
    @Override public boolean onCreate() { return startup(getContext()); }
    @Override public Cursor queryRoots(String[] projection) {
        // Deliberately not advertised in DocumentsUI. Only the explicitly granted UUID tree exists.
        return new MatrixCursor(projection == null ? new String[]{DocumentsContract.Root.COLUMN_ROOT_ID} : projection);
    }
    @Override public boolean isChildDocument(String parent, String child) {
        try { return !parent.contains("/") && child.startsWith(uuid(parent) + "/") && data(child).isFile(); }
        catch (Exception error) { return false; }
    }
    private void row(MatrixCursor cursor, String id) throws IOException {
        boolean folder = !id.contains("/"); File file = folder ? directory(id) : data(id);
        String display = folder ? "Hukori owned SAF fixture" : text(meta(file));
        Object[] values = new Object[cursor.getColumnCount()];
        for (int i = 0; i < values.length; i++) {
            String c = cursor.getColumnNames()[i];
            if (c.equals(DocumentsContract.Document.COLUMN_DOCUMENT_ID)) values[i] = id;
            else if (c.equals(DocumentsContract.Document.COLUMN_DISPLAY_NAME)) values[i] = display;
            else if (c.equals(DocumentsContract.Document.COLUMN_MIME_TYPE)) values[i] = folder ? DocumentsContract.Document.MIME_TYPE_DIR : "application/octet-stream";
            else if (c.equals(DocumentsContract.Document.COLUMN_SIZE)) values[i] = folder ? 0L : file.length();
            else if (c.equals(DocumentsContract.Document.COLUMN_FLAGS)) values[i] = folder ? DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE :
                DocumentsContract.Document.FLAG_SUPPORTS_WRITE | DocumentsContract.Document.FLAG_SUPPORTS_DELETE | DocumentsContract.Document.FLAG_SUPPORTS_RENAME;
        }
        cursor.addRow(values);
    }
    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        synchronized (LOCK) {
            MatrixCursor cursor = new MatrixCursor(projection == null ? COLUMNS : projection);
            try { row(cursor, id); return cursor; } catch (Exception error) { cursor.close(); throw failure(error); }
        }
    }
    @Override public Cursor queryChildDocuments(String parent, String[] projection, String sortOrder) throws FileNotFoundException {
        synchronized (LOCK) {
            MatrixCursor cursor = new MatrixCursor(projection == null ? COLUMNS : projection);
            try {
                File directory = run(getContext(), parent);
                File[] files = directory.listFiles((dir, n) -> n.endsWith(".data"));
                if (files == null || files.length > 64) throw new IOException("Owned fixture directory budget");
                Arrays.sort(files);
                for (File file : files) row(cursor, parent + "/" + file.getName().replace(".data", ""));
                return cursor;
            } catch (Exception error) { cursor.close(); throw failure(error); }
        }
    }
    @Override public String createDocument(String parent, String mime, String display) throws FileNotFoundException {
        synchronized (LOCK) {
            try {
                name(display); File directory = run(getContext(), parent);
                File[] files = directory.listFiles((dir, n) -> n.endsWith(".data"));
                if (files == null || files.length >= 64) throw new IOException("Owned fixture directory budget");
                String id = UUID.randomUUID().toString(); File file = new File(directory, id + ".data");
                if (!file.createNewFile()) throw new IOException("Duplicate fixture identity");
                try { text(meta(file), display); } catch (Exception error) { Files.delete(file.toPath()); throw error; }
                return parent + "/" + id;
            } catch (Exception error) { throw failure(error); }
        }
    }
    @Override public String renameDocument(String id, String display) throws FileNotFoundException {
        synchronized (LOCK) {
            try {
                name(display); File file = data(id); File control = new File(file.getParentFile(), "fault");
                String fault = control.isFile() ? text(control) : "";
                if (fault.equals("rename-before")) throw new IOException("Owned injected failure before rename");
                text(meta(file), display);
                if (fault.equals("rename-after")) throw new IOException("Owned injected failure after stable-ID rename");
                return null; // Stable ID: DocumentsContract returns the original URI.
            } catch (Exception error) { throw failure(error); }
        }
    }
    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
        if (signal != null) signal.throwIfCanceled();
        if (!Arrays.asList("r", "w", "wt", "rw", "rwt").contains(mode)) throw new IllegalArgumentException("Fixture mode");
        return ParcelFileDescriptor.open(data(id), ParcelFileDescriptor.parseMode(mode));
    }
    @Override public void deleteDocument(String id) throws FileNotFoundException {
        synchronized (LOCK) {
            try { File file = data(id); Files.delete(file.toPath()); Files.delete(meta(file).toPath()); }
            catch (Exception error) { throw failure(error); }
        }
    }

    /** Bootstrap the explicit tree grant without MANAGE_DOCUMENTS or a user folder. */
    public static final class Control extends ContentProvider {
        @Override public boolean onCreate() { return startup(getContext()); }
        @Override public Bundle call(String method, String arg, Bundle extras) {
            Context context = getContext();
            String target = context.getPackageName().replaceFirst("\\.test$", "");
            int caller = Binder.getCallingUid();
            String[] packages = context.getPackageManager().getPackagesForUid(caller);
            if (!(target.equals("com.hewei.hukori") || NetworkReleaseChecks.ownedPackage(target)) || packages == null || !Arrays.asList(packages).contains(target) ||
                context.getPackageManager().checkSignatures(caller, android.os.Process.myUid()) != PackageManager.SIGNATURE_MATCH)
                throw new SecurityException("Only the corresponding signed owned instrumentation target may use this fixture");
            String id = uuid(arg);
            Uri tree = DocumentsContract.buildTreeDocumentUri(context.getPackageName() + ".network.documents", id);
            long identity = Binder.clearCallingIdentity();
            try {
                synchronized (LOCK) {
                    Bundle result = new Bundle();
                    if (method.equals("begin")) {
                        File directory = new File(root(context), id);
                        if (!directory.mkdir()) throw new IOException("Run already exists");
                        context.grantUriPermission(target, tree, FLAGS | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                        result.putString("tree", tree.toString());
                    } else if (method.equals("fault")) {
                        String fault = extras == null ? "" : extras.getString("fault", "");
                        if (!Arrays.asList("", "rename-before", "rename-after").contains(fault)) throw new IllegalArgumentException("Fixture fault");
                        text(new File(run(context, id), "fault"), fault);
                    } else if (method.equals("revoke") || method.equals("end")) {
                        context.revokeUriPermission(target, tree, FLAGS);
                        if (method.equals("end")) {
                            File directory = new File(root(context), id);
                            File[] files = directory.exists() ? directory.listFiles() : new File[0];
                            if (files == null || files.length > 129) throw new IOException("Cleanup budget");
                            for (File file : files) {
                                if (!file.isFile()) throw new IOException("Unexpected owned fixture child");
                                Files.delete(file.toPath());
                            }
                            Files.deleteIfExists(directory.toPath()); result.putBoolean("removed", !directory.exists());
                        }
                    } else throw new IllegalArgumentException("Unknown fixture control");
                    result.putInt("providerUid", android.os.Process.myUid());
                    return result;
                }
            } catch (Exception error) { throw new IllegalStateException("Owned SAF fixture control failed", error); }
            finally { Binder.restoreCallingIdentity(identity); }
        }
        @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { throw new UnsupportedOperationException(); }
        @Override public String getType(Uri u) { return null; }
        @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    }
}
