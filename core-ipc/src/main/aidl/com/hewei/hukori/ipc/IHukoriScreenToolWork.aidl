package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.IHukoriScreenToolWorkResult;
import com.hewei.hukori.ipc.HukoriScreenToolFrame;
import com.hewei.hukori.ipc.HukoriScreenToolBuffer;
import com.hewei.hukori.ipc.IHukoriScreenToolLaunchResult;
import android.app.PendingIntent;
import com.hewei.hukori.ipc.IHukoriScreenToolDrag;
interface IHukoriScreenToolWork {
    oneway void execute(String requestId, String operation, String payload, in @nullable HukoriScreenToolFrame frame, in @nullable HukoriScreenToolBuffer scene, IHukoriScreenToolWorkResult callback);
    oneway void cancel(String requestId);
    oneway void close();
    PendingIntent prepareLaunch(String requestId, String payload, IHukoriScreenToolLaunchResult callback);
    oneway void cancelLaunch(String requestId);
    IHukoriScreenToolDrag openDrag(String requestId);
}
