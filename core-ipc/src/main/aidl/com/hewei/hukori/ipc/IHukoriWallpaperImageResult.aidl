package com.hewei.hukori.ipc;
import android.os.ParcelFileDescriptor;
interface IHukoriWallpaperImageResult {
    oneway void complete(in ParcelFileDescriptor image, String error);
}
