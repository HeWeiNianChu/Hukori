package com.hewei.hukori.ipc;
import android.os.ParcelFileDescriptor;
interface IHukoriPickerSession {
    ParcelFileDescriptor capture(String requestId);
    oneway void complete(String requestId, String result);
}
