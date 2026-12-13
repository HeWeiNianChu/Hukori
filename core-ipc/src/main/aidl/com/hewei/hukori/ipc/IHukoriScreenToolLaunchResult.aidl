package com.hewei.hukori.ipc;
oneway interface IHukoriScreenToolLaunchResult {
    // ACCEPTED means the application-owned relay returned from startActivity.
    // It is not a claim that the receiving application completed its business operation.
    void complete(String requestId, String status, String message);
    void retired(String requestId);
    // Only an explicitly selected image copied into this application's session storage.
    void selected(String requestId, String imageJson);
}
