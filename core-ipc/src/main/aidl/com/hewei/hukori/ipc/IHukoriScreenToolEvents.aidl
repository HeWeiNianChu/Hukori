package com.hewei.hukori.ipc;
oneway interface IHukoriScreenToolEvents {
    void changed(String sessionId, long revision, String category);
    void state(String sessionId, String phase, String message);
}
