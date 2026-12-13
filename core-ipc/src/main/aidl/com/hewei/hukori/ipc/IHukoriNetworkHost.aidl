package com.hewei.hukori.ipc;
import android.os.ParcelFileDescriptor;
import com.hewei.hukori.ipc.IHukoriNetworkCallback;
interface IHukoriNetworkHost {
    int getVersion();
    void invoke(String requestId, String operation, String payload, in ParcelFileDescriptor file, IHukoriNetworkCallback callback);
    oneway void cancel(String requestId);
}
