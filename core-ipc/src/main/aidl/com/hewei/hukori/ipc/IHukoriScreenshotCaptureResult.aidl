package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.HukoriScreenshotThumbnail;
oneway interface IHukoriScreenshotCaptureResult {
    void complete(String requestId, String payload, in @nullable HukoriScreenshotThumbnail thumbnail, int width, int height);
    void retired(String requestId);
}
