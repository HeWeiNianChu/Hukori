package com.hewei.hukori.screentools.inspire.imageeditor

import android.content.Context
import android.view.View
import com.hewei.hukori.screentools.inspire.ManagedBitmap
import com.hewei.hukori.screentools.inspire.imageeditor.model.HukoriEditorScene
import com.hewei.hukori.screentools.ui.HukoriToolOverlays
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject

/** Window identity and external effects stay with the session, never an Activity singleton. */
interface HukoriEditorHost {
    val context: Context
    val scope: CoroutineScope
    val overlays: HukoriToolOverlays
    val glassBlurEnabled: Boolean get() = true
    fun error(message: String)
    fun dismissEditor()
    fun confirmFreeze(confirmed: () -> Unit)
    /** Hide this session's surfaces, capture once, and return pixels matching [canvas]'s bounds. */
    suspend fun freeze(canvas: View): ManagedBitmap
    suspend fun preferences(): JSONObject
    fun savePreferences(values: Map<String, Any>)
    /** Source is borrowed for this call. Encoding and persistence execute in the app worker. */
    suspend fun export(operation: String, image: ManagedBitmap, scene: HukoriEditorScene, deleteAfterMinutes: Int): JSONObject
    suspend fun share(image: JSONObject, forceChooser: Boolean): Boolean
    /** On-screen pinning transfers the visible window owner before the editor can finish. */
    suspend fun pin(image: JSONObject, onScreen: Boolean): JSONObject
    fun finished(result: JSONObject)
}
