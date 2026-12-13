package com.hewei.hukori.ipc;
import android.os.ParcelFileDescriptor;
oneway interface IHukoriNetworkCallback {
    void event(String requestId, String kind, String payload, in ParcelFileDescriptor file);
}
