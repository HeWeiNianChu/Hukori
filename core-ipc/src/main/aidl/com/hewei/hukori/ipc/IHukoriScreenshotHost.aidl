package com.hewei.hukori.ipc;
import android.os.ParcelFileDescriptor;
import android.os.Bundle;
import com.hewei.hukori.ipc.IHukoriScreenshotResult;
import com.hewei.hukori.ipc.IHukoriScreenshotCaptureResult;
interface IHukoriScreenshotHost {
    String getState();
    oneway void capture(String requestId, String payload, IBinder displayToken, IHukoriScreenshotResult callback);
    oneway void cancel(String requestId);
    ParcelFileDescriptor open(String requestId);
    oneway void release(String requestId);
    oneway void captureHeadless(String requestId, String payload, IBinder displayToken, IHukoriScreenshotCaptureResult callback);
    oneway void captureConfigured(String requestId, String payload, in Bundle target, IHukoriScreenshotCaptureResult callback);
}
