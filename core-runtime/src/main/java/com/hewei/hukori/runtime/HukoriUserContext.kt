package com.hewei.hukori.runtime

import android.content.Context
import android.os.UserHandle

/** One engine/base Context owns at most one scoped Context. No global cache or listener. */
class HukoriUserContext(private val base: Context) {
    private val methods by lazy { HukoriUserContextMethods(Context::class.java, UserHandle::class.java) }
    @Volatile private var cached: Pair<Int, Context>? = null

    fun forUser(user: Int): Context {
        require(user in 0..Int.MAX_VALUE / 100000) { "无效的 Android 用户" }
        cached?.takeIf { it.first == user }?.let { return it.second }
        val handle = UserHandle.getUserHandleForUid(user * 100000)
        val scoped = methods.create(base, handle, user) as Context
        cached = user to scoped
        return scoped
    }
}

/** Separate from Android objects so old/new contracts and identity failures run on the host. */
internal class HukoriUserContextMethods(private val context: Class<*>, user: Class<*>) {
    private fun required(name: String, result: Class<*>) =
        HukoriMethodContracts.optional(context, name, result)
            ?: throw CapabilityUnavailable("用户上下文缺少 $name 契约")
    private val userId = required("getUserId", Integer.TYPE)
    private val packageName = required("getPackageName", String::class.java)
    private val opPackage = required("getOpPackageName", String::class.java)
    private val modern by lazy { HukoriMethodContracts.optional(context, "createContextAsUser", context, user, Integer.TYPE) }
    private val legacy by lazy { HukoriMethodContracts.optional(context, "createPackageContextAsUser", context, String::class.java, Integer.TYPE, user) }

    fun create(base: Any, handle: Any, selected: Int): Any {
        if (HukoriMethodContracts.invoke(userId, base) == selected) return base
        val pkg = HukoriMethodContracts.invoke(packageName, base) as String
        val op = HukoriMethodContracts.invoke(opPackage, base) as String
        val direct = modern
        val scoped = if (direct != null) HukoriMethodContracts.invoke(direct, base, handle, 0)
            else HukoriMethodContracts.invoke(legacy ?: throw CapabilityUnavailable("缺少保持身份的跨用户 Context 接口"), base, pkg, 0, handle)
        check(scoped != null && userId.declaringClass.isInstance(scoped)) { "跨用户 Context 类型不匹配" }
        check(HukoriMethodContracts.invoke(userId, scoped) == selected &&
            HukoriMethodContracts.invoke(packageName, scoped) == pkg &&
            HukoriMethodContracts.invoke(opPackage, scoped) == op) { "跨用户 Context 身份不匹配" }
        return scoped
    }
}
