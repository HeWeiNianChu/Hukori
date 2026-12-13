package com.hewei.hukori.validation;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.os.Process;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.json.JSONObject;

/** Records test failures even when the minified target omits a Kotlin helper. */
public final class ApplicationDirectoryFailures {
    private ApplicationDirectoryFailures() {}

    public static String trace(Throwable error) {
        StringWriter buffer = new StringWriter();
        error.printStackTrace(new PrintWriter(buffer));
        return buffer.toString();
    }

    public static void suppress(Throwable primary, Throwable secondary) {
        if (primary != secondary) primary.addSuppressed(secondary);
    }

    public static void write(File file, String text) throws Exception {
        try (FileOutputStream stream = new FileOutputStream(file)) {
            stream.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    public static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (FileInputStream stream = new FileInputStream(file)) {
            byte[] buffer = new byte[32768];
            int count;
            while ((count = stream.read(buffer)) >= 0) digest.update(buffer, 0, count);
        }
        char[] alphabet = "0123456789abcdef".toCharArray();
        byte[] bytes = digest.digest();
        char[] text = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int value = bytes[i] & 255;
            text[i * 2] = alphabet[value >>> 4];
            text[i * 2 + 1] = alphabet[value & 15];
        }
        return new String(text);
    }

    public static String bounded(String text) {
        return text.substring(0, Math.min(text.length(), 16384));
    }

    public static void install(Instrumentation runner) {
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> fatal(runner, error));
    }

    public static void fatal(Instrumentation runner, Throwable error) {
        try {
            write(new File(runner.getTargetContext().getFilesDir(),
                    "application-directory-uncaught-" + Process.myPid() + ".txt"), trace(error));
        } catch (Throwable ignored) {
            // Never delegate probe failures to AndroidRuntime's system crash reporter.
        }
        Runtime.getRuntime().halt(2);
    }

    public static void finish(Instrumentation runner, Throwable error) {
        String reportPath = "none";
        try {
            JSONObject report = new JSONObject().put("status", "failed")
                    .put("source", "authenticated-system-directory")
                    .put("error", trace(error)).put("cleanupComplete", false)
                    .put("boundary", "Test startup or export failed; resource cleanup is unconfirmed");
            File parent = runner.getTargetContext().getExternalFilesDir(null);
            if (parent == null) throw new IllegalStateException("External evidence directory unavailable");
            File directory = new File(parent, "application-directory-" + UUID.randomUUID());
            if (!directory.mkdirs()) throw new IllegalStateException("Cannot create failure evidence directory");
            File file = new File(directory, "report.json");
            write(file, report.toString(2));
            reportPath = file.getAbsolutePath();
        } catch (Throwable reportingError) {
            suppress(error, reportingError);
        }
        Bundle result = new Bundle();
        result.putString("stream", "HUKORI_APPLICATION_DIRECTORY failed file=" + reportPath + "\n");
        result.putString("failure", trace(error));
        try {
            runner.finish(Activity.RESULT_CANCELED, result);
        } catch (Throwable finishingError) {
            suppress(error, finishingError);
            fatal(runner, error);
        }
    }
}
