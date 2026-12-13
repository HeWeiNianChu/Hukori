package com.hewei.hukori.ipc

import android.annotation.SuppressLint
import android.os.Parcel
import android.os.Parcelable
import android.view.SurfaceControl
import java.lang.reflect.Modifier

/** Copies local references only. The O/P single-argument constructor transfers the WMS owner. */
@SuppressLint("BlockedPrivateApi", "SoonBlockedPrivateApi")
object HukoriSurfaceHandles {
    private class Contract {
        val type = Class.forName("android.view.SurfaceControl")
        val release = type.getMethod("release").also {
            check(it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers))
        }
        val valid = runCatching { type.getMethod("isValid") }.getOrNull()?.also {
            check(it.returnType == Boolean::class.javaPrimitiveType && !Modifier.isStatic(it.modifiers))
        }
        val nativeObject = if (valid == null) type.getDeclaredField("mNativeObject").apply { isAccessible = true }
            .also { check(it.type == Long::class.javaPrimitiveType && !Modifier.isStatic(it.modifiers)) } else null
        val copy = runCatching { type.getConstructor(type, String::class.java) }.getOrNull()
        val creator = runCatching {
            check(Parcelable::class.java.isAssignableFrom(type)) { "SurfaceControl 未提供 Parcelable 传输契约" }
            type.getField("CREATOR").get(null) as Parcelable.Creator<*>
        }
        fun valid(value: Any) = if (valid != null) valid.invoke(value) == true else nativeObject!!.getLong(value) != 0L
    }
    private val contract by lazy { Contract() }
    fun requireCopyContract() { contract.creator.getOrThrow() }
    fun isValid(value: SurfaceControl) = contract.valid(value)
    fun parcelable(value: SurfaceControl): Parcelable {
        requireCopyContract()
        return value as Parcelable
    }
    fun copy(value: SurfaceControl): SurfaceControl {
        val access = contract
        val creator = access.creator.getOrThrow()
        check(access.valid(value)) { "窗口图层已经失效" }
        // Keep the existing direct native copy where its non-transferring constructor exists.
        access.copy?.let { return it.newInstance(value, "HukoriScreenshot") as SurfaceControl }
        val parcel = Parcel.obtain()
        try {
            // flags=0: keep the source owner. P native readFromParcel creates an unowned reference.
            (value as Parcelable).writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            return creator.createFromParcel(parcel) as SurfaceControl
        } finally { parcel.recycle() }
    }
    fun release(value: SurfaceControl) { contract.release.invoke(value) }
}
