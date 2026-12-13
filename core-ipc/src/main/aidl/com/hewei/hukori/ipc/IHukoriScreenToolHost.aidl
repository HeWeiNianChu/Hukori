package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.IHukoriScreenToolPlatform;
import com.hewei.hukori.ipc.IHukoriScreenToolSessionResult;
interface IHukoriScreenToolHost {
    int getVersion();
    oneway void start(String payload, IHukoriScreenToolPlatform platform, IHukoriScreenToolSessionResult callback);
    oneway void cancel(String sessionId, IHukoriScreenToolSessionResult owner);
}
