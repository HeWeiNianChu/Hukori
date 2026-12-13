package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Context
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import android.os.SystemClock
import android.view.KeyEvent
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.*

/** Query once per operation. No session listener and no attempt to launch a missing player. */
internal class MediaControls(private val context: Context, private val access: SystemControlAccess, private val user: Int,
    private val profiles: SystemDirectoryProfiles) : InteractionAction() {
    private val service = access.service("media_session", "android.media.session.ISessionManager")
    private val target = HukoriCallTarget(service.api, service.type)
    private val sessions by lazy { MediaTransportContract.sessions(target, ComponentName::class.java) }
    private val dispatch by lazy {
        target.optional("dispatchMediaKeyEvent", Void.TYPE, String::class.java, java.lang.Boolean.TYPE, KeyEvent::class.java, java.lang.Boolean.TYPE)?.let {
            SystemControlAccess.fixed(it, 0, context.packageName, true)
        } ?: target.optional("dispatchMediaKeyEvent", Void.TYPE, KeyEvent::class.java, java.lang.Boolean.TYPE)
            ?: throw CapabilityUnavailable("没有已核对的媒体键分发接口")
    }
    private val legacyController by lazy {
        val type = access.type("android.media.session.ISessionController")
        val stub = access.type("android.media.session.ISessionController\$Stub").getMethod("asInterface", IBinder::class.java)
        val constructor = MediaController::class.java.getConstructor(Context::class.java, type)
        val create: (IBinder) -> MediaController = { binder -> constructor.newInstance(context, stub.invoke(null, binder)) }
        create
    }
    private val controllerType by lazy { access.type("android.media.session.ISessionController") }
    private val callbackType by lazy { access.type("android.media.session.ISessionControllerCallback") }
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    private val binderField by lazy {
        @android.annotation.SuppressLint("SoonBlockedPrivateApi")
        val resolved = MediaController::class.java.getDeclaredField("mSessionBinder").apply {
        check(type == controllerType); isAccessible = true
    }
        resolved
    }
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    private val callbackField by lazy {
        @android.annotation.SuppressLint("SoonBlockedPrivateApi")
        val resolved = MediaController::class.java.getDeclaredField("mCbStub").apply {
        check(callbackType.isAssignableFrom(type)); isAccessible = true
    }
        resolved
    }
    private fun calls(controller: MediaController) = HukoriCallTarget(requireNotNull(binderField.get(controller)), controllerType)
    override val valid get() = service.valid
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        val operation = plan.text("operation")
        val key = when(operation) { "PLAY" -> KeyEvent.KEYCODE_MEDIA_PLAY; "PAUSE" -> KeyEvent.KEYCODE_MEDIA_PAUSE; "PREVIOUS" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS; else -> KeyEvent.KEYCODE_MEDIA_NEXT }
        if(plan.text("target") == "CURRENT") {
            val route = dispatch
            token.check()
            val now = SystemClock.uptimeMillis(); val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0)
            try { route.invokeWithArguments(down, false) }
            finally { route.invokeWithArguments(KeyEvent.changeAction(down, KeyEvent.ACTION_UP), false) }
            return mapOf("status" to "SUBMITTED", "target" to "CURRENT", "operation" to operation)
        }
        token.check()
        val app = requireNotNull(com.hewei.hukori.model.ApplicationReference.application(plan.text("packageName")))
        fun targetUser(): Int {
            val profile = app.profile ?: return user
            val id = profiles.resolve(user, profile).userId
            require(profiles.canExecute(user, id, plan.provider)) { "未获目标资料的媒体控制权限" }
            return id
        }
        val selected = targetUser()
        val values = sessions.invokeWithArguments(null, selected) as? List<*> ?: throw CapabilityUnavailable("媒体会话读取失败")
        require(values.size <= 256) { "媒体会话超过读取上限" }
        val controllers = values.map { value -> when(value) {
            is MediaSession.Token -> MediaController(context, value)
            is IBinder -> legacyController(value)
            else -> throw CapabilityUnavailable("未知媒体会话类型")
        } }.map { it to calls(it) }.filter { (_, call) ->
            call.required("getPackageName", String::class.java).invokeWithArguments() == app.name
        }
        if(controllers.isEmpty()) throw CapabilityUnavailable("指定应用没有活动媒体会话")
        val action = when(operation) { "PLAY" -> PlaybackState.ACTION_PLAY; "PAUSE" -> PlaybackState.ACTION_PAUSE; "PREVIOUS" -> PlaybackState.ACTION_SKIP_TO_PREVIOUS; else -> PlaybackState.ACTION_SKIP_TO_NEXT }
        val (controller, call) = controllers.firstOrNull { (_, call) ->
            val state = call.required("getPlaybackState", PlaybackState::class.java).invokeWithArguments() as? PlaybackState
            (state?.actions ?: 0L) and action != 0L
        } ?: throw CapabilityUnavailable("指定应用的会话不支持此操作")
        val name = when(operation) { "PLAY" -> "play"; "PAUSE" -> "pause"; "PREVIOUS" -> "previous"; else -> "next" }
        val command = MediaTransportContract.prepare(call, name, context.packageName, callbackType) { requireNotNull(callbackField.get(controller)) }
        token.check()
        check(targetUser() == selected) { "媒体应用所属资料已变更" }
        command.invokeWithArguments()
        return mapOf("status" to "SUBMITTED", "packageName" to app.name, "userId" to selected, "operation" to operation)
    }

    override fun close() = service.close()
}
