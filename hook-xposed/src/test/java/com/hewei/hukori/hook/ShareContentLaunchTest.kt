package com.hewei.hukori.hook

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.RunToken
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/** Calls the real action. The owned provider supplies a captured pending intent, not a BAL verdict. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34, 35, 36], manifest = Config.NONE)
class ShareContentLaunchTest {
    private class Provider(val pending: PendingIntent) : ContentProvider() {
        var prepares = 0
        var request: Bundle? = null
        override fun onCreate() = true
        override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
            check(method == "prepare"); prepares++; request = Bundle(requireNotNull(extras))
            return Bundle().apply { putParcelable("intent", pending) }
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = error("unexpected query")
        override fun getType(uri: Uri): String? = error("unexpected type")
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("unexpected insert")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("unexpected delete")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = error("unexpected update")
    }

    @Test fun oneShareSubmissionCarriesSystemSenderEligibilityWithoutAnotherLaunch() {
        val context = RuntimeEnvironment.getApplication()
        val chooser = Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain"), "owned chooser")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(context, 1, chooser, PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
        val provider = Provider(pending)
        val endpoint = Uri.parse("content://hukori.share-launch-owned")
        ShadowContentResolver.registerProviderInternal(requireNotNull(endpoint.authority), provider)
        try {
            val action = ShareContentControl(context, { error("unexpected cleanup") }, endpoint)
            val result = action.execute(SystemControlPlan("system.content.share", "owned",
                mapOf("text" to "owned", "title" to "owned chooser", "mimeType" to "text/plain")), RunToken()) as Map<*, *>
            assertEquals(mapOf("status" to "SUBMITTED", "attachmentCount" to 0), result)
            assertEquals(1, provider.prepares)
            assertEquals("owned", provider.request!!.getString("text"))
            assertEquals(emptyList<String>(), provider.request!!.getStringArrayList("uris"))
            val launch = requireNotNull(shadowOf(context).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_CHOOSER, launch.intent.action)
            if (Build.VERSION.SDK_INT >= 34) {
                val options = requireNotNull(launch.options)
                val key = "android.pendingIntent.backgroundActivityAllowed"
                assertTrue(options.containsKey(key))
                // Android 14 stores this option as Boolean; Android 15+ stores the mode Int.
                if (Build.VERSION.SDK_INT == 34) assertTrue(options.getBoolean(key))
                else assertEquals(if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                    else ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED, options.getInt(key))
            }
            assertNull(shadowOf(context).nextStartedActivityForResult)
            assertTrue(shadowOf(pending).isCanceled)
        } finally { pending.cancel() }
    }
}
