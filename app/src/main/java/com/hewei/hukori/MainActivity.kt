package com.hewei.hukori
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import androidx.activity.compose.setContent
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import com.hewei.hukori.ui.HukoriApp
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
class MainActivity : ImmersiveActivity() {
    override fun onCreate(state: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(state)
        splash.setOnExitAnimationListener { view ->
            // SplashScreen restores the theme's window attributes before this callback.
            // Remove instantaneously (0 ms) for zero post-TTID startup delay.
            view.remove()
            updateSystemBars(force = true)
        }
        val app = application as HukoriApplication
        observePredictiveBack(app.predictiveBack, app.repository.savedAppearance.filterNotNull().map { it.predictiveBack })
        setContent {
            val backMode by app.predictiveBack.mode.collectAsStateWithLifecycle()
            HukoriApp(predictiveBackFallback = !backMode.platformManaged)
        }
        // Recreating the window for a setting change must not execute a launch shortcut again.
        if (state == null) handleIntent(intent)
    }
    override fun onNewIntent(intent: android.content.Intent) { super.onNewIntent(intent); setIntent(intent); handleIntent(intent) }
    private fun handleIntent(intent: android.content.Intent) {
        val repo = (application as HukoriApplication).repository
        if(intent.getBooleanExtra("hukori.downloads",false)) {
            repo.releaseStartupWorkGate()
            intent.removeExtra("hukori.downloads");repo.openDownloadManager.value=true
        }
        if (intent.action != android.content.Intent.ACTION_VIEW) return
        repo.releaseStartupWorkGate()
        lifecycleScope.launch(Dispatchers.IO) {
            try { com.hewei.hukori.data.ShortcutActions(this@MainActivity, repo).resolve(intent.data)?.let { repo.executions.run(it, waitForConnection = true) } }
            catch (e: Throwable) { repo.executions.notice.value = e.message ?: "无法打开指令" }
        }
    }
}
