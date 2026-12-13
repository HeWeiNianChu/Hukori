package com.hewei.hukori.ui.design

import android.os.Build
import android.view.Window
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsetsController
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** A native Dialog owns separate system-bar flags from its Activity. Insets stay with Miuix. */
@Composable
fun HukoriWindowAppearance(lightWindowTheme: Int = 0, darkWindowTheme: Int = 0) {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    val dark = MiuixTheme.colorScheme.background.luminance() < .5f
    val theme = if (dark) darkWindowTheme else lightWindowTheme
    DisposableEffect(view, window, dark, theme) {
        if (theme != 0) view.context.theme.applyStyle(theme, true)
        val attachment = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(value: View) = window.applyHukoriSystemBarAppearance(dark)
            override fun onViewDetachedFromWindow(value: View) = Unit
        }
        view.addOnAttachStateChangeListener(attachment)
        val decor = window.decorView
        // Android 11 can still be applying the Dialog's initial window attributes
        // during composition. Apply when its window gains focus as well as now;
        // regaining focus after a nested menu follows the same theme policy.
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            if (focused) window.applyHukoriSystemBarAppearance(dark)
        }
        decor.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        window.applyHukoriSystemBarAppearance(dark)
        onDispose {
            view.removeOnAttachStateChangeListener(attachment)
            decor.viewTreeObserver.takeIf { it.isAlive }?.removeOnWindowFocusChangeListener(listener)
        }
    }
}

/** Resolve LocalView inside the popup's native window, not at its anchor in the parent. */
fun Modifier.hukoriWindowAppearance(): Modifier = composed {
    HukoriWindowAppearance()
    this
}

/** Keep both contracts aligned: API30 floating windows still expose legacy decor flags. */
fun Window.applyHukoriSystemBarAppearance(dark: Boolean) {
    val light = !dark
    if (Build.VERSION.SDK_INT >= 30) {
        // Android 11 may clear APPEARANCE_CONTROLLED when LayoutParams is replaced.
        // Keep its legacy compatibility source consistent with the explicit source.
        // Change only the two icon bits; layout, visibility and insets keep their owner.
        @Suppress("DEPRECATION")
        val legacyMask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        @Suppress("DEPRECATION")
        val legacy = decorView.systemUiVisibility
        @Suppress("DEPRECATION")
        val nextLegacy = (legacy and legacyMask.inv()) or (if (light) legacyMask else 0)
        if (legacy != nextLegacy) {
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = nextLegacy
        }
        // SplashScreen can control the platform source; update both with the same value.
        val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        insetsController?.setSystemBarsAppearance(if (light) mask else 0, mask)
    } else {
        WindowCompat.getInsetsController(this, decorView).run {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }
}
