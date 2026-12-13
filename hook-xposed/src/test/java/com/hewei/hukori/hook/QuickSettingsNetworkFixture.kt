package com.hewei.hukori.hook

import org.junit.Assert.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.objectweb.asm.Opcodes.*
import java.util.concurrent.atomic.AtomicInteger

/** Exact member fixtures exercise the production readers and real coroutine collection. */
internal class QuickSettingsNetworkFixture(val includeMobile: Boolean = true, val includeWifi: Boolean = true,
    val includeTracker: Boolean = true, val perUser: Boolean = false) {
    val base = QuickSettingsWifiFixture()
    val loader = base.loader
    val mobileName = "com.android.systemui.qs.tiles.impl.cell.domain.interactor.MobileDataTileDataInteractor"
    val internetName = "com.android.systemui.qs.tiles.impl.internet.domain.interactor.InternetTileDataInteractor"
    val repositoryName = "com.android.systemui.statusbar.pipeline.mobile.data.repository.prod.MobileConnectionsRepositoryImpl"
    val wifiName = "com.android.systemui.statusbar.pipeline.wifi.data.repository.prod.WifiRepositoryImpl"
    val modelName = "com.android.systemui.statusbar.pipeline.wifi.shared.model.WifiNetworkModel"
    private val trackerName = "com.android.wifitrackerlib.WifiPickerTracker"
    private val entryName = "com.android.wifitrackerlib.WifiEntry"
    private val mergedName = "com.android.wifitrackerlib.MergedCarrierEntry"
    val internet: Any
    var mobile: Any? = null
    var repository: Any? = null
    var wifi: Any? = null
    var tracker: Any? = null
    var entry: Any? = null
    var picker: Any? = null
    var context: Any? = null
    var manager: Any? = null
    var info: Any? = null
    var demo: Any? = null
    var demoRepository: Any? = null
    val startupInfo = MutableStateFlow<Any>("initial")
    val startupStates = MutableStateFlow<Any>("CREATED")
    val demoEnabled = MutableStateFlow(false)
    val demoNetwork = MutableStateFlow<Any?>(null)
    var demoJob: Job? = null
    var switcher: Any? = null
    var active: Any? = null
    var carrier: Any? = null
    var inactive: Any? = null
    var invalid: Any? = null
    var registered = listOf<Any>()
    var currentUser = 10
    var inMain = false
    var inWorker = false
    var mainCalls = 0
    var beforeMain: (Int) -> Unit = {}
    var subReads = 0
    var dataReads = 0
    var mappings = 0
    var airplaneReads = 0
    var sub: (Int) -> Int = { 5 }
    var data: (Int) -> IntArray = { intArrayOf(5, 1) }
    var mapping: (Any?) -> Any? = { active }
    var airplane: () -> Int = { 0 }
    val leases = AtomicInteger()
    private fun desc(name: String) = "L${name.replace('.', '/')};"
    fun instance(name: String) = base.instance(name)
    fun put(target: Any?, name: String, value: Any?) = base.put(requireNotNull(target), name, value)
    fun get(target: Any?, name: String) = base.get(requireNotNull(target), name)
    init {
        loader.define(internetName, mapOf("connectivityRepository" to desc(base.repositoryName)))
        internet = instance(internetName); put(internet, "connectivityRepository", base.repository)
        if (includeMobile) {
            loader.define("android.content.ContentResolver", emptyMap())
            loader.define("android.content.Context", mapOf("user" to "I", "resolver" to desc("android.content.ContentResolver")),
                getters = mapOf("getUserId()I" to "user", "getContentResolver()${desc("android.content.ContentResolver")}" to "resolver"))
            context = instance("android.content.Context"); put(context, "user", if (perUser) 10 else 0)
            put(context, "resolver", instance("android.content.ContentResolver"))
            loader.define("android.provider.Settings\$Global", mapOf("read" to "Lkotlin/jvm/functions/Function0;"),
                staticFields = setOf("read"), staticMethods = setOf("getInt"),
                methods = mapOf("getInt(Landroid/content/ContentResolver;Ljava/lang/String;I)I" to { owner ->
                    visitFieldInsn(GETSTATIC, owner, "read", "Lkotlin/jvm/functions/Function0;")
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function0", "invoke", "()Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "java/lang/Integer"); visitMethodInsn(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false); visitInsn(IRETURN)
                }))
            loader.loadClass("android.provider.Settings\$Global").getField("read").set(null, {
                assertFalse(inMain); airplaneReads++; airplane()
            })
            val full = "com.android.systemui.statusbar.pipeline.mobile.data.repository.prod.FullMobileConnectionRepository\$Factory"
            val mergedFactory = "com.android.systemui.statusbar.pipeline.mobile.data.repository.prod.CarrierMergedConnectionRepository\$Factory"
            loader.define(mergedFactory, mapOf("wifiRepository" to "Ljava/lang/Object;"))
            loader.define(full, mapOf("carrierMergedRepoFactory" to desc(mergedFactory)))
            loader.define(repositoryName, mapOf("fullMobileRepoFactory" to desc(full), "context" to desc("android.content.Context")))
            val icon = "com.android.systemui.statusbar.pipeline.mobile.domain.interactor.MobileIconsInteractorImpl"
            loader.define(icon, mapOf("mobileConnectionsRepo" to desc(repositoryName)))
            loader.define(mobileName, mapOf("mobileIconsInteractor" to desc(icon)))
            repository = instance(repositoryName); mobile = instance(mobileName)
            val iconObject = instance(icon); put(iconObject, "mobileConnectionsRepo", repository); put(mobile, "mobileIconsInteractor", iconObject)
            put(repository, "context", context); registered = listOf(requireNotNull(repository))
            val fullObject = instance(full); val mergedObject = instance(mergedFactory)
            put(repository, "fullMobileRepoFactory", fullObject); put(fullObject, "carrierMergedRepoFactory", mergedObject)
            if (includeWifi) {
                loader.define("android.net.wifi.WifiInfo", mapOf("primary" to "Z", "merged" to "Z", "sub" to "I", "rssi" to "I"),
                    getters = mapOf("isPrimary()Z" to "primary", "isCarrierMerged()Z" to "merged", "getSubscriptionId()I" to "sub", "getRssi()I" to "rssi"), superName = "android/net/TransportInfo")
                loader.define("android.net.wifi.WifiManager", mapOf("state" to "I", "network" to desc("android.net.Network"), "level" to "I", "max" to "I"),
                    getters = mapOf("getWifiState()I" to "state", "getCurrentNetwork()${desc("android.net.Network")}" to "network", "calculateSignalLevel(I)I" to "level", "getMaxSignalLevel()I" to "max"))
                manager = instance("android.net.wifi.WifiManager"); info = instance("android.net.wifi.WifiInfo")
                put(manager, "state", 3); put(manager, "network", base.network); put(manager, "level", 3); put(manager, "max", 4)
                put(info, "primary", true); put(info, "sub", -1); put(info, "rssi", -60); put(base.caps, "info", info)
                loader.define(modelName, emptyMap())
                for (kind in listOf("Active", "Inactive", "Invalid", "CarrierMerged"))
                    loader.define("$modelName\$$kind", if (kind == "CarrierMerged") mapOf("subscriptionId" to "I") else emptyMap(), superName = modelName.replace('.', '/'))
                active = instance("$modelName\$Active"); carrier = instance("$modelName\$CarrierMerged"); put(carrier, "subscriptionId", 5)
                inactive = instance("$modelName\$Inactive"); invalid = instance("$modelName\$Invalid")
                val fields = mutableMapOf("wifiManager" to desc("android.net.wifi.WifiManager"), "connectivityRepository" to desc(base.repositoryName),
                    "WIFI_NETWORK_DEFAULT" to desc(modelName), "mapping" to "Lkotlin/jvm/functions/Function1;")
                if (includeTracker) {
                    loader.define("android.os.Handler", emptyMap())
                    val scanner = "com.android.wifitrackerlib.BaseWifiTracker\$Scanner"
                    loader.define(scanner, mapOf("mIsStartedState" to "Z"))
                    loader.define(entryName, mapOf("mNetwork" to desc("android.net.Network"), "primary" to "Z", "default" to "Z"),
                        getters = mapOf("isPrimaryNetwork()Z" to "primary", "isDefaultNetwork()Z" to "default"))
                    loader.define(mergedName, emptyMap(), superName = entryName.replace('.', '/'))
                    loader.define(trackerName, mapOf("mContext" to desc("android.content.Context"), "mWifiManager" to desc("android.net.wifi.WifiManager"),
                        "mWorkerHandler" to desc("android.os.Handler"), "mIsInitialized" to "Z", "mScanner" to desc(scanner), "mConnectedWifiEntry" to desc(entryName), "mMergedCarrierEntry" to desc(mergedName)))
                    val factory = "com.android.systemui.statusbar.connectivity.WifiPickerTrackerFactory"
                    loader.define(factory, mapOf("applicationContext" to desc("android.content.Context")))
                    loader.define("com.android.systemui.Flags", mapOf("perUser" to "Z"), staticFields = setOf("perUser"), staticMethods = setOf("multiuserWifiPickerTrackerSupport"),
                        methods = mapOf("multiuserWifiPickerTrackerSupport()Z" to { owner -> visitFieldInsn(GETSTATIC, owner, "perUser", "Z"); visitInsn(IRETURN) }))
                    loader.loadClass("com.android.systemui.Flags").getField("perUser").setBoolean(null, perUser)
                    fields["wifiPickerTracker"] = desc(trackerName); fields["wifiPickerTrackerFactory"] = desc(factory)
                    val lifecycleName = "androidx.lifecycle.LifecycleRegistry"
                    loader.define(lifecycleName, mapOf("_currentStateFlow" to "Lkotlinx/coroutines/flow/StateFlow;"))
                    fields["lifecycle"] = desc(lifecycleName); fields["wifiPickerTrackerInfo"] = "Lkotlinx/coroutines/flow/StateFlow;"
                    picker = instance(factory); put(picker, "applicationContext", context)
                    tracker = instance(trackerName); entry = instance(entryName)
                    val scannerObject = instance(scanner); put(scannerObject, "mIsStartedState", true)
                    put(tracker, "mScanner", scannerObject); put(tracker, "mContext", context); put(tracker, "mWifiManager", manager)
                    put(tracker, "mWorkerHandler", instance("android.os.Handler")); put(tracker, "mIsInitialized", true)
                    put(tracker, "mConnectedWifiEntry", entry); put(entry, "mNetwork", base.network); put(entry, "primary", true)
                }
                loader.define(wifiName, fields, staticFields = setOf("WIFI_NETWORK_DEFAULT"), methods =
                    if (!includeTracker) emptyMap() else mapOf("toWifiNetworkModel(${desc(entryName)})${desc(modelName)}" to { owner ->
                        visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "mapping", "Lkotlin/jvm/functions/Function1;")
                        visitVarInsn(ALOAD, 1); visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                        visitTypeInsn(CHECKCAST, modelName.replace('.', '/')); visitInsn(ARETURN)
                    }))
                wifi = instance(wifiName); put(wifi, "wifiManager", manager); put(wifi, "connectivityRepository", base.repository)
                loader.loadClass(wifiName).getField("WIFI_NETWORK_DEFAULT").set(null, inactive)
                put(wifi, "mapping", { item: Any? -> assertFalse(inMain); assertFalse(inWorker); mappings++; mapping(item) })
                if (includeTracker) {
                    put(wifi, "wifiPickerTracker", tracker); put(wifi, "wifiPickerTrackerFactory", picker)
                    val lifecycle = instance("androidx.lifecycle.LifecycleRegistry")
                    put(lifecycle, "_currentStateFlow", startupStates); put(wifi, "lifecycle", lifecycle)
                    put(wifi, "wifiPickerTrackerInfo", startupInfo)
                }
                val demoName = "com.android.systemui.demomode.DemoModeController"
                val switchName = "com.android.systemui.statusbar.pipeline.wifi.data.repository.WifiRepositorySwitcher"
                loader.define(demoName, mapOf("isInDemoMode" to "Z")); demo = instance(demoName)
                val demoRepositoryName = "com.android.systemui.statusbar.pipeline.wifi.data.repository.demo.DemoWifiRepository"
                loader.define(demoRepositoryName, mapOf("_isWifiEnabled" to "Lkotlinx/coroutines/flow/MutableStateFlow;",
                    "_wifiNetwork" to "Lkotlinx/coroutines/flow/MutableStateFlow;", "enabled" to "Lkotlinx/coroutines/flow/StateFlow;",
                    "network" to "Lkotlinx/coroutines/flow/StateFlow;", "demoCommandJob" to "Lkotlinx/coroutines/Job;"),
                    getters = mapOf("isWifiEnabled()Lkotlinx/coroutines/flow/StateFlow;" to "enabled", "getWifiNetwork()Lkotlinx/coroutines/flow/StateFlow;" to "network"))
                demoRepository = instance(demoRepositoryName)
                put(demoRepository, "_isWifiEnabled", demoEnabled); put(demoRepository, "enabled", demoEnabled)
                put(demoRepository, "_wifiNetwork", demoNetwork); put(demoRepository, "network", demoNetwork)
                loader.define(switchName, mapOf("realImpl" to desc(wifiName), "demoModeController" to desc(demoName), "demoImpl" to desc(demoRepositoryName)))
                switcher = instance(switchName); put(switcher, "realImpl", wifi); put(switcher, "demoModeController", demo)
                put(switcher, "demoImpl", demoRepository)
                put(mergedObject, "wifiRepository", switcher)
            }
        }
    }
    fun enableDemo(model: Any? = active, enabled: Boolean = true) {
        demoNetwork.value = model; demoEnabled.value = enabled
        demoJob = Job(); put(demoRepository, "demoCommandJob", demoJob); put(demo, "isInDemoMode", true)
    }
    fun defaults(ethernet: Boolean = false, wifi: Boolean = false, mobile: Boolean = false, carrier: Boolean = false) {
        base.defaults(ethernet, wifi)
        put(base.get(base.model, "mobile"), "isDefault", mobile)
        put(base.get(base.model, "carrierMerged"), "isDefault", carrier)
    }
    fun retain(): AutoCloseable { leases.incrementAndGet(); return AutoCloseable { leases.decrementAndGet() } }
    fun reader(startup: (() -> QuickSettingsWifiTrackerStartup)? = null) = QuickSettingsNetworkTileSource(SystemBarMembers(loader), base::bind,
        { val selected = data; { user -> assertFalse(inMain); dataReads++; selected(user) } },
        { val selected = sub; { user -> assertFalse(inMain); subReads++; selected(user) } },
        { assertTrue(inMain); registered }, { operation ->
            assertFalse("Main work must not recursively wait on itself", inMain)
            inMain = true
            try { beforeMain(++mainCalls); operation() } finally { inMain = false }
        }, { expected -> assertTrue(inMain); check(currentUser == expected) }, ::retain,
        trackerStartup = startup,
        trackerFactory = { members, lease -> QuickSettingsWifiTrackerAccess(members, lease, checkMain = { assertTrue(inMain) }, queue = {
            assertFalse(inMain)
            SystemBarTasks({ task -> inWorker = true; try { task.run() } finally { inWorker = false }; true }, {}, 2)
        }) })
}
