package com.hewei.hukori.ipc;
oneway interface IHukoriInputResult {
    void complete(String requestId, String payload);
    void retired(String requestId);
    // The editor operation has returned and the final result is known: one terminal receipt.
    void finished(String requestId, String payload);
}
