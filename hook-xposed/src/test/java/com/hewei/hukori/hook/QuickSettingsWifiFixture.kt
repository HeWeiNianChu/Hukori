package com.hewei.hukori.hook

import kotlinx.coroutines.flow.MutableStateFlow
import org.objectweb.asm.Opcodes.*

/** Exact member and coroutine-boundary fixtures; no real platform network state is changed. */
internal class QuickSettingsWifiFixture(val loader: QuickSettingsFixtureLoader = QuickSettingsFixtureLoader()) {
    private fun desc(name: String) = "L${name.replace('.', '/')};"
    val sourceName = "com.android.systemui.qs.tiles.impl.wifi.domain.interactor.WifiTileDataInteractor"
    val mapperName = "com.android.systemui.qs.tiles.impl.wifi.ui.mapper.WifiTileMapper"
    val repositoryName = "com.android.systemui.statusbar.pipeline.shared.data.repository.ConnectivityRepositoryImpl"
    private val interactorName = "com.android.systemui.statusbar.pipeline.wifi.domain.interactor.WifiInteractorImpl"
    private val toggleName = "com.android.systemui.statusbar.pipeline.shared.ui.model.WifiToggleState"
    private val modelName = "com.android.systemui.statusbar.pipeline.shared.data.model.DefaultConnectionModel"
    val manager: Any
    val repository: Any
    val interactor: Any
    val source: Any
    val network: Any
    val caps: Any
    val model: Any
    val normal: Any
    val pausing: Any
    val scanning: Any
    val toggle: MutableStateFlow<Any>
    var networkReads = 0
    var boundReads = 0
    var capabilityReads = 0
    var maps = 0
    var lastCaps: Any? = null
    var readNetwork: (Int) -> Any? = { network }
    var readCaps: (Any?) -> Any? = { caps }
    var transform: (Any?) -> Any? = { model }
    var privilegedRead: (Int, Boolean) -> Any? = { _, _ -> error("SystemUI may not call the privileged query directly") }
    init {
        loader.define("android.net.Network", emptyMap())
        loader.define("android.net.TransportInfo", emptyMap())
        loader.define("android.net.NetworkCapabilities", mapOf("underlying" to "Ljava/util/List;", "info" to "Landroid/net/TransportInfo;"),
            mapOf("getUnderlyingNetworks()Ljava/util/List;" to "underlying", "getTransportInfo()Landroid/net/TransportInfo;" to "info"))
        loader.define("android.net.ConnectivityManager", mapOf("read" to "Lkotlin/jvm/functions/Function1;", "privileged" to "Lkotlin/jvm/functions/Function2;"),
            methods = mapOf("getNetworkCapabilities(Landroid/net/Network;)Landroid/net/NetworkCapabilities;" to { owner ->
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "read", "Lkotlin/jvm/functions/Function1;"); visitVarInsn(ALOAD, 1)
                visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                visitTypeInsn(CHECKCAST, "android/net/NetworkCapabilities"); visitInsn(ARETURN)
            }, "getActiveNetworkForUid(IZ)Landroid/net/Network;" to { owner ->
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "privileged", "Lkotlin/jvm/functions/Function2;")
                visitVarInsn(ILOAD, 1); visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                visitVarInsn(ILOAD, 2); visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false)
                visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function2", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                visitTypeInsn(CHECKCAST, "android/net/Network"); visitInsn(ARETURN)
            }))
        val toggleType = loader.define(toggleName, listOf("Normal", "Pausing", "Scanning").associateWith { desc(toggleName) },
            staticFields = setOf("Normal", "Pausing", "Scanning"))
        normal = instance(toggleName); pausing = instance(toggleName); scanning = instance(toggleName)
        listOf("Normal" to normal, "Pausing" to pausing, "Scanning" to scanning).forEach { (n, v) -> toggleType.getField(n).set(null, v) }
        toggle = MutableStateFlow(normal)
        loader.define(repositoryName, mapOf("connectivityManager" to "Landroid/net/ConnectivityManager;", "map" to "Lkotlin/jvm/functions/Function1;"))
        loader.define(interactorName, mapOf("wifiToggleState" to "Lkotlinx/coroutines/flow/StateFlow;"))
        loader.define(sourceName, mapOf("connectivityRepository" to desc(repositoryName), "wifiInteractor" to desc(interactorName)))
        loader.define("$modelName\$Ethernet", mapOf("isDefault" to "Z"))
        loader.define("$modelName\$Wifi", mapOf("isDefault" to "Z"))
        loader.define("$modelName\$Mobile", mapOf("isDefault" to "Z"))
        loader.define("$modelName\$CarrierMerged", mapOf("isDefault" to "Z"))
        loader.define(modelName, mapOf("ethernet" to desc("$modelName\$Ethernet"), "wifi" to desc("$modelName\$Wifi"),
            "mobile" to desc("$modelName\$Mobile"), "carrierMerged" to desc("$modelName\$CarrierMerged")))
        loader.define("$repositoryName\$special\$\$inlined\$map\$2\$2",
            mapOf("this\$0" to desc(repositoryName), "\$this_unsafeFlow" to "Lkotlinx/coroutines/flow/FlowCollector;"),
            methods = mapOf("emit(Ljava/lang/Object;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;" to { owner ->
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "\$this_unsafeFlow", "Lkotlinx/coroutines/flow/FlowCollector;")
                visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "this\$0", desc(repositoryName))
                visitFieldInsn(GETFIELD, repositoryName.replace('.', '/'), "map", "Lkotlin/jvm/functions/Function1;")
                visitVarInsn(ALOAD, 1)
                visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                visitVarInsn(ALOAD, 2)
                visitMethodInsn(INVOKEINTERFACE, "kotlinx/coroutines/flow/FlowCollector", "emit", "(Ljava/lang/Object;Lkotlin/coroutines/Continuation;)Ljava/lang/Object;", true)
                visitInsn(ARETURN)
            }), interfaces = listOf("kotlinx/coroutines/flow/FlowCollector"))
        manager = instance("android.net.ConnectivityManager")
        put(manager, "read", { n: Any? -> capabilityReads++; readCaps(n) })
        put(manager, "privileged", { uid: Int, blocked: Boolean -> privilegedRead(uid, blocked) })
        repository = instance(repositoryName); put(repository, "connectivityManager", manager)
        put(repository, "map", { c: Any? -> maps++; lastCaps = c; transform(c) })
        interactor = instance(interactorName); put(interactor, "wifiToggleState", toggle)
        source = instance(sourceName); put(source, "connectivityRepository", repository); put(source, "wifiInteractor", interactor)
        network = instance("android.net.Network"); caps = instance("android.net.NetworkCapabilities")
        model = instance(modelName)
        put(model, "ethernet", instance("$modelName\$Ethernet")); put(model, "wifi", instance("$modelName\$Wifi"))
        put(model, "mobile", instance("$modelName\$Mobile")); put(model, "carrierMerged", instance("$modelName\$CarrierMerged"))
    }
    fun instance(name: String): Any = loader.loadClass(name).getConstructor().newInstance()
    fun put(target: Any, field: String, value: Any?) = target.javaClass.getField(field).set(target, value)
    fun get(target: Any, field: String): Any? = target.javaClass.getField(field).get(target)
    fun defaults(wired: Boolean, wireless: Boolean) {
        put(requireNotNull(get(model, "ethernet")), "isDefault", wired)
        put(requireNotNull(get(model, "wifi")), "isDefault", wireless)
    }
    fun bind(): (Int) -> Any? {
        boundReads++
        val selected = readNetwork
        return { user -> networkReads++; selected(user) }
    }
    fun reader() = QuickSettingsWifiTileSource(SystemBarMembers(loader), source.javaClass, ::bind)
}
