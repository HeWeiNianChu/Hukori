package com.hewei.hukori.ipc;
import com.hewei.hukori.ipc.IHukoriStoreListener;
import com.hewei.hukori.ipc.IHukoriClipboardListener;
import android.os.ParcelFileDescriptor;
interface IHukoriStore {
    byte[] request(in byte[] request);
    void registerListener(IHukoriStoreListener listener);
    void unregisterListener(IHukoriStoreListener listener);
    int getTransportVersion();
    ParcelFileDescriptor openRule(in byte[] request);
    // Transport 3, append-only. User is derived from the authenticated caller.
    ParcelFileDescriptor openGesture(String id);
    byte[] commitGesture(in ParcelFileDescriptor mutation);
    // Transport 4, append-only. Every operation authenticates the caller's Android user.
    void registerClipboardListener(IHukoriClipboardListener listener);
    void unregisterClipboardListener(IHukoriClipboardListener listener);
    ParcelFileDescriptor openClipboard(String id, String kind);
}
