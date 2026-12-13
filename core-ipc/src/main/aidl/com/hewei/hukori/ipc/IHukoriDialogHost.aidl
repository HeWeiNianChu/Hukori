package com.hewei.hukori.ipc;
import android.os.ParcelFileDescriptor;
import com.hewei.hukori.ipc.IHukoriDialogResult;
import com.hewei.hukori.ipc.IHukoriPickerSession;
interface IHukoriDialogHost {
    String getState();
    oneway void show(String requestId, in ParcelFileDescriptor payload, IHukoriDialogResult callback);
    oneway void dismiss(String requestId);
    oneway void pick(String requestId, String request, IHukoriPickerSession session);
    oneway void dismissPick(String requestId);
}
