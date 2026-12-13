package com.hewei.hukori.ipc;
oneway interface IHukoriScreenToolSessionResult {
    void event(String sessionId, String phase, String payload);
}
