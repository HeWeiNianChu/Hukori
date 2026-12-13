package com.hewei.hukori.hook

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.os.Handler
import android.os.Looper
import com.hewei.hukori.runtime.HukoriUserContext
import com.hewei.hukori.model.StateTriggers as S

/** Registered inside the existing system process, for the selected user's system context. */
internal class AndroidStateBroadcasts(private val context: Context) : StateBroadcastBackend {
    private val users = HukoriUserContext(context)

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun prepare(id: String, user: Int, receive: (Boolean, () -> StateBroadcastValue?) -> Unit): StateBroadcastRegistration {
        val userContext = users.forUser(user)
        val location = if (id == S.LOCATION) requireNotNull(userContext.getSystemService(LocationManager::class.java)) else null
        val locationEnabled = location?.let(HukoriLocationStateRead::prepare)
        val notification = if (id == S.DND) requireNotNull(userContext.getSystemService(NotificationManager::class.java)) else null
        val action = when (id) {
            S.LOCATION -> LocationManager.MODE_CHANGED_ACTION
            S.DND -> NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED
            S.AIRPLANE -> Intent.ACTION_AIRPLANE_MODE_CHANGED
            else -> error("未知专用广播来源：$id")
        }
        fun readInitial(): StateBroadcastValue? = when (id) {
            S.LOCATION -> StateBroadcastValue(requireNotNull(locationEnabled).truth())
            S.DND -> StateBroadcastValue.interruptionFilter(requireNotNull(notification).currentInterruptionFilter)
            else -> null // Airplane mode deliberately has no Settings-based initial read.
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != action) return
                receive(isInitialStickyBroadcast) {
                    when (id) {
                        S.LOCATION -> if (intent.hasExtra(LocationManager.EXTRA_LOCATION_ENABLED))
                            StateBroadcastValue.booleanExtra(intent.extras?.get(LocationManager.EXTRA_LOCATION_ENABLED)) else readInitial()
                        S.AIRPLANE -> StateBroadcastValue.booleanExtra(intent.extras?.get("state"))
                        else -> readInitial()
                    }
                }
            }
        }
        return object : StateBroadcastRegistration {
            private var attempted = false
            private var registered = false
            private var closed = false
            override fun register() {
                check(!attempted && !closed)
                attempted = true
                val filter = IntentFilter(action)
                val handler = Handler(Looper.getMainLooper()) // Borrow the existing main looper.
                PlatformReceiverRegistration.register(userContext, receiver, filter, null, handler)
                registered = true
            }
            override fun initial() = readInitial()
            override fun close() {
                if (closed) return
                if (attempted) {
                    try { userContext.unregisterReceiver(receiver) }
                    catch (error: IllegalArgumentException) {
                        // A failed registration may have retained nothing. A successful registration's
                        // cleanup error is not silently swallowed, so its owner can retain/retry it.
                        if (registered) throw error
                    }
                }
                closed = true
            }
        }
    }
}
