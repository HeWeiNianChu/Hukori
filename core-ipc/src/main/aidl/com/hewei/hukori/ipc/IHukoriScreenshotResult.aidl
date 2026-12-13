package com.hewei.hukori.ipc;
oneway interface IHukoriScreenshotResult {
    void complete(String requestId, String payload);
    // Physical exit is separate from a logical cancellation or timeout.
    void retired(String requestId);
}
