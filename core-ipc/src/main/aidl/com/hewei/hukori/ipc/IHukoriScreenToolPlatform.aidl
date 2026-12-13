package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.HukoriScreenToolFrame;
import com.hewei.hukori.ipc.HukoriScreenToolBuffer;
import com.hewei.hukori.ipc.IHukoriScreenToolFrameResult;
import com.hewei.hukori.ipc.IHukoriScreenToolSignal;
interface IHukoriScreenToolPlatform {
    oneway void capture(String requestId, int width, int height, in @nullable HukoriScreenToolFrame target, IHukoriScreenToolFrameResult callback);
    int nodes(in HukoriScreenToolBuffer target);
    String focusedApplication();
    String input(String payload);
    void watch(String packageName, IHukoriScreenToolSignal callback);
    void unwatch(IHukoriScreenToolSignal callback);
    oneway void cancelCapture(String requestId);
    void windowsRestored();
}
