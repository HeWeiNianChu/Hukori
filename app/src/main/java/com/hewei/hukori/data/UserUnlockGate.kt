package com.hewei.hukori.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.UserManager

/** Application-user scope. Subscribe before checking, including unlock during registration. */
internal class UserUnlockGate(
    private val context: Context,
    private val ready: () -> Unit,
    private val failed: (Throwable) -> Unit,
) : AutoCloseable {
    private val lock = Any()
    @Volatile var isUnlocked = false
        private set
    private var registered = false
    private var registering = false
    private var closed = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_UNLOCKED) checkState()
        }
    }

    fun observe() {
        val subscribe = synchronized(lock) {
            if (closed) return
            if (!isUnlocked && !registered && !registering) { registering = true; true } else false
        }
        if (subscribe) {
            try {
                val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
                if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(receiver, filter)
                synchronized(lock) { registered = true }
            } catch (error: Exception) { failed(error) }
            finally { synchronized(lock) { registering = false } }
        }
        checkState()
        removeIfFinished()
    }

    private fun checkState() {
        if (synchronized(lock) { closed }) return
        try {
            val unlocked = context.getSystemService(UserManager::class.java)?.isUserUnlocked == true
            val notify = synchronized(lock) {
                if (closed || !unlocked || isUnlocked) false else { isUnlocked = true; true }
            }
            removeIfFinished()
            if (notify) ready()
        } catch (error: Exception) { failed(error) }
    }

    private fun removeIfFinished() {
        val remove = synchronized(lock) {
            if (registered && !registering && (closed || isUnlocked)) { registered = false; true } else false
        }
        if (remove) try { context.unregisterReceiver(receiver) }
        catch (error: Exception) { synchronized(lock) { registered = true }; failed(error) }
    }

    override fun close() {
        synchronized(lock) { closed = true }
        removeIfFinished()
    }
}
