package com.hewei.hukori.hook

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.os.Bundle
import android.os.UserHandle
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.ViewConfiguration
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*

internal abstract class InteractionAction : SystemControlBinding {
    override fun read(plan: SystemControlPlan, token: RunToken): Any = error("不是条件")
    override fun matches(plan: SystemControlPlan, value: Any): Boolean = error("不是条件")
}
internal class LinkControls(context: Context, selectedUser: Int, cleanup: (() -> Unit) -> Unit) : InteractionAction() {
    private val share by lazy { ShareContentControl(context, cleanup) }
    private val user = UserHandle.getUserHandleForUid(selectedUser * 100000)
    // Context.startActivity uses the process user on AOSP. This wrapper explicitly supplies the
    // selected user and preserves Instrumentation's preparation and launch-result checks.
    private val launch by lazy {
        val target = HukoriCallTarget(context, Context::class.java)
        target.optional("startActivitiesAsUser", Integer.TYPE, Array<Intent>::class.java, Bundle::class.java, UserHandle::class.java)
            ?: target.required("startActivitiesAsUser", Void.TYPE, Array<Intent>::class.java, Bundle::class.java, UserHandle::class.java)
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        if (plan.provider == ShareContent.ID) return share.execute(plan, token)
        val raw = plan.text("uri")
        val flags = when { raw.startsWith("intent:") -> Intent.URI_INTENT_SCHEME; raw.startsWith("android-app:") -> Intent.URI_ANDROID_APP_SCHEME; else -> 0 }
        val intent = Intent.parseUri(raw, flags).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val route = launch
        token.check()
        val result = route.invokeWithArguments(arrayOf(intent), null, user)
        if(result is Int && result >= 100) throw CapabilityUnavailable("系统未启动此链接（$result）")
        return mapOf("status" to "SUBMITTED", "uri" to raw)
    }
}
internal class KeyControls(context: Context, loader: ClassLoader, after: (Long, () -> Unit) -> AutoCloseable,
    dispatch: (() -> Unit) -> Unit) : InteractionAction() {
    private val events = SystemInputEvents(context, loader)
    private val route by lazy { events.prepare(InputMethod.KEYBOARD, 0) ?: throw CapabilityUnavailable("没有可用的系统按键注入路径") }
    private val runner = KeySequenceRunner({ code, phase, down ->
        route.send(KeyEvent(down, SystemClock.uptimeMillis(), if(phase == "UP") KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN,
            code, if(phase == "LONG") 1 else 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
            KeyEvent.FLAG_FROM_SYSTEM or if(phase == "LONG") KeyEvent.FLAG_LONG_PRESS else 0, InputDevice.SOURCE_KEYBOARD))
    }, SystemClock::uptimeMillis, after, dispatch, ViewConfiguration.getLongPressTimeout().toLong())
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        route // Resolve before the first side effect.
        val code = DeviceInteractions.keyCodes[plan.text("key")] ?: plan.int("keyCode")
        return runner.submit(code, plan.text("press"), plan.text("holdMs").toLongOrNull() ?: 800,
            plan.text("gapMs").toLongOrNull() ?: 100, token::check)
    }
    val idle get() = runner.idle
    override fun close() { runner.close(); events.close() }
}
