package com.hewei.hukori

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.reflect.Method

/** Restore before the first Activity attaches its WindowOnBackInvokedDispatcher. */
// PredictiveBackState invokes the callback only when the outer platform check succeeds.
@SuppressLint("NewApi")
internal fun Application.restorePredictiveBack(): PredictiveBackState {
    // The app's direct-boot providers can start this process before credential storage unlocks.
    val preloaded = com.hewei.hukori.data.StartupSnapshotStore.peekPreloaded()
    val preferences by lazy { createDeviceProtectedStorageContext().getSharedPreferences("predictive_back_startup", Context.MODE_PRIVATE) }
    var setter: Method? = null
    // AndroidManifest declares android:enableOnBackInvokedCallback="true"; avoid loading
    // HiddenApiBypass on cold start when the saved preference already matches the manifest default.
    var platformApplied = true
    return PredictiveBackState(
        supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
        initialEnabled = preloaded?.appearance?.predictiveBack ?: preferences.getBoolean("enabled", true),
        saveStartupValue = { preferences.edit().putBoolean("enabled", it).apply() },
        setPlatformEnabled = { enabled ->
            if (setter == null && enabled == platformApplied) {
                true
            } else try {
                val method = setter ?: run {
                    HiddenApiBypass.addHiddenApiExemptions(
                        "Landroid/content/pm/ApplicationInfo;->setEnableOnBackInvokedCallback",
                    )
                    ApplicationInfo::class.java.getDeclaredMethod(
                        "setEnableOnBackInvokedCallback", Boolean::class.javaPrimitiveType,
                    ).apply { isAccessible = true }.also { setter = it }
                }
                method.invoke(applicationInfo, enabled)
                platformApplied = enabled
                true
            } catch (error: ReflectiveOperationException) {
                Log.w("PredictiveBack", "System back setting unavailable", error)
                false
            } catch (error: LinkageError) {
                Log.w("PredictiveBack", "Hidden API bridge unavailable", error)
                false
            } catch (error: RuntimeException) {
                Log.w("PredictiveBack", "System rejected back setting", error)
                false
            }
        },
    )
}

@Suppress("DEPRECATION")
internal fun ComponentActivity.observePredictiveBack(
    controller: PredictiveBackState,
    savedPreferences: Flow<Boolean>,
) {
    val windowEnabled = controller.mode.value.enabled
    var recreating = false
    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.RESUMED) {
            savedPreferences.distinctUntilChanged().collect { enabled ->
                controller.applySaved(enabled)
                if (controller.takeFailureNotice()) {
                    Toast.makeText(this@observePredictiveBack,
                        "预测性返回未能生效，已使用普通返回", Toast.LENGTH_LONG).show()
                }
                val mode = controller.mode.value
                if (mode.platformManaged && mode.enabled != windowEnabled && !recreating) {
                    recreating = true
                    // Rebind the window dispatcher; changing ApplicationInfo alone leaves it stale.
                    overridePendingTransition(0, 0)
                    recreate()
                    overridePendingTransition(0, 0)
                }
            }
        }
    }
}

