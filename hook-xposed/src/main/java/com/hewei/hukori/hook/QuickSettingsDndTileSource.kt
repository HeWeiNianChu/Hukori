package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Manual DND from one detached, user-labelled system snapshot, without a shared flow replay. */
internal class QuickSettingsDndTileSource(m: SystemBarMembers, source: Class<*>) {
    private val zenName = "com.android.settingslib.notification.modes.ZenMode"
    private val userName = "android.os.UserHandle"
    private val snapshots = QuickSettingsZenSnapshot(m, source)
    private val active = m.method(zenName, "isActive", "boolean")
    private val descriptionsName = "com.android.settingslib.notification.modes.ZenModeDescriptions"
    private val descriptions = m.field(source.name, "zenModeDescriptions", descriptionsName)
    private val descriptionContext = m.field(descriptionsName, "mContext", "android.content.Context")
    private val contextUser = m.method("android.content.Context", "getUserId", "int")
    private val asUser = m.method("android.content.Context", "createContextAsUser", "android.content.Context", userName, "int")
    private val descriptionConstructor = m.type(descriptionsName).getDeclaredConstructor(m.type("android.content.Context"))
    private val description = m.method(descriptionsName, "getTriggerDescription", "java.lang.String", zenName)
    private val modelName = "com.android.systemui.qs.tiles.impl.modes.domain.model.ModesDndTileModel"
    private val model = m.type(modelName)
    private val constructor = try { model.getDeclaredConstructor(java.lang.Boolean.TYPE, String::class.java) }
        catch (_: NoSuchMethodException) { null }
    private val empty = if (constructor == null) model.getDeclaredConstructor() else null
    private val enabled = if (constructor == null) m.field(modelName, "isActivated", "boolean") else null
    private val extra = if (constructor == null) m.field(modelName, "extraStatus", "java.lang.String") else null

    fun read(source: Any, user: Any): Any {
        val snapshot = snapshots.capture(source, user)
        val userId = snapshot.userId
        val mode = snapshots.manual(snapshot)
        val originalDescriptions = requireNotNull(descriptions.get(source))
        val context = requireNotNull(descriptionContext.get(originalDescriptions))
        val formatter = if (contextUser.call(context) == userId) originalDescriptions else {
            val selectedContext = asUser.call(context, user, 0)
                ?: throw CapabilityUnavailable("勿扰磁贴未取得目标用户上下文")
            if (contextUser.call(selectedContext) != userId) throw CapabilityUnavailable("勿扰磁贴上下文用户不匹配")
            descriptionConstructor.newInstance(selectedContext)
        }
        val status = (description.call(formatter, mode) as String?)?.takeUnless(String::isEmpty)
        val isActive = active.call(mode) as Boolean
        return constructor?.newInstance(isActive, status) ?: empty!!.newInstance().also {
            enabled!!.setBoolean(it, isActive); extra!!.set(it, status)
        }
    }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (error: InvocationTargetException) { throw error.targetException }
