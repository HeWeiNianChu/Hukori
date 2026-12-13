package com.hewei.hukori.ipc;
oneway interface IHukoriSpeechResult {
    void finished(String requestId, String error);
}
