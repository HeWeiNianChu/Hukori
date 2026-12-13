package com.hewei.hukori.ipc;
import android.os.Bundle;
import android.content.ClipData;
/** App-UID window-session calls for a system-owned source window. */
interface IHukoriScreenToolDrag {
    Bundle prepare(IBinder window, int flags, int width, int height);
    boolean start(in Bundle geometry, in ClipData clip);
    void cancel();
    /** Sent only for ACTION_DRAG_ENDED, or when start was never submitted. */
    void ended();
}
