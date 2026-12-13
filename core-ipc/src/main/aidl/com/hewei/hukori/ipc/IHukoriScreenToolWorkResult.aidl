package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.HukoriScreenToolFrame;
import com.hewei.hukori.ipc.HukoriScreenToolBuffer;
oneway interface IHukoriScreenToolWorkResult {
    void complete(String requestId, String payload, in @nullable HukoriScreenToolFrame frame, in @nullable HukoriScreenToolBuffer buffer);
    void retired(String requestId);
}
