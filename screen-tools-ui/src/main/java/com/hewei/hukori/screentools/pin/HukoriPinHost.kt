package com.hewei.hukori.screentools.pin

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Drawable
import android.view.View
import com.hewei.hukori.screentools.inspire.HukoriPicturePin
import com.hewei.hukori.screentools.inspire.ManagedBitmap
import com.hewei.hukori.screentools.ui.HukoriToolOverlays
import com.hewei.hukori.screentools.ui.HukoriToolWindows
import com.hewei.hukori.screentools.workerclient.HukoriToolGateway
import kotlinx.coroutines.CoroutineScope
import org.json.JSONObject

/** Pin windows and jobs remain in this session after its initial action returns SHOWN. */
interface HukoriPinHost {
    val context: Context
    val scope: CoroutineScope
    val worker: HukoriToolGateway
    val windows: HukoriToolWindows
    val overlays: HukoriToolOverlays
    val preferences: JSONObject
    val glassBlurEnabled: Boolean get() = true
    fun error(message: String)
    fun pinClosed(pin: HukoriPicturePin)
    fun openPool(side: String? = null)
    fun poolClosed(pool: HukoriPinPool)
    fun settings(section: String)
    fun notice(message: String)
    fun observeTools(topic: String, changed: () -> Unit): AutoCloseable
    /** The callee acquires any image it needs before returning. */
    fun tokenize(text: String?, image: ManagedBitmap?)
    suspend fun pin(pin: JSONObject, onScreen: Boolean): JSONObject
    suspend fun sharePin(pin: JSONObject, target: ComponentName? = null): Boolean
    suspend fun shareTargets(pin: JSONObject): HukoriPinShareTargets
    suspend fun pastePin(pin: JSONObject, packageName: String): Boolean
    suspend fun canNotify(): Boolean
    /** Hide only this session's primary panel while retaining the drag source window. */
    fun panelDragging(dragging: Boolean)
    suspend fun notifyImage(image: ManagedBitmap): Boolean
    suspend fun dragClip(text: String?, image: ManagedBitmap?): ClipData
    /** Accepted drags retain their window/surface until the real end event, including close/cancel. */
    suspend fun startDrag(source: View, clip: ClipData, ended: (Boolean) -> Unit): Boolean
    /** Cancel only this session's drag token; completion still follows the actual drag event. */
    fun cancelDrag()
}

data class HukoriPinShareTarget(val component: ComponentName, val label: CharSequence, val icon: Drawable?)
data class HukoriPinShareTargets(val packageName: String, val icon: Drawable?, val targets: List<HukoriPinShareTarget>)
