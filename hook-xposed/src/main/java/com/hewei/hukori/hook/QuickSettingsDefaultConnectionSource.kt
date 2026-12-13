package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy

/** A finite current-default-network read through the original ConnectivityRepository mapper. */
internal class QuickSettingsDefaultConnectionSource(m: SystemBarMembers,
    private val networkRead: () -> ((Int) -> Any?)) {
    private val repositoryType = m.type("com.android.systemui.statusbar.pipeline.shared.data.repository.ConnectivityRepositoryImpl")
    private val manager = m.field(repositoryType.name, "connectivityManager", "android.net.ConnectivityManager")
    // The runtime captures this SystemUI caller's real UID before clearing Binder identity.
    // SystemUI itself need not hold NETWORK_STACK. No blocked-sensitive fallback is used.
    private val capabilities = m.method("android.net.ConnectivityManager", "getNetworkCapabilities", "android.net.NetworkCapabilities", "android.net.Network")
    private val underlying = m.method("android.net.NetworkCapabilities", "getUnderlyingNetworks", "java.util.List")
    private val networkType = m.type("android.net.Network")
    private val flowType = m.type("kotlinx.coroutines.flow.Flow")
    private val collectorType = m.type("kotlinx.coroutines.flow.FlowCollector")
    private val emit = m.method(collectorType.name, "emit", "java.lang.Object", "java.lang.Object", "kotlin.coroutines.Continuation")
    private val transformType = m.type("${repositoryType.name}\$special\$\$inlined\$map\$2\$2")
    private val transform = transformType.getDeclaredConstructor().apply { isAccessible = true }
    private val transformRepository = m.field(transformType.name, "this\$0", repositoryType.name)
    private val transformCollector = m.field(transformType.name, "\$this_unsafeFlow", collectorType.name)
    private val transformEmit = m.method(transformType.name, "emit", "java.lang.Object", "java.lang.Object", "kotlin.coroutines.Continuation")
    private val modelType = m.type("com.android.systemui.statusbar.pipeline.shared.data.model.DefaultConnectionModel")

    fun flow(repository: Any, user: Int, project: (Any) -> Any?, validate: () -> Unit = {}): Any {
        require(user >= 0)
        if (!repositoryType.isInstance(repository)) throw CapabilityUnavailable("磁贴默认网络来源契约未匹配")
        val readNetwork = networkRead()
        val originalManager = requireNotNull(manager.get(repository))
        val network = readNetwork(user)
        if (network != null && !networkType.isInstance(network))
            throw CapabilityUnavailable("磁贴默认网络类型未匹配")
        val captured = if (network == null) null else capabilities.call(originalManager, network)
            ?: throw CapabilityUnavailable("磁贴默认网络在读取期间失效")
        if (captured != null) {
            val networks = underlying.call(captured) as? List<*>
            if (networks != null && (networks.size > 256 || networks.any { !networkType.isInstance(it) }))
                throw CapabilityUnavailable("磁贴底层网络超出读取契约")
        }
        return proxy(flowType) { method, args ->
            check(method.name == "collect")
            val downstream = requireNotNull(args[0])
            val continuation = requireNotNull(args[1])
            val mapped = proxy(collectorType) { event, values ->
                check(event.name == "emit")
                val data = values[0]
                if (!modelType.isInstance(data)) throw CapabilityUnavailable("默认网络映射未返回原模型")
                val projected = project(requireNotNull(data))
                validate()
                if (manager.get(repository) !== originalManager || readNetwork(user) != network)
                    throw CapabilityUnavailable("磁贴来源或默认网络在读取期间变化")
                emit.call(downstream, projected, values[1])
            }
            val original = transform.newInstance()
            transformRepository.set(original, repository)
            transformCollector.set(original, mapped)
            // Only downstream emission suspends; the existing ForeignCalls job owns its exit.
            transformEmit.call(original, captured, continuation)
        }
    }
    private fun proxy(type: Class<*>, body: (Method, Array<out Any?>) -> Any?): Any =
        Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, arguments ->
            if (method.declaringClass == Any::class.java) when (method.name) {
                "equals" -> self === arguments?.getOrNull(0)
                "hashCode" -> System.identityHashCode(self)
                else -> "HukoriDefaultNetwork${type.simpleName}"
            } else body(method, arguments ?: emptyArray())
        }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (error: InvocationTargetException) { throw error.targetException }
