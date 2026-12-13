package com.hewei.hukori.screentools.inspire

import android.content.Context
import android.graphics.drawable.Drawable
import com.hewei.hukori.screentools.search.config.SearchEngine
import com.hewei.hukori.screentools.ui.HukoriToolOverlays
import com.hewei.hukori.screentools.ui.HukoriToolWindows
import com.hewei.hukori.screentools.workerclient.HukoriToolGateway
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject

/** All window, external launch and pin owners are explicit and share one authenticated session. */
interface HukoriCopyHost {
    val context: Context
    val scope: CoroutineScope
    val overlays: HukoriToolOverlays
    val windows: HukoriToolWindows
    val worker: HukoriToolGateway
    val data: HukoriCopyData
    val preferences: JSONObject
    val glassBlurEnabled: Boolean get() = true
    fun error(message: String)
    fun finished(result: JSONObject)
    fun reselect()
    /** The callee acquires its own image lease before returning. */
    fun editImage(image: ManagedBitmap)
    fun settings(section: String)
    suspend fun launch(kind: String, text: String = "", image: JSONObject? = null,
                       forceChooser: Boolean = false, engine: SearchEngine? = null): Boolean
    suspend fun previewLink(url: String): Drawable?
    suspend fun pin(pin: JSONObject, onScreen: Boolean): JSONObject
}
