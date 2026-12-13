package com.hewei.hukori.hook

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.model.SystemStateCapabilities as S
import com.hewei.hukori.runtime.*

internal class ApplicationStateControls(private val context: Context, access: SystemControlAccess,
    private val user: Int) : SystemStateBinding(access) {
    private val am by lazy { service("activity", "android.app.IActivityManager") }
    private val running by lazy { HukoriCallTarget(am.api, am.type).required("getRunningAppProcesses", List::class.java) }
    private val processTable by lazy {
        try {
            val type = access.type("com.android.server.am.ActivityManagerService")
            if(!type.isInstance(am.api)) throw NoSuchFieldException("不是本地进程服务")
            RunningProcessReader(am.api, access.type("com.android.server.am.ProcessRecord"))
        } catch(_: ClassNotFoundException) { null }
        catch(_: NoSuchFieldException) { null }
        catch(_: NoSuchMethodException) { null }
    }
    private val audio by lazy { service("audio", "android.media.IAudioService") }
    private val playback by lazy { HukoriCallTarget(audio.api, audio.type).required("getActivePlaybackConfigurations", List::class.java) }
    private val playerType by lazy { access.type("android.media.AudioPlaybackConfiguration") }
    private val playerUid by lazy { ApplicationMembers.method(playerType, "getClientUid", Integer.TYPE) }
    private val playerState by lazy { ApplicationMembers.method(playerType, "getPlayerState", Integer.TYPE) }
    private val focus by lazy { FocusStateReader(access, audio.api) }
    override fun read(plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        val pkg = plan.text("packageName")
        return when(plan.provider) {
            S.RUNNING -> {
                processTable?.let { return SystemStateRuntime.running(it.read(user), pkg, user) }
                val list = running.invokeWithArguments() as? List<*> ?: throw CapabilityUnavailable("运行进程列表不可用")
                if(list.size > 4096) throw CapabilityUnavailable("进程列表超出读取预算")
                val rows = list.map { value ->
                    val row = value as? ActivityManager.RunningAppProcessInfo ?: throw CapabilityUnavailable("进程信息类型未知")
                    if(row.uid < 0) throw CapabilityUnavailable("进程用户身份不完整")
                    row
                }.filter { it.uid / 100000 == user }
                if(rows.any { it.pkgList?.contains(pkg) == true }) true
                else if(rows.any { it.pkgList == null }) throw CapabilityUnavailable("进程所属应用不完整")
                else throw CapabilityUnavailable("普通进程查询会过滤异常进程，无法确认应用没有运行")
            }
            S.FOCUS -> focus.read(pkg, user)
            S.PLAYING -> {
                val info = try { context.packageManager.getApplicationInfo(pkg, 0) }
                    catch(_: PackageManager.NameNotFoundException) { return false }
                if(info.uid / 100000 != user) throw CapabilityUnavailable("应用不属于当前执行用户")
                val uidCall = playerUid; val stateCall = playerState
                val list = playback.invokeWithArguments() as? List<*> ?: throw CapabilityUnavailable("播放器状态不可用")
                if(list.size > 4096) throw CapabilityUnavailable("播放器列表超出读取预算")
                val players = list.map { value ->
                    if(!playerType.isInstance(value)) throw CapabilityUnavailable("播放器类型未知")
                    SystemStateRuntime.Player(ApplicationMembers.call(uidCall, value!!) as Int, ApplicationMembers.call(stateCall, value) as Int)
                }
                SystemStateRuntime.playing(players, info.uid, context.packageManager.getPackagesForUid(info.uid)?.singleOrNull() == pkg)
            }
            else -> error("未知应用状态")
        }
    }
    override fun sampleKey(plan: SystemControlPlan) = plan.provider to plan.text("packageName")
}

/** A fresh lock-consistent snapshot; no trigger needs to be enabled to use this condition. */
internal class FocusStateReader(access: SystemControlAccess, audio: Any) {
    private val controlType = access.type("com.android.server.audio.MediaFocusControl")
    private val requester = access.type("com.android.server.audio.FocusRequester")
    private val audioType = access.type("com.android.server.audio.AudioService")
    private val owner = StateConditionMembers.field(audioType, "mMediaFocusControl", controlType).let {
        if(!audioType.isInstance(audio)) throw CapabilityUnavailable("音频焦点需要本地系统服务")
        it.get(audio) ?: throw CapabilityUnavailable("音频焦点控制器尚未就绪")
    }
    private val lock = controlType.getDeclaredField("mAudioFocusLock").let { field ->
        if(field.type != Any::class.java) throw CapabilityUnavailable("音频焦点锁布局未知")
        field.isAccessible = true
        // AOSP has a static lock; the inspected Color17 implementation owns an instance lock.
        field.get(if(java.lang.reflect.Modifier.isStatic(field.modifiers)) null else owner)
            ?: throw CapabilityUnavailable("音频焦点锁不可用")
    }
    private val stack = StateConditionMembers.field(controlType, "mFocusStack", java.util.Stack::class.java)
    private val multi = StateConditionMembers.optionalField(controlType, "mMultiAudioFocusList", java.util.ArrayList::class.java)
    private val policy = StateConditionMembers.field(controlType, "mFocusPolicy", access.type("android.media.audiopolicy.IAudioPolicyCallback"))
    private val uid = StateConditionMembers.field(requester, "mCallingUid", Integer.TYPE)
    private val pkg = StateConditionMembers.field(requester, "mPackageName", String::class.java)
    private val gain = StateConditionMembers.field(requester, "mFocusGainRequest", Integer.TYPE)
    private val loss = StateConditionMembers.field(requester, "mFocusLossReceived", Integer.TYPE)
    private fun snapshot(value: Any): SystemStateRuntime.Focus {
        if(!requester.isInstance(value)) throw CapabilityUnavailable("音频焦点条目布局未知")
        return SystemStateRuntime.Focus(uid.getInt(value), pkg.get(value) as? String ?: throw CapabilityUnavailable("音频焦点应用身份缺失"), gain.getInt(value), loss.getInt(value))
    }
    fun read(packageName: String, user: Int): Boolean {
        val snapshot = synchronized(lock) {
            if(policy.get(owner) != null) throw CapabilityUnavailable("外部音频策略没有可确认的焦点授予快照")
            val primary = stack.get(owner) as? List<*> ?: throw CapabilityUnavailable("焦点栈未就绪")
            val extras = if(multi == null) emptyList<Any>() else multi.get(owner) as? List<*> ?: throw CapabilityUnavailable("多焦点列表未就绪")
            if(primary.size > 4096 || extras.size > 4096) throw CapabilityUnavailable("音频焦点列表超出预算")
            // Lower stack entries can be delayed requests with loss==0. Only the top is granted.
            primary.lastOrNull()?.let(::snapshot) to extras.map { snapshot(requireNotNull(it)) }
        }
        return SystemStateRuntime.focus(snapshot.first, snapshot.second, false, packageName, user)
    }
}
