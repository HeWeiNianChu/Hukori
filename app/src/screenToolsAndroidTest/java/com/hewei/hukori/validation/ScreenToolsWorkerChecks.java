package com.hewei.hukori.validation;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.MultiFormatWriter;
import com.google.zxing.Result;
import com.google.zxing.common.BitMatrix;
import com.hewei.hukori.screentools.worker.HukoriBarcodeScanner;
import com.hewei.hukori.screentools.worker.ocr.HukoriOcrEngine;
import com.hewei.hukori.screentools.worker.ocr.OcrExtensionUnavailableException;
import com.hewei.hukori.screentools.worker.ocr.OcrRequest;
import com.hewei.hukori.screentools.worker.text.HukoriSegmenter;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Callable;
import kotlin.Unit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Pure production algorithms on generated input. No screen, system action, IPC worker or external data. */
public final class ScreenToolsWorkerChecks {
    private static final String TEXT = "测试 12345";
    private static final String QR = "Hukori-owned-offline-20261127";
    // An unsuccessful native close is not retirement. Keep its owner until the process actually exits.
    private static final List<Object> UNRETIRED = new ArrayList<>();
    private static final List<String> RETIREMENT_ERRORS = new ArrayList<>();

    private ScreenToolsWorkerChecks() {}

    public static void run(Instrumentation runner) {
        File directory = null;
        JSONObject report = new JSONObject();
        JSONArray rows = new JSONArray();
        Throwable failure = null;
        Bitmap text = null, lineImage = null, qr = null, blank = null;
        try {
            require(RETIREMENT_ERRORS.isEmpty(), "A previous native owner did not retire; do not retry in this process");
            Context context = runner.getTargetContext();
            require(context.getPackageName().equals(ScreenToolsDeviceChecks.PACKAGE), "Unexpected test package");
            require(Build.MODEL.equals("GM1910") && Build.DEVICE.equals("guacamoleb"), "Worker acceptance is GM1910 only");
            require(Process.myUid() % 100000 >= 10000 && Process.myUid() == context.getApplicationInfo().uid,
                    "The worker must be exclusively owned by this unprivileged test application");
            require(Process.is64Bit(), "The actual worker process must be ARMv8/64-bit");
            File evidenceRoot = context.getExternalFilesDir(null);
            require(evidenceRoot != null, "Owned external-files evidence storage is unavailable");
            directory = new File(evidenceRoot, "screen-tools-worker-" + System.currentTimeMillis());
            require(directory.mkdirs(), "Cannot create the new owned evidence directory");
            report.put("scope", "Owned offline copy algorithms only; no system actions or screen content")
                    .put("inputOrigin", "synthetic-in-process").put("package", context.getPackageName())
                    .put("model", Build.MODEL).put("device", Build.DEVICE).put("sdk", Build.VERSION.SDK_INT)
                    .put("processUid", Process.myUid()).put("applicationUid", context.getApplicationInfo().uid)
                    .put("processPid", Process.myPid()).put("process64Bit", Process.is64Bit())
                    .put("systemActionsExecuted", false).put("checks", rows)
                    .put("nativeHeapBeforeBytes", Debug.getNativeHeapAllocatedSize())
                    .put("performanceScope", "Raw synchronous recognize/line calls, including lazy model preparation; constructor, close and evidence output excluded. Not end-to-end, leak or speedup acceptance");

            text = Bitmap.createBitmap(960, 192, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(text);
            canvas.drawColor(Color.WHITE);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(Color.BLACK);
            paint.setTextSize(100);
            paint.setTypeface(Typeface.create("sans-serif", Typeface.BOLD));
            require(paint.measureText(TEXT) < 896, "Synthetic text would be clipped");
            canvas.drawText(TEXT, 32, 136, paint);
            report.put("inputImage", writeImage(directory, "ocr-input.png", text).put("text", TEXT));
            // Bundled OCR models and ONNX/OpenCV libraries were intentionally externalized;
            // verify the main APK enforces process ownership, request cancellation, and the
            // explicit OcrExtensionUnavailableException contract (see docs/ocr-extension-externalization.md).
            try (Owned<HukoriOcrEngine> owner = own("ocr-extension-stub", () -> new HukoriOcrEngine(context))) {
                HukoriOcrEngine engine = owner.value;
                try (Owned<OcrRequest> request = own("ocr-cancelled-request", OcrRequest::new)) {
                    request.value.cancel();
                    boolean rejected = false;
                    try { engine.recognize(text, request.value, false); }
                    catch (CancellationException expected) { rejected = true; }
                    require(rejected, "Cancelled request entered OCR provider");
                    row(runner, rows, "ocr-cancelled-before-call").put("cancelled", true);
                }
                try (Owned<OcrRequest> request = own("ocr-unavailable-request", OcrRequest::new)) {
                    boolean unavailable = false;
                    try { engine.recognize(text, request.value, false); }
                    catch (OcrExtensionUnavailableException expected) { unavailable = true; }
                    require(unavailable, "Unbound OCR engine must report OcrExtensionUnavailableException");
                    row(runner, rows, "ocr-extension-unavailable").put("unavailable", true);
                }
            }
            row(runner, rows, "ocr-engine-closed").put("closeReturned", true);

            String mixed = "应弦 Hukori🙂 123\r\nhttps://example.invalid/owned";
            List<String> tokens = HukoriSegmenter.Companion.load(context).segment(mixed);
            String joined = String.join("", tokens);
            require(joined.equals(mixed.replace("\r\n", "\n")), "Dictionary segmentation lost text");
            require(tokens.contains("https://example.invalid/owned"), "URL token was fragmented");
            row(runner, rows, "segmentation-real-dictionary").put("text", joined)
                    .put("input", mixed).put("tokens", new JSONArray(tokens)).put("roundTrip", true);

            BitMatrix bits = new MultiFormatWriter().encode(QR, BarcodeFormat.QR_CODE, 256, 256);
            qr = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
            int[] pixels = new int[256 * 256];
            for (int y = 0; y < 256; y++) for (int x = 0; x < 256; x++) pixels[y * 256 + x] = bits.get(x, y) ? Color.BLACK : Color.WHITE;
            qr.setPixels(pixels, 0, 256, 0, 0, 256, 256);
            Result decoded = HukoriBarcodeScanner.INSTANCE.scan(qr, () -> Unit.INSTANCE);
            require(decoded != null && decoded.getText().equals(QR), "QR result differs");
            row(runner, rows, "barcode-real-decoder").put("text", decoded.getText()).put("format", decoded.getBarcodeFormat().name());
            blank = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888);
            blank.eraseColor(Color.WHITE);
            require(HukoriBarcodeScanner.INSTANCE.scan(blank, () -> Unit.INSTANCE) == null, "Blank image was treated as a code");
            row(runner, rows, "barcode-negative").put("notRecognized", true);
        } catch (Throwable error) {
            failure = error;
            try { report.put("error", Log.getStackTraceString(error)); } catch (Exception ignored) { /* Local report below. */ }
        } finally {
            failure = recycle("ocr-line-input", lineImage, failure);
            failure = recycle("ocr-input", text, failure);
            failure = recycle("barcode-input", qr, failure);
            failure = recycle("blank-input", blank, failure);
            try {
                if (failure != null) report.put("error", Log.getStackTraceString(failure));
                report.put("success", failure == null).put("retirementUnconfirmed", !RETIREMENT_ERRORS.isEmpty())
                        .put("retainedOwnerCount", UNRETIRED.size()).put("retirementErrors", new JSONArray(RETIREMENT_ERRORS))
                        .put("nativeHeapAfterBytes", Debug.getNativeHeapAllocatedSize());
                if (directory != null) {
                    try (FileOutputStream stream = new FileOutputStream(new File(directory, "result.json"))) {
                        stream.write((report.toString(2) + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                }
            } catch (Throwable reporting) { failure = combine(failure, reporting); }
            Bundle result = new Bundle();
            result.putString("stream", "HUKORI_SCREEN_TOOLS_WORKER success=" + (failure == null)
                    + " directory=" + (directory == null ? "unavailable" : directory.getAbsolutePath()) + "\n" + report);
            runner.finish(failure == null ? Activity.RESULT_OK : Activity.RESULT_CANCELED, result);
        }
    }

    private static JSONObject writeImage(File directory, String name, Bitmap bitmap) throws Exception {
        File image = new File(directory, name);
        try (FileOutputStream stream = new FileOutputStream(image)) {
            require(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream), "Synthetic PNG encoding failed");
        }
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (java.io.FileInputStream stream = new java.io.FileInputStream(image)) {
            byte[] buffer = new byte[8192];
            for (int size; (size = stream.read(buffer)) != -1; ) hash.update(buffer, 0, size);
        }
        StringBuilder digest = new StringBuilder();
        for (byte value : hash.digest()) digest.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return new JSONObject().put("file", name).put("width", bitmap.getWidth()).put("height", bitmap.getHeight())
                .put("sha256", digest.toString());
    }

    /** Try-with-resources preserves the inference error and suppresses independent close errors. */
    private static final class Owned<T extends AutoCloseable> implements AutoCloseable {
        final String name;
        final T value;
        Owned(String name, T value) { this.name = name; this.value = value; }
        @Override public void close() throws Exception {
            try { value.close(); }
            catch (Throwable error) {
                UNRETIRED.add(value);
                RETIREMENT_ERRORS.add(name + ": close did not return: " + error.getClass().getName());
                rethrow(error);
            }
        }
    }

    private static <T extends AutoCloseable> Owned<T> own(String name, Callable<T> factory) throws Exception {
        T value = null;
        try {
            value = factory.call();
            return new Owned<>(name, value);
        } catch (Throwable error) {
            if (value != null) UNRETIRED.add(value);
            RETIREMENT_ERRORS.add(name + ": construction did not expose a cleanup handle: " + error.getClass().getName());
            rethrow(error);
            throw new AssertionError("unreachable");
        }
    }

    private static Throwable recycle(String name, Bitmap bitmap, Throwable failure) {
        if (bitmap == null) return failure;
        try { bitmap.recycle(); }
        catch (Throwable cleanup) {
            UNRETIRED.add(bitmap);
            RETIREMENT_ERRORS.add(name + ": recycle did not return: " + cleanup.getClass().getName());
            return combine(failure, cleanup);
        }
        return failure;
    }

    private static Throwable combine(Throwable failure, Throwable cleanup) {
        if (failure == null) return cleanup;
        if (failure != cleanup) failure.addSuppressed(cleanup);
        return failure;
    }

    private static void rethrow(Throwable error) throws Exception {
        if (error instanceof Exception) throw (Exception) error;
        if (error instanceof Error) throw (Error) error;
        throw new IllegalStateException(error);
    }

    private static JSONObject row(Instrumentation runner, JSONArray rows, String name) throws Exception {
        JSONObject row = new JSONObject().put("case", name);
        rows.put(row);
        Bundle progress = new Bundle();
        progress.putString("stream", "HUKORI_SCREEN_TOOLS_CASE " + name + "\n");
        runner.sendStatus(0, progress);
        return row;
    }

    private static String normalized(String value) { return value.replaceAll("\\s+", ""); }
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
