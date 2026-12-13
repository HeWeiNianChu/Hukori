package com.hewei.hukori.hook

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.SystemBarScenes
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Host Android View implementation; no device/SystemUI service, window control or emulator. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SystemBarViewsTest {
    class Header(context: Context) : FrameLayout(context) {
        @JvmField val icons = View(context)
        @JvmField val tiles = View(context)
        init {
            addView(icons, LayoutParams(200, 24))
            addView(tiles, LayoutParams(200, 80).apply { topMargin = 24 })
            minimumHeight = 104
            setPadding(0, 24, 0, 0)
        }
    }
    private val access = object : SystemBarViewAccess {
        override val qsClass: Class<*>? = null
        override val qsPanel = null
        override val qsScroll = null
        override val quickClass = Header::class.java
        override val legacyQuickTiles = Header::class.java.getField("tiles")
        override val quickRows = listOf(Header::class.java.getField("icons"))
        override fun id(context: Context, name: String): Int = if (name == "keyguard_header") 101 else 0
    }
    private fun fixture(test: (FrameLayout, Header, View, SystemBarUiViews) -> Unit) {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        val root = FrameLayout(activity.get())
        val header = Header(activity.get())
        val keyguard = View(activity.get()).apply { id = 101 }
        root.addView(header, FrameLayout.LayoutParams(200, 104))
        root.addView(keyguard, FrameLayout.LayoutParams(200, 24))
        activity.get().setContentView(root)
        fun layout() {
            root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 400, 600)
        }
        layout()
        val views = SystemBarUiViews(access, root.display.displayId)
        try {
            assertTrue(root.isAttachedToWindow)
            views.updateRoots(listOf(root), root)
            test(root, header, keyguard, views)
        } finally { views.close(); activity.pause().stop().destroy() }
    }
    private fun hidden(display: Int) = SystemBarUiControl(0, display, 1, status = SystemBarMode.HIDE,
        statusSpec = SystemBarSpec(hideOnLockscreen = true, hideWithNotifications = true))

    @Test fun hideRemovesRowsAndReservationWhileKeepingTilesAndRestoresOnExit() = fixture { _, header, keyguard, views ->
        views.configure(hidden(views.display), SystemBarScenes(lockscreen = true, notifications = true))
        assertEquals(View.GONE, keyguard.visibility)
        assertEquals(0, keyguard.layoutParams.height)
        assertEquals(View.GONE, header.icons.visibility)
        assertEquals(View.VISIBLE, header.tiles.visibility)
        assertEquals(80, header.layoutParams.height)
        assertEquals(0, (header.tiles.layoutParams as ViewGroup.MarginLayoutParams).topMargin)
        views.configure(null, SystemBarScenes())
        assertEquals(View.VISIBLE, keyguard.visibility)
        assertEquals(24, keyguard.layoutParams.height)
        assertEquals(104, header.layoutParams.height)
        assertEquals(24, header.paddingTop)
        assertEquals(24, (header.tiles.layoutParams as ViewGroup.MarginLayoutParams).topMargin)
    }
    @Test fun unselectedExceptionAndTransientRestoreLatestFrameworkGeometry() = fixture { _, header, keyguard, views ->
        val control = hidden(views.display)
        views.configure(control, SystemBarScenes(notifications = true))
        views.restoreForFramework()
        keyguard.layoutParams = FrameLayout.LayoutParams(200, 32)
        header.layoutParams = FrameLayout.LayoutParams(200, 112)
        views.configure(control, SystemBarScenes(notifications = true))
        assertEquals(0, keyguard.layoutParams.height)
        views.configure(control.copy(transientStatus = true), SystemBarScenes(notifications = true))
        assertEquals(32, keyguard.layoutParams.height)
        assertEquals(112, header.layoutParams.height)
        views.configure(control.copy(statusSpec = SystemBarSpec()), SystemBarScenes(lockscreen = true))
        assertEquals(View.VISIBLE, keyguard.visibility)
    }
    @Test fun authoredZeroAndReplacementLayoutSurviveRepeatedOverrides() = fixture { _, _, keyguard, views ->
        views.configure(hidden(views.display), SystemBarScenes(lockscreen = true))
        val entry = requireNotNull(views.entry(keyguard))
        val replacement = FrameLayout.LayoutParams(200, 36)
        val layoutArgs = arrayOf<Any?>(replacement)
        views.authored(entry, "viewLayout", layoutArgs)
        views.frameworkSetter { keyguard.layoutParams = layoutArgs[0] as ViewGroup.LayoutParams }
        assertEquals(0, keyguard.layoutParams.height)
        val visibilityArgs = arrayOf<Any?>(View.INVISIBLE)
        views.authored(entry, "viewVisibility", visibilityArgs)
        keyguard.visibility = visibilityArgs[0] as Int
        val minimumArgs = arrayOf<Any?>(0)
        views.authored(entry, "viewMinimum", minimumArgs)
        views.apply()
        views.configure(null, SystemBarScenes())
        assertEquals(36, keyguard.layoutParams.height)
        assertEquals(View.INVISIBLE, keyguard.visibility)
        assertEquals(0, keyguard.minimumHeight)
    }
    @Test fun removedRootIsRestoredAndDetachedFromObservation() = fixture { root, _, keyguard, views ->
        views.configure(hidden(views.display), SystemBarScenes(lockscreen = true))
        root.removeView(keyguard)
        views.updateRoots(listOf(root), root)
        assertEquals(View.VISIBLE, keyguard.visibility)
        assertEquals(24, keyguard.layoutParams.height)
        assertNull(views.entry(keyguard))
    }
    @Test fun transparentAndInvisibleAncestorsStillReserveSpace() = fixture { root, _, _, views ->
        views.configure(null, SystemBarScenes(notifications = true))
        root.alpha = 0f
        assertEquals(false, views.observe().first)
        assertEquals(true, views.observe().second)
        root.alpha = 1f; root.visibility = View.INVISIBLE
        assertEquals(false, views.observe().first)
        assertEquals(true, views.observe().second)
        root.visibility = View.GONE
        assertEquals(false, views.observe().second)
    }
}
