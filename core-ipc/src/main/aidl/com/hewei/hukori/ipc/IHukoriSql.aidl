package com.hewei.hukori.ipc;
import android.os.ParcelFileDescriptor;
interface IHukoriSql {
    ParcelFileDescriptor connect(IBinder owner, boolean root, String suCommand);
}
