package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.HukoriScreenToolFrame;
oneway interface IHukoriScreenToolFrameResult {
    void complete(String requestId, String status, in @nullable HukoriScreenToolFrame image);
    void retired(String requestId);
}
