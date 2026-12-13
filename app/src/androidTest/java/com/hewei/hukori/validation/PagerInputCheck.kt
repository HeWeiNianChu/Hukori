package com.hewei.hukori.validation

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.MainPagerGesture
import com.hewei.hukori.ui.design.*
import top.yukonga.miuix.kmp.basic.Text

/** Observe only state currently owned by a composed page. Disposed state must be restored by the pager. */
internal object PagerInputCheck {
    fun run(
        host: () -> Activity,
        present: (String, @Composable () -> Unit) -> Unit,
        ui: (() -> Unit) -> Unit,
        await: (String, () -> Boolean) -> Unit,
        bounds: () -> Rect,
        settleWindows: () -> Unit,
        record: (String) -> Unit,
    ) {
        for (mode in listOf(MainPagerGesture.NATIVE, MainPagerGesture.CROSS_AXIS)) {
            val scene = "pager-input-${mode.name.lowercase()}"
            var pager: HukoriMainPagerState? = null
            var field: TextFieldState? = null
            var scroll: ScrollState? = null
            present(scene) {
                val nav = rememberHukoriMainPagerState(4)
                DisposableEffect(nav) { pager = nav; onDispose { if (pager === nav) pager = null } }
                val appearance = LocalAppearance.current.copy(pagerGesture = mode)
                CompositionLocalProvider(LocalAppearance provides appearance) {
                    HukoriRetainedTabs(nav, -1, Unit, Modifier.fillMaxSize(), tagPrefix = "inputcheck") { index ->
                        if (index != 0) Text("页面 $index") else {
                            val query = rememberTextFieldState()
                            val list = rememberScrollState()
                            DisposableEffect(list, query) {
                                field = query
                                scroll = list
                                onDispose { if (field === query) { field = null; scroll = null } }
                            }
                            Column(Modifier.fillMaxSize()) {
                                HukoriTextField(query, label = "查找")
                                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(list)) {
                                    repeat(80) { Text("条目 $it", Modifier.height(46.dp)) }
                                }
                            }
                        }
                    }
                }
            }
            await("$scene first page layout") { pager?.presentedPage == 0 && (scroll?.maxValue ?: 0) in 1 until Int.MAX_VALUE }
            ui { checkNotNull(field).edit { replace(0, length, "应弦 state"); selection = TextRange(1, 4) } }
            var viewport = Rect.Zero
            ui { viewport = bounds() }
            swipe(host, ui, viewport, horizontal = false)
            await("$scene child consumed vertical drag") {
                pager?.presentedPage == 0 && scroll?.let { it.value > 0 && !it.isScrollInProgress } == true
            }
            var savedScroll = 0
            ui { savedScroll = checkNotNull(scroll).value }
            swipe(host, ui, viewport, horizontal = true)
            await("$scene horizontal drag selected next page") { pager?.presentedPage == 1 }
            ui { checkNotNull(pager).selectPage(3, animate = false) }
            await("$scene first page left composition") { pager?.presentedPage == 3 && field == null && scroll == null }
            record("$scene-before-rotation")
            fun rotate(orientation: Int, configuration: Int) {
                lateinit var previous: Activity
                ui { previous = host(); previous.requestedOrientation = orientation }
                await("$scene recreated in requested orientation") {
                    val current = host()
                    current !== previous && current.resources.configuration.orientation == configuration && pager?.presentedPage == 3
                }
                // Activity recreation precedes the system compositor's rotation animation.
                settleWindows()
            }
            rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE)
            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT)
            ui { checkNotNull(pager).selectPage(0, animate = false) }
            await("$scene restored offscreen query, selection and scroll $savedScroll") {
                pager?.presentedPage == 0 && field?.text?.toString() == "应弦 state" &&
                    field?.selection == TextRange(1, 4) && scroll?.value == savedScroll
            }
            record("$scene-restored")
        }
    }

    /** Coordinates are in this Activity window. Deliver the drag to its own decor view. */
    private fun swipe(host: () -> Activity, ui: (() -> Unit) -> Unit, viewport: Rect, horizontal: Boolean) {
        val down = SystemClock.uptimeMillis()
        val startX = viewport.left + viewport.width * if (horizontal) .81f else .5f
        val startY = viewport.top + viewport.height * .72f
        for (step in 0..13) {
            if (step > 0) SystemClock.sleep(16)
            val action = when (step) { 0 -> MotionEvent.ACTION_DOWN; 13 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            val fraction = minOf(12, step) / 12f
            val x = startX - if (horizontal) viewport.width * .62f * fraction else 0f
            val y = startY - if (horizontal) 0f else viewport.height * .40f * fraction
            ui {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                try { check(host().window.decorView.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
        }
    }
}
