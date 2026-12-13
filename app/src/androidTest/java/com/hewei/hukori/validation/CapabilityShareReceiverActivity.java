package com.hewei.hukori.validation;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/** Framework-only receiver: the test APK runs this in its own UID, outside instrumentation. */
public final class CapabilityShareReceiverActivity extends Activity {
    public static final String RESULT = "com.hewei.hukori.validation.CAPABILITY_SHARE_RESULT";
    private final String instance = java.util.UUID.randomUUID().toString();
    private static final String OWNER = "com.hewei.hukori.capabilitybatchhewei.editorcheck";

    @Override public void onCreate(Bundle state) {
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            try (java.io.FileWriter out = new java.io.FileWriter(new File(getCacheDir(), "capability-share-uncaught.txt"))) {
                out.write(error.toString());
            } catch (Throwable ignored) { }
            Runtime.getRuntime().halt(2);
        });
        super.onCreate(state);
        if (!getPackageName().equals(OWNER + ".test")) { finish(); return; }
        inspect(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        inspect(intent);
    }

    private void inspect(Intent source) {
        boolean probe = source.hasExtra("probeUris");
        JSONObject report = new JSONObject();
        String nonce = "";
        try {
            nonce = probe ? source.getStringExtra("probeNonce") : source.getStringExtra(Intent.EXTRA_TEXT);
            if (nonce == null || !nonce.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) throw new IllegalArgumentException("Missing owned test identity");
            report.put("uid", Process.myUid()).put("pid", Process.myPid()).put("instance", instance)
                .put("probe", probe).put("flags", source.getFlags());
            ArrayList<Uri> uris = new ArrayList<>();
            if (probe) {
                ArrayList<String> values = source.getStringArrayListExtra("probeUris");
                if (values != null) for (String value : values) uris.add(Uri.parse(value));
            } else if (Intent.ACTION_SEND_MULTIPLE.equals(source.getAction())) {
                ArrayList<Uri> values = source.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (values != null) uris.addAll(values);
            } else {
                Uri value = source.getParcelableExtra(Intent.EXTRA_STREAM);
                if (value != null) uris.add(value);
            }
            if (uris.isEmpty() || uris.size() > 2) throw new IllegalArgumentException("Unexpected owned URI count");
            JSONArray items = new JSONArray();
            for (Uri uri : uris) {
                if (!"content".equals(uri.getScheme()) || !(OWNER + ".share-content").equals(uri.getAuthority())) throw new IllegalArgumentException("URI is outside the owned provider");
                JSONObject item = new JSONObject().put("uri", uri.toString())
                    .put("readGrant", checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
                    .put("writeGrant", checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED);
                try (InputStream input = getContentResolver().openInputStream(uri)) {
                    if (input == null) throw new IllegalStateException("Missing owned attachment stream");
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[1024]; int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (bytes.size() + count > 16384) throw new IllegalArgumentException("Owned test input exceeded budget");
                        bytes.write(buffer, 0, count);
                    }
                    item.put("readSucceeded", true).put("text", new String(bytes.toByteArray(), StandardCharsets.UTF_8));
                } catch (Exception error) { item.put("readSucceeded", false).put("readError", error.toString()); }
                items.put(item);
            }
            report.put("items", items);
        } catch (Throwable error) {
            try { report.put("failure", error.toString()); } catch (Exception ignored) { }
        }
        try {
            sendBroadcast(new Intent(RESULT).setPackage(OWNER).putExtra("nonce", nonce).putExtra("report", report.toString()));
        } finally {
            // Keep the granted Activity alive until the post-release probe. Finishing it here
            // would let Activity lifetime revoke the grant and mask a broken provider release.
            if (probe || report.has("failure")) finish();
        }
    }
}
