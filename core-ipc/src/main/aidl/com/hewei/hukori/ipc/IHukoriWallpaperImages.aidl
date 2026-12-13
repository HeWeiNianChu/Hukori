package com.hewei.hukori.ipc;
import android.os.ParcelFileDescriptor;
import com.hewei.hukori.ipc.IHukoriWallpaperImageResult;
interface IHukoriWallpaperImages {
    void prepare(String id, String source, in ParcelFileDescriptor input, int width, int height, IHukoriWallpaperImageResult callback);
    void cancel(String id);
}
