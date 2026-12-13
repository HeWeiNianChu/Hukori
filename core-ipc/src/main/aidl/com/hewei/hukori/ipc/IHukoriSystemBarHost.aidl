package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.IHukoriSystemBarObserver;
interface IHukoriSystemBarHost {
    // All calls run outside WMS locks. Configure replies after the UI thread submits the change.
    String prepare(int userId, int displayId, IHukoriSystemBarObserver observer);
    String read(int userId, int displayId);
    String configure(String control);
    void release(int userId, int displayId, long session);
    // Preparation may time out before its session reply. Observer identity still owns that work.
    void abandon(int userId, int displayId, IHukoriSystemBarObserver observer);
}
