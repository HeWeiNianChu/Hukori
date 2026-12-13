package com.hewei.hukori.ipc

import android.os.BadParcelableException
import android.os.Build
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.SharedMemory
import android.annotation.TargetApi
import java.io.Closeable

/** One owned descriptor. The API 27+ wire representation remains SharedMemory's single raw FD. */
class HukoriScreenshotThumbnail private constructor(val owner: Parcelable) : Parcelable, Closeable {
    override fun describeContents() = Parcelable.CONTENTS_FILE_DESCRIPTOR

    override fun writeToParcel(dest: Parcel, flags: Int) {
        if (owner is ParcelFileDescriptor) dest.writeFileDescriptor(owner.fileDescriptor)
        else owner.writeToParcel(dest, 0)
    }

    override fun close() = (owner as Closeable).close()

    companion object {
        fun <T> take(owner: T): HukoriScreenshotThumbnail where T : Parcelable, T : Closeable =
            HukoriScreenshotThumbnail(owner)

        @JvmField val CREATOR = object : Parcelable.Creator<HukoriScreenshotThumbnail> {
            override fun createFromParcel(source: Parcel): HukoriScreenshotThumbnail =
                if (Build.VERSION.SDK_INT >= 27) Api27.read(source)
                else take(source.readFileDescriptor() ?: throw BadParcelableException("Missing screenshot thumbnail descriptor"))
            override fun newArray(size: Int) = arrayOfNulls<HukoriScreenshotThumbnail>(size)
        }
    }

    @TargetApi(27)
    private object Api27 {
        fun read(source: Parcel) = take(SharedMemory.CREATOR.createFromParcel(source))
    }
}
