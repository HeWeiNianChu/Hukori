package com.hewei.hukori.hook

import android.os.IBinder
import android.os.Parcel
import android.os.Build
import com.hewei.hukori.ipc.IHukoriScreenshotCaptureResult
import com.hewei.hukori.ipc.HukoriScreenshotThumbnail
import com.hewei.hukori.ipc.HukoriSurfaceCommit
import com.hewei.hukori.ipc.HukoriSurfaceHandles
import com.hewei.hukori.ipc.HukoriWindowCapture
import com.hewei.hukori.model.ScreenshotFeature
import com.hewei.hukori.model.ScreenshotProtection
import com.hewei.hukori.screenshot.LegacyScreenshotCapture
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Real framework Java declarations, with no WMS instance, native capture or device operation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28,35],manifest=Config.NONE)
class HukoriScreenshotAospContractsTest {
    @Test fun prepareAgainstActualFrameworkClasses() {
        assertTrue(HukoriSurfaceCommit.available)
        HukoriSurfaceHandles.requireCopyContract()
        assertTrue(HukoriWindowCapture.dialogSurfaceAvailable)
        if(Build.VERSION.SDK_INT==28) {
            assertFalse(HukoriWindowCapture.directSurfaceAvailable)
            val caps=LegacyScreenshotCapture.prepare(javaClass.classLoader!!).capabilities
            assertTrue(ScreenshotFeature.SECURE_CAPTURE in caps.features)
            assertFalse(ScreenshotFeature.EXCLUDE_LAYERS in caps.features)
            assertTrue(ScreenshotProtection.REDACT in caps.unsupportedSecurePolicies)
            val service=Class.forName("com.android.server.display.DisplayManagerService")
            assertEquals("android.util.SparseArray",service.getDeclaredField("mLogicalDisplays").type.name)
            assertNotNull(service.getDeclaredField("mSyncRoot"))
            assertEquals("com.android.server.display.DisplayDevice",Class.forName("com.android.server.display.LogicalDisplay")
                .getDeclaredMethod("getPrimaryDisplayDeviceLocked").returnType.name)
        } else assertTrue(HukoriWindowCapture.directSurfaceAvailable)
    }

    @Test @Config(sdk=[26,35]) fun finishWithoutPreviewTraversesTheGeneratedBinderStub() {
        val results = mutableListOf<String>()
        val callback = object : IHukoriScreenshotCaptureResult.Stub() {
            override fun complete(id: String, payload: String, thumbnail: HukoriScreenshotThumbnail?, width: Int, height: Int) {
                assertNull(thumbnail)
                assertEquals(0, width)
                assertEquals(0, height)
                results += "$id/$payload"
            }
            override fun retired(id: String) { results += "retired/$id" }
        }
        for (code in 1..2) {
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken("com.hewei.hukori.ipc.IHukoriScreenshotCaptureResult")
                data.writeString("request")
                if (code == 1) {
                    data.writeString("saved")
                    data.writeInt(0) // nullable descriptor absent on the wire
                    data.writeInt(0)
                    data.writeInt(0)
                }
                data.setDataPosition(0)
                assertTrue(callback.onTransact(code, data, null, IBinder.FLAG_ONEWAY))
            } finally { data.recycle() }
        }
        assertEquals(listOf("request/saved", "retired/request"), results)
    }
}
