// System-bar lifecycle adapted from Mishka (top.yukonga.mishka), GPL-3.0.
// See third-party/Mishka-GPL-3.0.txt and docs/product/immersive-execution-validation.md.
package com.hewei.hukori

import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import com.hewei.hukori.ui.design.applyHukoriSystemBarAppearance

/** Window/focus/theme lifecycle adapted from Mishka's MainActivity (GPL-3.0). */
abstract class ImmersiveActivity : ComponentActivity() {
    private var themeDark: Boolean? = null
    private var edgeToEdgeApplied = false
    private var appliedDark: Boolean? = null
    // Activity 1.13 keeps the first configuration listener. Its detector must read
    // the live theme rather than keep the style from the first light startup.
    private val systemBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) {
        systemBarsDark()
    }
    private val restoreSystemBarAppearance = Runnable {
        if (!isDestroyed) applySystemBarAppearance()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updateSystemBars(force = true)
    }
    fun setSystemBarDarkMode(dark: Boolean) {
        if (themeDark == dark) return
        themeDark = dark
        updateSystemBars()
    }
    override fun onResume() { super.onResume(); updateSystemBars() }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) updateSystemBars()
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateSystemBars(force = true)
    }
    override fun onDestroy() {
        window.decorView.removeCallbacks(restoreSystemBarAppearance)
        super.onDestroy()
    }
    private fun systemBarsDark(): Boolean = themeDark ?: (
        resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    )
    private fun applySystemBarAppearance() = window.applyHukoriSystemBarAppearance(systemBarsDark())
    protected fun updateSystemBars(force: Boolean = false) {
        val dark = systemBarsDark()
        if (!edgeToEdgeApplied || force || appliedDark != dark) {
            enableEdgeToEdge(statusBarStyle = systemBarStyle, navigationBarStyle = systemBarStyle)
            if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
            edgeToEdgeApplied = true
            appliedDark = dark
            applySystemBarAppearance()
            window.decorView.removeCallbacks(restoreSystemBarAppearance)
            window.decorView.post(restoreSystemBarAppearance)
        } else {
            applySystemBarAppearance()
        }
    }
}
