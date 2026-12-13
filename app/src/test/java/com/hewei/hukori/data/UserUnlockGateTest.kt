package com.hewei.hukori.data

import android.app.Application
import android.content.*
import android.os.UserManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[26,35],manifest=Config.NONE,application=Application::class)
class UserUnlockGateTest {
    private class Context : ContextWrapper(RuntimeEnvironment.getApplication()) {
        val user=shadowOf(getSystemService(UserManager::class.java))
        var registered=0;var removed=0;var atRegistration:(()->Unit)?=null
        lateinit var receiver:BroadcastReceiver
        override fun registerReceiver(r:BroadcastReceiver?,filter:IntentFilter?):Intent?=register(r)
        override fun registerReceiver(r:BroadcastReceiver?,filter:IntentFilter?,flags:Int):Intent?=register(r)
        private fun register(r:BroadcastReceiver?):Intent? { receiver=requireNotNull(r);registered++;atRegistration?.invoke();return null }
        override fun unregisterReceiver(r:BroadcastReceiver) { assertSame(receiver,r);removed++ }
        fun event(){receiver.onReceive(this,Intent(Intent.ACTION_USER_UNLOCKED))}
    }
    @Test fun unlockBeforeDuringAndAfterSubscriptionCannotBeLost() {
        for(timing in 0..2) {
            val context=Context();context.user.setUserUnlocked(timing==0)
            var ready=0
            val gate=UserUnlockGate(context,{ready++},{throw AssertionError(it)})
            if(timing==1)context.atRegistration={context.user.setUserUnlocked(true);context.event()}
            gate.observe()
            if(timing==2){assertEquals(0,ready);context.user.setUserUnlocked(true);context.event()}
            context.event();gate.observe()
            assertEquals(1,ready);assertEquals(1,context.registered);assertEquals(1,context.removed)
            gate.close();assertEquals(1,context.removed)
        }
    }
    @Test fun wrongOrPrematureBroadcastDoesNotUnlockAndCloseUnregisters() {
        val context=Context();context.user.setUserUnlocked(false);var ready=0
        val gate=UserUnlockGate(context,{ready++},{throw AssertionError(it)})
        gate.observe();context.event()
        context.receiver.onReceive(context,Intent(Intent.ACTION_SCREEN_ON))
        assertFalse(gate.isUnlocked);assertEquals(0,ready)
        gate.close();assertEquals(1,context.removed)
        context.user.setUserUnlocked(true);context.event();assertEquals(0,ready)
    }
}
