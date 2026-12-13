package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.IHukoriScreenToolWork;
import com.hewei.hukori.ipc.IHukoriScreenToolEvents;
interface IHukoriScreenToolWorker {
    int getVersion();
    IHukoriScreenToolWork open(String sessionId, int userId, int displayId, IBinder owner, IHukoriScreenToolEvents events);
    boolean closeSession(String sessionId, IBinder owner);
}
