package com.hewei.hukori
import android.app.Application
import android.content.Context
import android.os.Build
import com.hewei.hukori.data.Repository
import com.hewei.hukori.data.StartupSnapshotStore
class HukoriApplication : Application() {
    internal lateinit var predictiveBack: PredictiveBackState
        private set
    val repository by lazy {
        val owned = BuildConfig.OWNED_BACKEND_REVIEW
        check(!owned || packageName in setOf("com.hewei.hukori.backendtest","com.hewei.hukori.capabilitycheck")) { "Owned review requires its isolated package" }
        Repository(
            this,
            connectFramework = packageName == "com.hewei.hukori",
            ownedEngine = if (owned) getSharedPreferences("owned-benchmark", 0).getString("engine", "sqlite-relational") else null,
            deferBackgroundWorkUntilFirstFrame = packageName == "com.hewei.hukori",
        )
    }
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        if (Build.VERSION.SDK_INT >= 28 && getProcessName() == base.packageName && base.packageName == "com.hewei.hukori") {
            StartupSnapshotStore.preloadAsync(base)
        }
    }
    override fun onCreate() {
        super.onCreate()
        if ((if (Build.VERSION.SDK_INT >= 28) getProcessName() else java.io.File("/proc/self/cmdline").readText().substringBefore('\u0000')) == packageName) {
            if (packageName == "com.hewei.hukori") StartupSnapshotStore.preloadAsync(this)
            predictiveBack = restorePredictiveBack()
            repository
            registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: android.app.Activity) { repository.resumeStartup() }
                override fun onActivityCreated(activity: android.app.Activity, state: android.os.Bundle?) = Unit
                override fun onActivityResumed(activity: android.app.Activity) = Unit
                override fun onActivityPaused(activity: android.app.Activity) = Unit
                override fun onActivityStopped(activity: android.app.Activity) = Unit
                override fun onActivitySaveInstanceState(activity: android.app.Activity, state: android.os.Bundle) = Unit
                override fun onActivityDestroyed(activity: android.app.Activity) = Unit
            })
        }
    }

    override fun onTerminate() {
        if (::predictiveBack.isInitialized) { repository.closeApplicationDirectory();repository.closeStartup() }
        super.onTerminate()
    }
}
