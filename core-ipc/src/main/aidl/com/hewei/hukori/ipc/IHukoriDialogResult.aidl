package com.hewei.hukori.ipc;
import android.os.ParcelFileDescriptor;
interface IHukoriDialogResult {
    oneway void complete(String requestId, in ParcelFileDescriptor payload);
}
