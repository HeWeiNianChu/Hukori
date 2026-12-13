package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Exact activation projections of the original MobileData/Internet mappers.
 * Each branch uses only its necessary source; uninitialized WhileSubscribed replays are not facts.
 * Member lookup happens during preparation, with independent failures kept per source route.
 */
internal class QuickSettingsNetworkTileSource(
    private val m: SystemBarMembers,
    private val networkRead: () -> ((Int) -> Any?),
    private val mobileRead: () -> ((Int) -> IntArray),
    private val subscriptionRead: () -> ((Int) -> Int),
    private val roots: () -> Collection<Any>,
    private val onMain: ((() -> Any?) -> Any?),
    private val validateUser: (Int) -> Unit,
    retain: () -> AutoCloseable,
    private val trackerStartup: (() -> QuickSettingsWifiTrackerStartup)? = null,
    trackerFactory: (SystemBarMembers, () -> AutoCloseable) -> QuickSettingsWifiTrackerAccess = { members, lease ->
        QuickSettingsWifiTrackerAccess(members, lease)
    },
) {
    private val mobileName = "com.android.systemui.qs.tiles.impl.cell.domain.interactor.MobileDataTileDataInteractor"
    private val internetName = "com.android.systemui.qs.tiles.impl.internet.domain.interactor.InternetTileDataInteractor"
    private val repositoryName = "com.android.systemui.statusbar.pipeline.mobile.data.repository.prod.MobileConnectionsRepositoryImpl"
    private val wifiName = "com.android.systemui.statusbar.pipeline.wifi.data.repository.prod.WifiRepositoryImpl"
    private val connectivityName = "com.android.systemui.statusbar.pipeline.shared.data.repository.ConnectivityRepositoryImpl"
    private val mobileType = m.optionalType(mobileName)
    private val internetType = m.optionalType(internetName)
    private val sourceConnectivity = runCatching { m.field(internetName, "connectivityRepository") }
    private val defaultSource = runCatching { QuickSettingsDefaultConnectionSource(m, networkRead) }
    private val flags = runCatching { Defaults() }
    private val repositoryType = runCatching { m.type(repositoryName) }
    private val mobileOwner = runCatching {
        val field = m.field(mobileName, "mobileIconsInteractor")
        val type = m.type("com.android.systemui.statusbar.pipeline.mobile.domain.interactor.MobileIconsInteractorImpl")
        Triple(field, type, m.field(type.name, "mobileConnectionsRepo"))
    }
    private val wifiBinding = runCatching { WifiBinding() }
    private val wifiFacts = runCatching { QuickSettingsCurrentWifiAccess(m) }
    private val demoFacts = runCatching { QuickSettingsDemoWifiAccess(m) }
    private val trackerBinding = runCatching { TrackerBinding(trackerFactory(m, retain)) }
    private val airplane = runCatching {
        Triple(m.field(repositoryName, "context", "android.content.Context"),
            m.method("android.content.Context", "getContentResolver", "android.content.ContentResolver"),
            m.method("android.provider.Settings\$Global", "getInt", "int", "android.content.ContentResolver", "java.lang.String", "int"))
    }
    private val flowOf = m.optional("kotlinx.coroutines.flow.FlowKt", "flowOf", "kotlinx.coroutines.flow.Flow", "java.lang.Object")
        ?: m.method("kotlinx.coroutines.flow.FlowKt", "flowOf", "kotlinx.coroutines.flow.FlowKt__BuildersKt\$flowOf\$\$inlined\$unsafeFlow\$2", "java.lang.Object")
    private fun unavailable(): Nothing = throw CapabilityUnavailable("网络磁贴原始来源、用户或模型尚未匹配或已变化")
    private fun <T> Result<T>.required(): T = getOrElse {
        throw CapabilityUnavailable("网络磁贴本次所需来源契约未匹配：${it.message}")
    }
    private inner class Defaults {
        private val model = "com.android.systemui.statusbar.pipeline.shared.data.model.DefaultConnectionModel"
        private fun flag(kind: String, name: String): (Any) -> Boolean {
            val field = m.field(model, name, "$model\$$kind")
            val value = m.field("$model\$$kind", "isDefault", "boolean")
            return { data -> field.get(data)?.let { value.getBoolean(it) } ?: unavailable() }
        }
        val ethernet = flag("Ethernet", "ethernet")
        val mobile = flag("Mobile", "mobile")
        val wifi = flag("Wifi", "wifi")
        val carrier = flag("CarrierMerged", "carrierMerged")
    }
    private inner class Registered(val repository: Any, val source: Any, val user: Int, val icon: Any?) {
        fun validate() {
            validateUser(user)
            val candidates = roots().filter { it.javaClass === repositoryType.required() }
            if (candidates.size != 1 || candidates.single() !== repository) unavailable()
            if (icon != null) {
                val (sourceIcon, _, iconRepository) = mobileOwner.required()
                if (sourceIcon.get(source) !== icon || iconRepository.get(icon) !== repository) unavailable()
            }
        }
    }
    private fun registered(source: Any, user: Int, mobile: Boolean): Registered {
        validateUser(user)
        val candidates = roots().filter { it.javaClass === repositoryType.required() }
        if (candidates.size != 1) unavailable()
        val icon = if (mobile) {
            val (field, type, _) = mobileOwner.required()
            field.get(source).also { if (it?.javaClass !== type) unavailable() }
        } else null
        return Registered(candidates.single(), source, user, icon).also { it.validate() }
    }
    private inner class WifiBinding {
        val type = m.type(wifiName)
        val full = m.field(repositoryName, "fullMobileRepoFactory")
        val carrierFactory = m.field(full.type.name, "carrierMergedRepoFactory")
        val reference = m.field(carrierFactory.type.name, "wifiRepository")
        val switch = m.optionalType("com.android.systemui.statusbar.pipeline.wifi.data.repository.WifiRepositorySwitcher")
        val real = switch?.let { m.field(it.name, "realImpl") }
        val demoController = switch?.let { m.field(it.name, "demoModeController") }
        val demo = demoController?.let { m.optional(it.type.name, "isInDemoMode", "boolean") }
        val demoFlag = if (demoController != null && demo == null) m.field(demoController.type.name, "isInDemoMode", "boolean") else null
        // The demo layout is optional independently from the normal Wi-Fi path.
        val demoRepository = runCatching { m.field(requireNotNull(switch).name, "demoImpl") }
        fun mode(controller: Any): Boolean = (demo?.call(controller) ?: demoFlag!!.getBoolean(controller)) as? Boolean ?: unavailable()
        val connectivity = m.field(wifiName, "connectivityRepository")
        val manager = m.field(wifiName, "wifiManager", "android.net.wifi.WifiManager")
        val connections = m.field(connectivityName, "connectivityManager", "android.net.ConnectivityManager")
        val connectivityType = m.type(connectivityName)
        val model = "com.android.systemui.statusbar.pipeline.wifi.shared.model.WifiNetworkModel"
        val active = m.type("$model\$Active")
        val carrier = m.type("$model\$CarrierMerged")
        val carrierSub = m.field(carrier.name, "subscriptionId", "int")
        fun select(owner: Registered): WifiSelection {
            owner.validate()
            val factory = full.get(owner.repository) ?: unavailable()
            val carrierValue = carrierFactory.get(factory) ?: unavailable()
            val ref = reference.get(carrierValue) ?: unavailable()
            val selected = if (switch?.isInstance(ref) == true) real!!.get(ref) else ref
            if (selected?.javaClass !== type) unavailable()
            val connection = connectivity.get(selected) ?: unavailable()
            if (connection.javaClass !== connectivityType) unavailable()
            val controller = if (switch?.isInstance(ref) == true) demoController!!.get(ref) ?: unavailable() else null
            val inDemo = controller?.let(::mode) ?: false
            val demoSource = if (inDemo) demoRepository.required().get(ref) ?: unavailable() else null
            return WifiSelection(this, owner, factory, carrierValue, ref, selected, connection, controller, demoSource).also { it.validate() }
        }
    }
    private inner class WifiSelection(val binding: WifiBinding, val owner: Registered, val factory: Any,
        val carrierFactory: Any, val reference: Any, val repository: Any, val connectivity: Any,
        val controller: Any?, val demoSource: Any?) {
        fun validate() = with(binding) {
            owner.validate()
            if (full.get(owner.repository) !== factory || this.carrierFactory.get(factory) !== this@WifiSelection.carrierFactory ||
                this.reference.get(this@WifiSelection.carrierFactory) !== this@WifiSelection.reference || this.connectivity.get(repository) !== this@WifiSelection.connectivity) unavailable()
            if (switch?.isInstance(this@WifiSelection.reference) == true) {
                if (real!!.get(this@WifiSelection.reference) !== repository) unavailable()
                if (demoController!!.get(this@WifiSelection.reference) !== controller ||
                    mode(requireNotNull(controller)) != (demoSource != null)) unavailable()
                if (demoSource != null && demoRepository.required().get(this@WifiSelection.reference) !== demoSource) unavailable()
            }
        }
    }
    private inner class TrackerBinding(val reader: QuickSettingsWifiTrackerAccess) {
        val tracker = m.field(wifiName, "wifiPickerTracker", "com.android.wifitrackerlib.WifiPickerTracker")
        val context = m.field(tracker.type.name, "mContext", "android.content.Context")
        val userId = m.method("android.content.Context", "getUserId", "int")
        val multiUser = m.optional("com.android.systemui.Flags", "multiuserWifiPickerTrackerSupport", "boolean")
        val factory = m.field(wifiName, "wifiPickerTrackerFactory")
        val application = m.field(factory.type.name, "applicationContext", "android.content.Context")
        val perUserFactory = m.optional(factory.type.name, "create", tracker.type.name, "android.content.Context",
            "androidx.lifecycle.Lifecycle", "com.android.wifitrackerlib.WifiPickerTracker\$WifiPickerTrackerCallback", "java.lang.String") != null
        fun present(wifi: WifiSelection): Boolean { wifi.validate(); return tracker.get(wifi.repository) != null }
        fun capture(wifi: WifiSelection): QuickSettingsWifiTrackerAccess.Read {
            wifi.validate()
            val selected = tracker.get(wifi.repository) ?: unavailable()
            val selectedContext = context.get(selected) ?: unavailable()
            val picker = factory.get(wifi.repository) ?: unavailable()
            val perUser = multiUser?.call(null) as? Boolean ?: perUserFactory
            fun validate() {
                wifi.validate()
                if (tracker.get(wifi.repository) !== selected || context.get(selected) !== selectedContext || factory.get(wifi.repository) !== picker ||
                    (multiUser?.call(null) as? Boolean ?: perUserFactory) != perUser) unavailable()
                if (perUser) { if (userId.call(selectedContext) != wifi.owner.user) unavailable() }
                else if (application.get(picker) !== selectedContext) unavailable()
            }
            validate()
            val original = reader.capture(wifi.repository) { networkRead()(wifi.owner.user) }
            return QuickSettingsWifiTrackerAccess.Read(original.evaluate) { validate(); original.validate() }
        }
    }
    fun flow(source: Any, user: Int): Any {
        val isMobile = source.javaClass === mobileType
        if (!isMobile && source.javaClass !== internetType) unavailable()
        var owner: Registered? = null
        fun original() = owner ?: (onMain { registered(source, user, isMobile) } as Registered).also { owner = it }
        var selectedWifi: WifiSelection? = null
        var wifiCheck: (() -> Unit)? = null
        var trackerCheck: (() -> Unit)? = null
        var subscription: Int? = null
        var readSubscription: ((Int) -> Int)? = null
        fun activeSub(): Int = subscription ?: subscriptionRead().let { read ->
            readSubscription = read
            read(user).also { if (it < -1 || it == Int.MAX_VALUE) unavailable(); subscription = it }
        }
        var data: IntArray? = null
        var readData: ((Int) -> IntArray)? = null
        fun phone(read: (Int) -> IntArray): IntArray = read(user).also {
            if (it.size != 2 || it[0] != activeSub() || it[1] !in 0..1) unavailable()
        }
        fun dataState(): Int {
            val value = data ?: mobileRead().let { read -> readData = read; phone(read).also { data = it } }
            return if (value[1] == 1) 2 else 1
        }
        val connectivity = if (isMobile) null else (sourceConnectivity.required().get(source) ?: unavailable())
        fun validate() {
            wifiCheck?.invoke()
            data?.let { if (!phone(requireNotNull(readData)).contentEquals(it)) unavailable() }
            subscription?.let { if (requireNotNull(readSubscription)(user) != it) unavailable() }
            onMain {
                validateUser(user); owner?.validate(); selectedWifi?.validate(); trackerCheck?.invoke()
                if (!isMobile && sourceConnectivity.required().get(source) !== connectivity) unavailable()
            }
        }
        fun wifi(): WifiSelection {
            val captured = original()
            val selected = onMain { wifiBinding.required().select(captured) } as WifiSelection
            selectedWifi = selected
            if (!isMobile && selected.connectivity !== connectivity) unavailable()
            return selected
        }
        fun demo(selected: WifiSelection): QuickSettingsDemoWifiAccess.Snapshot? {
            val repository = selected.demoSource ?: return null
            val current = onMain { selected.validate(); demoFacts.required().capture(repository) } as QuickSettingsDemoWifiAccess.Snapshot
            trackerCheck = current.validate
            return current
        }
        fun live(selected: WifiSelection): QuickSettingsCurrentWifiAccess.Snapshot {
            val manager = selected.binding.manager.get(selected.repository) ?: unavailable()
            val connections = selected.binding.connections.get(selected.connectivity) ?: unavailable()
            val reader = wifiFacts.required()
            val now = reader.read(manager, connections)
            wifiCheck = {
                if (selected.binding.manager.get(selected.repository) !== manager || selected.binding.connections.get(selected.connectivity) !== connections ||
                    reader.read(manager, connections) != now) unavailable()
            }
            return now
        }
        fun model(selected: WifiSelection, now: QuickSettingsCurrentWifiAccess.Snapshot): Any {
            val binding = trackerBinding.required()
            val ready = onMain { if (binding.present(selected)) binding.capture(selected) else null } as QuickSettingsWifiTrackerAccess.Read?
            val read = ready ?: run {
                val startup = trackerStartup?.invoke() ?: unavailable()
                val pending = onMain { startup.capture(selected.repository, selected::validate) } as QuickSettingsWifiTrackerStartup.Pending?
                pending?.await()
                onMain { pending?.validateReady(); binding.capture(selected) } as QuickSettingsWifiTrackerAccess.Read
            }
            val value = read.evaluate(2000)
            trackerCheck = read.validate
            if (value.network != now.connection?.network) unavailable()
            return value.model
        }
        if (isMobile) {
            original()
            val sub = activeSub()
            if (sub == -1) { validate(); return requireNotNull(flowOf.call(null, 0)) }
            val selected = wifi()
            val simulated = demo(selected)
            val now = if (simulated == null) live(selected) else null
            if (simulated == null) {
                val connection = requireNotNull(now).connection
                if (connection == null || !connection.carrierMerged || connection.subscriptionId != sub) {
                    val result = dataState(); validate(); return requireNotNull(flowOf.call(null, result))
                }
            }
            val mapped = simulated?.model ?: model(selected, requireNotNull(now))
            if (!selected.binding.carrier.isInstance(mapped) || selected.binding.carrierSub.getInt(mapped) != sub) {
                val result = dataState(); validate(); return requireNotNull(flowOf.call(null, result))
            }
            return defaultSource.required().flow(selected.connectivity, user, project = { defaults ->
                val f = flags.required()
                val merged = f.carrier(defaults) || f.wifi(defaults) || airplane.required().let { (context, resolver, read) ->
                    read.call(null, resolver.call(context.get(selected.owner.repository)), "airplane_mode_on", 0) == 1
                }
                if (merged) { if (simulated?.enabled ?: requireNotNull(now).enabled) 2 else 1 } else dataState()
            }, validate = ::validate)
        }
        return defaultSource.required().flow(requireNotNull(connectivity), user, project = { defaults ->
            val f = flags.required()
            when {
                f.ethernet(defaults) -> 2
                f.mobile(defaults) || f.carrier(defaults) -> { original(); if (activeSub() == -1) 1 else 2 }
                !f.wifi(defaults) -> 1
                else -> {
                    val selected = wifi()
                    val simulated = demo(selected)
                    val now = if (simulated == null) live(selected) else null
                    val mapped = simulated?.model ?: model(selected, requireNotNull(now))
                    if (selected.binding.active.isInstance(mapped)) {
                        if (simulated == null) {
                            val connection = requireNotNull(now).connection
                            if (connection?.primary != true || connection.carrierMerged) unavailable()
                        }
                        2
                    } else 1
                }
            }
        }, validate = ::validate)
    }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (failure: InvocationTargetException) { throw failure.targetException }
