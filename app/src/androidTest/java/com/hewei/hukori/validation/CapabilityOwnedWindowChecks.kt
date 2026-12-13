package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.app.KeyguardManager
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Normal window readiness for an owned test; never enters credentials or changes lock settings. */
internal object CapabilityOwnedWindowChecks {
    fun requireUnlocked(runner: Instrumentation, activity: Activity): JSONObject {
        check(activity.packageName == CapabilityBatchOwnedChecks.PACKAGE)
        val keyguard = activity.getSystemService(KeyguardManager::class.java)
        val before = JSONObject().put("keyguardLocked", keyguard.isKeyguardLocked)
            .put("deviceLocked", keyguard.isDeviceLocked).put("keyguardSecure", keyguard.isKeyguardSecure)
            .put("deviceSecure", keyguard.isDeviceSecure)
        if (keyguard.isKeyguardLocked) {
            check(!keyguard.isKeyguardSecure && !keyguard.isDeviceSecure) {
                "Owned chooser requires the user to unlock the secure keyguard; no credential operation was attempted"
            }
            val dismissed = CompletableFuture<Unit>()
            runner.runOnMainSync {
                try {
                    keyguard.requestDismissKeyguard(activity, object : KeyguardManager.KeyguardDismissCallback() {
                        override fun onDismissSucceeded() { dismissed.complete(Unit) }
                        override fun onDismissCancelled() { dismissed.completeExceptionally(IllegalStateException("Keyguard dismissal cancelled")) }
                        override fun onDismissError() { dismissed.completeExceptionally(IllegalStateException("Keyguard dismissal rejected")) }
                    })
                } catch (error: Throwable) { dismissed.completeExceptionally(error) }
            }
            dismissed.get(10, TimeUnit.SECONDS)
        }
        check(!keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) { "Owned chooser remains behind keyguard" }
        return JSONObject().put("before", before).put("unlocked", true)
            .put("boundary", "System dismissal of an unsecured keyguard only; no credentials, lock settings or framework changes")
    }
}
