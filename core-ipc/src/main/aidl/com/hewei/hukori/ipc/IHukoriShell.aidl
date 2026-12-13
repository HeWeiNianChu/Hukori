package com.hewei.hukori.ipc;
interface IHukoriShell {
    String start(String command, String suCommand, boolean singleShot, long timeoutMs);
    String poll(String requestId);
    void cancel(String requestId);
}
