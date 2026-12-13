@file:Suppress("DEPRECATION", "MissingPermission")
package com.hewei.hukori.hook

import android.bluetooth.*
import android.content.*
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.net.*
import android.net.wifi.WifiManager
import android.os.*
import android.provider.Settings
import android.telephony.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.reflect.Modifier
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.atomic.*

/** Every lookup, service acquisition and argument adaptation is preparation work. The binding
 * retains only user-scoped services and owned subscriptions, and is replaced after invalidation. */
internal class SystemConnectivityPort(private val base: Context, private val loader: ClassLoader,
    private val handler: Handler, private val scheduler: ConnectivityScheduler) : ConnectivityBackend {
    private val contexts = HukoriUserContext(base)
    private val int = Int::class.javaPrimitiveType!!
    private val bool = Boolean::class.javaPrimitiveType!!
    private val void = Void.TYPE
    private val obj = Any::class.java
    private fun type(name: String) = Class.forName(name, false, loader)
    private fun method(owner: String, name: String, static: Boolean, parameters: Array<out Class<*>>) =
        type(owner).let { api ->
            val method = try { api.getMethod(name, *parameters) }
                catch(_: NoSuchMethodException) { api.getDeclaredMethod(name, *parameters) }
            if(Modifier.isStatic(method.modifiers) != static) throw NoSuchMethodException("$owner#$name static contract")
            method.apply { isAccessible = true }
        }
    private fun handle(owner: String, receiver: Any?, name: String, vararg parameters: Class<*>): MethodHandle {
        val method = method(owner, name, false, parameters)
        if(receiver != null && !method.declaringClass.isInstance(receiver)) throw NoSuchMethodException("$owner#$name receiver contract")
        return MethodHandles.lookup().unreflect(method).let { if(receiver == null) it else it.bindTo(receiver) }
    }
    private fun staticHandle(owner: String, name: String, vararg parameters: Class<*>) =
        MethodHandles.lookup().unreflect(method(owner, name, true, parameters))
    private fun bind(handle: MethodHandle, position: Int, vararg arguments: Any?): MethodHandle = MethodHandles.insertArguments(handle, position, *arguments)
    private fun call(handle: MethodHandle, result: Class<*>, vararg parameters: Class<*>) = ConnectivityCalls(handle, result, *parameters)
    private fun objectCall(handle: MethodHandle, expected: Class<*>, vararg parameters: Class<*>): ConnectivityCalls {
        if(handle.type().returnType() != expected) throw NoSuchMethodException("connectivity_object_return_contract: ${handle.type().returnType()} != $expected")
        return call(handle, obj, *parameters)
    }
    private fun missing(t: Throwable) = t is ClassNotFoundException || t is NoSuchMethodException || t is NoSuchFieldException
    private fun <T> select(primary: () -> T, compatible: () -> T): T = try { primary() } catch(t: Throwable) { if(missing(t)) compatible() else throw t }
    override fun bind(plan: ConnectivityPlan, user: Int, invalidated: (Throwable) -> Unit): ConnectivityBinding {
        val context = contexts.forUser(user)
        return Binding(plan, user, context, invalidated).also { value ->
            try { value.prepareTarget() } catch(t: Throwable) { try { value.close() } catch(cleanup: Throwable) { t.addSuppressed(cleanup); throw ConnectivityBindingFailure(value, t) }; throw t }
        }
    }
    private inner class Binding(private val plan: ConnectivityPlan, private val user: Int, private val context: Context,
        private val invalidated: (Throwable) -> Unit) : ConnectivityBinding {
        private val lane = ConnectivityLane.of(plan)
        private val sharedResources = ArrayList<AutoCloseable>()
        private val readResources = ArrayList<AutoCloseable>()
        private val writeResources = ArrayList<AutoCloseable>()
        private var resources = sharedResources // preparation/close confined to the source lane
        private val services = HashMap<String, Any>()
        private var subscription = -1
        private var camera: CameraManager? = null
        private var cameraId: String? = null
        private val alive = AtomicBoolean(true)
        private val epoch = AtomicLong()
        private val readLife = AtomicLong()
        private val readGate = Any()
        private val refreshQueued = AtomicBoolean()
        private val callback = AtomicReference<((ConnectivitySnapshot) -> Unit)?>(null)
        private val executor = Executor { handler.post(it) }
        private var reader: (() -> ConnectivitySnapshot)? = null
        private var writer: ((Boolean) -> Unit)? = null
        private var register: (() -> Unit)? = null
        override var key = "$user:${plan.sampleKey}:${System.identityHashCode(this)}"
            private set
        private val wifi by lazy { context.getSystemService(WifiManager::class.java) ?: throw CapabilityUnavailable("设备不支持 WiFi") }
        private val network by lazy { context.getSystemService(ConnectivityManager::class.java) ?: throw CapabilityUnavailable("网络服务不可用") }
        private val bluetooth by lazy { context.getSystemService(BluetoothManager::class.java)?.adapter ?: throw CapabilityUnavailable("设备不支持蓝牙") }
        private val subscriptions by lazy { context.getSystemService(SubscriptionManager::class.java) ?: throw CapabilityUnavailable("移动网络服务不可用") }
        private var policy: UserManager? = null
        private val restrictions = when(plan.switch) {
            ConnectivitySwitch.LOCATION -> arrayOf("no_share_location", "no_config_location")
            ConnectivitySwitch.BLUETOOTH -> arrayOf("no_bluetooth", "no_config_bluetooth")
            ConnectivitySwitch.WIFI -> arrayOf("no_change_wifi_state", "no_config_wifi")
            ConnectivitySwitch.MOBILE_DATA -> arrayOf("no_config_mobile_networks")
            ConnectivitySwitch.HOTSPOT -> arrayOf("no_config_tethering", "no_wifi_tethering")
            ConnectivitySwitch.AIRPLANE -> arrayOf("no_airplane_mode")
            else -> emptyArray()
        }
        private fun invalidate(error: Throwable) {
            val changed = synchronized(readGate) {
                if(!alive.compareAndSet(true, false)) false else {
                    epoch.incrementAndGet(); callback.set(null); true
                }
            }
            if(changed) invalidated(error)
        }
        private fun binder(service: String, iface: String): Any {
            services[iface]?.let { return it }
            val raw = objectCall(bind(staticHandle("android.os.ServiceManager", "checkService", String::class.java), 0, service), IBinder::class.java).value() as? IBinder
                ?: throw CapabilityUnavailable("系统服务尚未就绪：$service")
            watch(raw)
            return objectCall(bind(staticHandle("$iface\$Stub", "asInterface", IBinder::class.java), 0, raw), type(iface)).value()
                ?.takeIf { type(iface).isInstance(it) }
                ?.also { services[iface] = it } ?: throw CapabilityUnavailable("系统接口不可用：$iface")
        }
        private fun watch(binder: IBinder): AutoCloseable {
            val notify = AtomicReference<(() -> Unit)?>({ invalidate(CapabilityUnavailable("系统服务连接已失效")) })
            val death = IBinder.DeathRecipient { notify.get()?.invoke() }
            val resource = AutoCloseable { notify.set(null); binder.unlinkToDeath(death, 0) }
            sharedResources += resource
            binder.linkToDeath(death, 0)
            if(!binder.isBinderAlive) throw CapabilityUnavailable("系统服务连接已失效")
            return AutoCloseable { resource.close(); sharedResources.remove(resource) }
        }
        private fun readEvent(lifetime:Long,work:()->Unit) = synchronized(readGate) {
            if(alive.get() && lifetime==readLife.get())work()
        }
        private fun emit(value: ConnectivitySnapshot) = synchronized(readGate) { epoch.incrementAndGet(); if(alive.get()) callback.get()?.invoke(value) }
        private fun emitRead(ticket: Long) {
            if(!alive.get()) return
            val value = try { reader?.invoke() ?: return } catch(t: Throwable) {
                if(t is DeadObjectException) { invalidate(t); return }
                ConnectivitySnapshot.Unavailable(t.message ?: "系统状态不可读取")
            }
            synchronized(readGate) { if(alive.get() && epoch.get() == ticket) callback.get()?.invoke(value) }
        }
        /** A refresh is caused by a real event, coalesced while a bounded read is in flight. */
        private fun refresh() {
            emit(ConnectivitySnapshot.Unavailable("系统状态正在更新"))
            scheduleRefresh()
        }
        private fun scheduleRefresh() {
            if(!alive.get() || callback.get() == null || !refreshQueued.compareAndSet(false, true)) return
            val lifetime = readLife.get()
            try { scheduler.execute(lane) {
                val ticket = epoch.get()
                try { if(lifetime == readLife.get()) emitRead(ticket) } finally {
                    refreshQueued.set(false)
                    if(alive.get() && epoch.get() != ticket && callback.get() != null) scheduleRefresh()
                }
            } } catch(t: Throwable) { refreshQueued.set(false); invalidate(t) }
        }
        private fun receiver(actions: List<String>, event: (Intent) -> Unit) {
            val lifetime = if(resources === readResources) readLife.get() else null
            val receiver = ConnectivityReceiver { intent ->
                fun deliver() { if(alive.get())try { event(intent) }
                    catch(t:Throwable) { emit(ConnectivitySnapshot.Unavailable(t.message ?: "系统事件不可读取")) } }
                if(lifetime==null)deliver() else readEvent(lifetime,::deliver)
            }
            val filter = IntentFilter().also { f -> actions.forEach(f::addAction) }
            resources += AutoCloseable { receiver.close(); context.unregisterReceiver(receiver) }
            if(Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED)
            else context.registerReceiver(receiver, filter, null, handler)
        }
        private fun accepted(value: Boolean) { if(!value) throw ConnectivityRequestRejected("系统拒绝了${plan.switch?.label.orEmpty()}请求") }
        fun prepareTarget() {
            if(plan.switch == ConnectivitySwitch.MOBILE_DATA) {
                subscription = resolveSubscription()
                val service = binder("phone", "com.android.internal.telephony.ITelephony") as IInterface
                key = "$user:mobile_data:$subscription:${System.identityHashCode(service.asBinder())}"
                watchSubscription()
            }
            if(plan.switch == ConnectivitySwitch.TORCH) {
                val manager = context.getSystemService(CameraManager::class.java) ?: throw CapabilityUnavailable("相机服务不可用")
                camera = manager
                cameraId = manager.cameraIdList.firstOrNull { id -> manager.getCameraCharacteristics(id).let {
                    it.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true && it.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                } } ?: throw CapabilityUnavailable("没有可用的后置闪光灯")
                key = "$user:torch:$cameraId:${System.identityHashCode(manager)}"
            }
        }
        private fun prepare(read: Boolean) {
            when(plan.switch) {
                ConnectivitySwitch.LOCATION -> location(read)
                ConnectivitySwitch.BLUETOOTH -> bluetoothSwitch(read)
                ConnectivitySwitch.WIFI -> wifiSwitch(read)
                ConnectivitySwitch.MOBILE_DATA -> mobileData(read)
                ConnectivitySwitch.AIRPLANE -> airplane(read)
                ConnectivitySwitch.TORCH -> torch(read)
                ConnectivitySwitch.HOTSPOT -> hotspot(read)
                null -> { check(read); when(plan.provider) {
                    ConnectivityCapabilities.WIFI_CONNECTION -> wifiConnection()
                    ConnectivityCapabilities.BLUETOOTH_CONNECTION -> bluetoothPeers()
                    else -> defaultNetwork()
                } }
            }
        }
        override fun prepareWrite() {
            resources = writeResources
            if(restrictions.isNotEmpty()) policy = context.getSystemService(UserManager::class.java) ?: throw CapabilityUnavailable("用户策略不可读取")
            prepare(false)
        }
        override fun releaseWrite() {
            writer = null; policy = null
            release(writeResources)
        }
        override fun start(publish: (ConnectivitySnapshot) -> Unit) {
            resources = readResources
            synchronized(readGate) { readLife.incrementAndGet();check(callback.compareAndSet(null,publish)) }
            prepare(true)
            register?.invoke()
            emitRead(epoch.get())
        }
        override fun stopRead() {
            synchronized(readGate) { readLife.incrementAndGet(); epoch.incrementAndGet(); callback.set(null) }
            reader = null; register = null
            release(readResources)
        }
        override fun write(enabled: Boolean) {
            if(!alive.get()) throw CapabilityUnavailable("系统服务已失效，请重新执行")
            if(restrictions.any { policy!!.hasUserRestriction(it) }) throw ConnectivityRequestRejected("当前用户策略禁止更改${plan.switch?.label.orEmpty()}")
            requireNotNull(writer).invoke(enabled)
        }
        private fun location(read: Boolean) {
            val route = select({
                val owner = "android.location.ILocationManager"
                val service = binder("location", owner)
                if(read) call(bind(handle(owner, service, "isLocationEnabledForUser", int), 0, user), bool)
                else call(bind(handle(owner, service, "setLocationEnabledForUser", bool, int), 1, user), void, bool)
            }, {
                val manager = context.getSystemService(LocationManager::class.java) ?: throw CapabilityUnavailable("定位服务不可用")
                val target = UserHandle.getUserHandleForUid(user * 100000)
                if(read) call(bind(handle("android.location.LocationManager", manager, "isLocationEnabledForUser", UserHandle::class.java), 0, target), bool)
                else call(bind(handle("android.location.LocationManager", manager, "setLocationEnabledForUser", bool, UserHandle::class.java), 1, target), void, bool)
            })
            if(read) {
                reader = { ConnectivitySnapshot.Switch(route.bool()) }
                register = { receiver(listOf(LocationManager.MODE_CHANGED_ACTION)) { refresh() } }
            } else writer = { route.voidBool(it) }
        }
        private fun bluetoothSwitch(read: Boolean) {
            val owner = "android.bluetooth.IBluetoothManager"
            if(read) {
                val get = select({ call(handle(owner, binder("bluetooth_manager", owner), "getState"), int) },
                    { call(handle("android.bluetooth.BluetoothAdapter", bluetooth, "getState"), int) })
                reader = { ConnectivitySnapshot.Switch(bluetoothState(get.integer())) }
                register = { receiver(listOf(BluetoothAdapter.ACTION_STATE_CHANGED)) { intent ->
                    emit(ConnectivitySnapshot.Switch(bluetoothState(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1))))
                } }
            } else writer = select({
                val service = binder("bluetooth_manager", owner)
                val route = select({
                    val source = type("android.content.AttributionSource")
                    val attribution = objectCall(handle("android.content.Context", context, "getAttributionSource"), source).value()
                    call(bind(handle(owner, service, "enable", source), 0, attribution), bool) to
                        call(bind(handle(owner, service, "disable", source, bool), 0, attribution, true), bool)
                }, {
                    call(bind(handle(owner, service, "enable", String::class.java), 0, context.hukoriOpPackageName), bool) to
                        call(bind(handle(owner, service, "disable", String::class.java, bool), 0, context.hukoriOpPackageName, true), bool)
                })
                val write: (Boolean) -> Unit = { accepted(if(it) route.first.bool() else route.second.bool()) }; write
            }, { val adapter = bluetooth; { enabled: Boolean -> accepted(if(enabled) adapter.enable() else adapter.disable()) } })
        }
        private fun wifiSwitch(read: Boolean) {
            val route = select({
                val owner = "android.net.wifi.IWifiManager"
                val service = binder("wifi", owner)
                if(read) call(handle(owner, service, "getWifiEnabledState"), int)
                else call(bind(handle(owner, service, "setWifiEnabled", String::class.java, bool), 0, context.hukoriOpPackageName), bool, bool)
            }, { null })
            val manager = if(route == null) wifi else null
            if(read) {
                reader = { ConnectivitySnapshot.Switch(wifiState(route?.integer() ?: requireNotNull(manager).wifiState)) }
                register = { receiver(listOf(WifiManager.WIFI_STATE_CHANGED_ACTION)) { intent ->
                    emit(ConnectivitySnapshot.Switch(wifiState(intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, -1))))
                } }
            } else writer = { accepted(route?.boolArg(it) ?: requireNotNull(manager).setWifiEnabled(it)) }
        }
        private fun resolveSubscription(): Int {
            val id = if(plan.sim == ConnectivitySim.DEFAULT) SubscriptionManager.getDefaultDataSubscriptionId()
                else subscriptions.getActiveSubscriptionInfoForSimSlotIndex(plan.slot)?.subscriptionId ?: throw CapabilityUnavailable("指定 SIM 卡槽没有活动订阅")
            if(!hukoriValidSubscriptionId(id) || subscriptions.getActiveSubscriptionInfo(id) == null) throw CapabilityUnavailable("没有有效的上网卡订阅")
            return id
        }
        private val subscriptionDirty = AtomicBoolean()
        private fun mobileData(read: Boolean) {
            val sub = subscription
            val owner = "com.android.internal.telephony.ITelephony"
            val service = binder("phone", owner)
            if(read) {
                val get = select({ call(bind(handle(owner, service, "isDataEnabledForReason", int, int), 0, sub, 0), bool) },
                    { call(bind(handle(owner, service, "isUserDataEnabled", int), 0, sub), bool) })
                reader = { if(subscriptionDirty.get()) throw CapabilityUnavailable("上网卡订阅正在确认"); ConnectivitySnapshot.Switch(get.bool()) }
                val phone = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(sub) ?: throw CapabilityUnavailable("电话服务不可用")
                register = { registerUserData(phone) }
            } else {
                val set = select({ call(bind(bind(handle(owner, service, "setDataEnabledForReason", int, int, bool, String::class.java), 0, sub, 0), 1, context.hukoriOpPackageName), void, bool) }, {
                    select({ call(bind(handle(owner, service, "setDataEnabledForReason", int, int, bool), 0, sub, 0), void, bool) },
                        { call(bind(handle(owner, service, "setUserDataEnabled", int, bool), 0, sub), void, bool) })
                })
                writer = {
                    if(subscriptionDirty.get() || resolveSubscription() != sub) throw ConnectivityRequestRejected("上网卡订阅已变化，请重新执行")
                    set.voidBool(it)
                }
            }
        }
        private fun watchSubscription() {
            val sub = subscription
            // Subscription identity is part of the write binding, including for explicit controls.
            val subQueued = AtomicBoolean()
            val subscriptionRevision = AtomicLong()
            fun validateSubscription() {
                if(!alive.get() || !subQueued.compareAndSet(false, true)) return
                try { scheduler.execute(lane) {
                    val revision = subscriptionRevision.get()
                    try { if(alive.get()) {
                        if(runCatching { resolveSubscription() }.getOrNull() != sub) invalidate(CapabilityUnavailable("上网卡订阅已变化"))
                        else if(revision == subscriptionRevision.get()) {
                            subscriptionDirty.set(false)
                            if(callback.get() != null) refresh()
                        }
                    } } finally {
                        subQueued.set(false)
                        if(revision != subscriptionRevision.get()) validateSubscription()
                    }
                } } catch(t: Throwable) { subQueued.set(false); invalidate(t) }
            }
            fun changed() {
                subscriptionDirty.set(true); subscriptionRevision.incrementAndGet()
                emit(ConnectivitySnapshot.Unavailable("上网卡订阅正在确认")); validateSubscription()
            }
            val listener = if(Looper.myLooper() == handler.looper) SubscriptionListener(::changed) else {
                // API33's public no-arg listener creates a Handler. Construct only this object on
                // the callback looper; registration and all Binder reads stay on the data lane.
                val result = java.util.concurrent.CompletableFuture<SubscriptionListener>()
                check(handler.post { try { result.complete(SubscriptionListener(::changed)) } catch(t: Throwable) { result.completeExceptionally(t) } })
                result.get()
            }
            resources += AutoCloseable { listener.close(); subscriptions.removeOnSubscriptionsChangedListener(listener) }
            val registration = select({
                bind(handle("android.telephony.SubscriptionManager", subscriptions, "addOnSubscriptionsChangedListener", Executor::class.java, SubscriptionManager.OnSubscriptionsChangedListener::class.java), 0, executor, listener)
            }, { bind(handle("android.telephony.SubscriptionManager", subscriptions, "addOnSubscriptionsChangedListener", SubscriptionManager.OnSubscriptionsChangedListener::class.java), 0, listener) })
            call(registration, void).nothing()
            receiver(listOf("android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED", "android.intent.action.SIM_STATE_CHANGED")) { changed() }
        }
        private fun registerUserData(phone: TelephonyManager) {
            val lifetime=readLife.get()
            fun observed(enabled:Boolean) {
                readEvent(lifetime) { if(!subscriptionDirty.get())emit(ConnectivitySnapshot.Switch(enabled)) }
            }
            val route = HukoriTelephonyContracts.callback(TelephonyManager::class.java, ::type)
            if(route != null) {
                val listener = UserDataCallback(::observed)
                readResources += AutoCloseable { listener.close(); HukoriMethodContracts.invoke(route.unregister, phone, listener) }
                HukoriMethodContracts.invoke(route.register, phone, executor, listener)
            } else {
                val flag = PhoneStateListener::class.java.getField("LISTEN_USER_MOBILE_DATA_STATE").also {
                    require(it.type == Integer.TYPE && Modifier.isStatic(it.modifiers))
                }.getInt(null)
                val listen = HukoriMethodContracts.optional(TelephonyManager::class.java, "listen", void, PhoneStateListener::class.java, int)
                    ?: throw NoSuchMethodException("TelephonyManager.listen contract")
                HukoriMethodContracts.optional(PhoneStateListener::class.java, "onUserMobileDataStateChanged", void, bool)
                    ?: throw NoSuchMethodException("PhoneStateListener user data contract")
                val created = java.util.concurrent.CompletableFuture<LegacyUserDataCallback>()
                check(handler.post { try { created.complete(LegacyUserDataCallback(::observed)) } catch(t: Throwable) { created.completeExceptionally(t) } })
                val listener = created.get()
                readResources += AutoCloseable { listener.close(); HukoriMethodContracts.invoke(listen, phone, listener, PhoneStateListener.LISTEN_NONE) }
                HukoriMethodContracts.invoke(listen, phone, listener, flag)
            }
        }
        private fun airplane(read: Boolean) {
            if(read) {
                reader = { ConnectivitySnapshot.Switch(when(Settings.Global.getString(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON)) {
                    "0" -> false; "1" -> true; else -> throw CapabilityUnavailable("飞行模式设置缺失或无效")
                }) }
                register = { receiver(listOf(Intent.ACTION_AIRPLANE_MODE_CHANGED)) { intent ->
                    if(intent.hasExtra("state")) emit(ConnectivitySnapshot.Switch(intent.getBooleanExtra("state", false))) else refresh()
                } }
            } else {
                val write = select({
                    val owner = "android.net.IConnectivityManager"
                    call(handle(owner, binder("connectivity", owner), "setAirplaneMode", bool), void, bool)
                }, { call(handle("android.net.ConnectivityManager", network, "setAirplaneMode", bool), void, bool) })
                writer = { write.voidBool(it) }
            }
        }
        private fun torch(read: Boolean) {
            val manager = requireNotNull(camera); val id = requireNotNull(cameraId)
            val lifetime=readLife.get()
            if(read) register = {
                val listener = TorchCallback(id) { enabled -> readEvent(lifetime) { emit(if(enabled == null) ConnectivitySnapshot.Unavailable("手电筒不可用，可能正被相机占用") else ConnectivitySnapshot.Switch(enabled)) } }
                readResources += AutoCloseable { listener.close(); manager.unregisterTorchCallback(listener) }
                manager.registerTorchCallback(listener, handler)
            } else writer = { manager.setTorchMode(id, it) }
        }
        private fun wifiConnection() {
            val manager = wifi
            val connectivity = network
            reader = {
                val enabled = wifiState(manager.wifiState) ?: throw CapabilityUnavailable("WiFi 正在转换状态")
                if(!enabled) ConnectivitySnapshot.Peers(emptyList()) else {
                    val link = connectivity.getNetworkInfo(ConnectivityManager.TYPE_WIFI) ?: throw CapabilityUnavailable("WiFi 连接状态不可读取")
                    if(!link.isConnected) ConnectivitySnapshot.Peers(emptyList()) else {
                        val info = manager.connectionInfo ?: throw CapabilityUnavailable("WiFi 连接身份不可读取")
                        if(info.networkId < 0) throw CapabilityUnavailable("WiFi 连接正在变化")
                        val address = info.bssid?.takeUnless { it == "02:00:00:00:00:00" || it == "00:00:00:00:00:00" }
                        ConnectivitySnapshot.Peers(listOf(ConnectivitySnapshot.Peer(StateTriggers.ssid(info.ssid), address)))
                    }
                }
            }
            register = { receiver(listOf(WifiManager.NETWORK_STATE_CHANGED_ACTION, WifiManager.WIFI_STATE_CHANGED_ACTION,
                WifiManager.SUPPLICANT_CONNECTION_CHANGE_ACTION)) { refresh() } }
        }
        private fun defaultNetwork() {
            val manager = network
            val lifetime=readLife.get()
            reader = {
                val active = manager.activeNetwork
                if(active == null) ConnectivitySnapshot.Network(false, false, emptySet())
                else {
                    val capabilities = manager.getNetworkCapabilities(active) ?: throw CapabilityUnavailable("默认网络正在切换")
                    if(manager.activeNetwork != active) throw CapabilityUnavailable("默认网络正在切换")
                    networkSnapshot(capabilities)
                }
            }
            register = {
                val listener = NetworkCallback { value -> readEvent(lifetime) { emit(value) } }
                resources += AutoCloseable { listener.close(); manager.unregisterNetworkCallback(listener) }
                manager.registerDefaultNetworkCallback(listener, handler)
            }
        }
        private fun hotspot(read: Boolean) = select({ modernHotspot(read) }, { legacyHotspot(read) })
        private fun modernHotspot(read: Boolean) {
            val owner = "android.net.ITetheringConnector"
            type(owner)
            val connector = binder("tethering", owner)
            if(!read) {
                val builderType = type("android.net.TetheringManager\$TetheringRequest\$Builder")
                val requestType = type("android.net.TetheringManager\$TetheringRequest")
                val parcelType = type("android.net.TetheringRequestParcel")
                val builder = builderType.getConstructor(int).newInstance(0)
                objectCall(bind(handle(builderType.name, builder, "setShouldShowEntitlementUi", bool), 0, false), builderType).value()
                val request = requireNotNull(objectCall(handle(builderType.name, builder, "build"), requestType).value())
                val parcel = requireNotNull(objectCall(handle(requestType.name, request, "getParcel"), parcelType).value())
                val listenerType = type("android.net.IIntResultListener")
                val contract = HukoriTetheringCallback.Contract(listenerType,::type)
                val route = select({
                    val attribution = select({ objectCall(handle("android.content.Context", context, "getAttributionTag"), String::class.java).value() }, { null })
                    call(bind(handle(owner, connector, "startTethering", parcelType, String::class.java, String::class.java, listenerType), 0,
                        parcel, context.hukoriOpPackageName, attribution), void,obj) to
                        call(bind(handle(owner, connector, "stopTethering", int, String::class.java, String::class.java, listenerType), 0,
                            0, context.hukoriOpPackageName, attribution), void,obj)
                }, {
                    call(bind(handle(owner, connector, "startTethering", parcelType, String::class.java, listenerType), 0,
                        parcel, context.hukoriOpPackageName), void,obj) to
                        call(bind(handle(owner, connector, "stopTethering", int, String::class.java, listenerType), 0,
                            0, context.hukoriOpPackageName), void,obj)
                })
                writer = { enabled ->
                    val rejected=AtomicReference<Throwable?>()
                    val listener=HukoriTetheringCallback(contract) { name,value->
                        if(name=="onResult" && value!=0)rejected.set(ConnectivityRequestRejected("系统拒绝热点请求：$value"))
                    }
                    try {
                        if(enabled)route.first.voidObject(listener.proxy) else route.second.voidObject(listener.proxy)
                        rejected.get()?.let { throw it }
                    } finally { listener.close() }
                }
                return
            }
            val getState = call(handle("android.net.wifi.WifiManager", wifi, "getWifiApState"), int)
            val eventType = type("android.net.ITetheringEventCallback")
            val startedType = type("android.net.TetheringCallbackStartedParcel")
            val statesType = type("android.net.TetherStatesParcel")
            val configType = type("android.net.TetheringConfigurationParcel")
            val eventContract = HukoriTetheringCallback.Contract(eventType, ::type)
            val registerEvent = call(bind(handle(owner, connector, "registerTetheringEventCallback", eventType, String::class.java), 1, context.hukoriOpPackageName), void, obj)
            val unregisterEvent = call(bind(handle(owner, connector, "unregisterTetheringEventCallback", eventType, String::class.java), 1, context.hukoriOpPackageName), void, obj)
            val startedConfig = startedType.getField("config").also { require(it.type == configType && !Modifier.isStatic(it.modifiers)) }
            val startedStates = startedType.getField("states").also { require(it.type == statesType && !Modifier.isStatic(it.modifiers)) }
            val tetheredList = statesType.getField("tetheredList")
            require(!Modifier.isStatic(tetheredList.modifiers))
            val strings = tetheredList.type == Array<String>::class.java
            val interfaceType = if(strings) null else type("android.net.TetheringInterface")
            if(!strings) require(tetheredList.type.componentType == interfaceType)
            val interfaceKind = if(strings) null else call(handle(interfaceType!!.name, null, "getType"), int, obj)
            val wifiRegexs = configType.getField("tetherableWifiRegexs").also { require(it.type == Array<String>::class.java && !Modifier.isStatic(it.modifiers)) }
            val stateLock = Any()
            var patterns: List<Regex>? = null
            var interfaces: List<Any>? = null
            var failure: String? = null
            fun configuration(value: Any?) {
                require(configType.isInstance(value))
                val raw = wifiRegexs.get(value) as? Array<*> ?: error("热点接口规则不可读取")
                require(raw.size <= 32 && raw.all { it is String && it.length <= 512 })
                patterns = raw.map { Regex(it as String) }
            }
            fun states(value: Any?) {
                require(statesType.isInstance(value))
                val raw = tetheredList.get(value) as? Array<*> ?: error("热点接口快照不可读取")
                require(raw.size <= 64 && raw.all { if(strings) it is String && it.length <= 512 else interfaceType!!.isInstance(it) })
                interfaces = raw.map { requireNotNull(it) }
            }
            val lifetime = readLife.get()
            register = {
                val event = HukoriTetheringCallback(eventContract) { name, value ->
                    readEvent(lifetime) {
                        var changed = true
                        synchronized(stateLock) {
                            when(name) {
                                "onCallbackStarted" -> { require(startedType.isInstance(value)); configuration(startedConfig.get(value)); states(startedStates.get(value)); failure = null }
                                "onConfigurationChanged" -> configuration(value)
                                "onTetherStatesChanged" -> { states(value); failure = null }
                                "onCallbackStopped" -> failure = "热点状态订阅已停止：$value"
                                "failure" -> failure = "热点状态回调无效：${(value as? Throwable)?.message.orEmpty()}"
                                else -> changed = false
                            }
                        }
                        if(changed) refresh()
                    }
                }
                readResources += AutoCloseable { event.close(); unregisterEvent.voidObject(event.proxy) }
                registerEvent.voidObject(event.proxy)
                receiver(listOf("android.net.wifi.WIFI_AP_STATE_CHANGED")) { refresh() }
            }
            reader = { hotspotSnapshot(getState.integer()) {
                synchronized(stateLock) {
                    failure?.let { throw CapabilityUnavailable(it) }
                    val current = interfaces ?: throw CapabilityUnavailable("热点网络共享状态尚未就绪")
                    if(strings) {
                        val rules = patterns ?: throw CapabilityUnavailable("热点接口规则尚未就绪")
                        current.any { name -> rules.any { it.matches(name as String) } }
                    } else current.any { interfaceKind!!.intObject(it) == 0 }
                }
            } }
        }
        private fun legacyHotspot(read: Boolean) {
            val owner = "android.net.IConnectivityManager"
            val connector = binder("connectivity", owner)
            if(!read) {
                val start = call(bind(bind(handle(owner, connector, "startTethering", int, ResultReceiver::class.java, bool, String::class.java), 0,0),1,
                    false, context.hukoriOpPackageName), void,obj)
                val stop = call(bind(handle(owner, connector, "stopTethering", int, String::class.java), 0, 0, context.hukoriOpPackageName), void)
                writer = { enabled ->
                    if(!enabled)stop.nothing() else {
                        val rejected=AtomicReference<Throwable?>()
                        val receiver=LegacyTetheringResult { code->if(code!=0)rejected.set(ConnectivityRequestRejected("系统拒绝热点请求：$code")) }
                        try { start.voidObject(receiver);rejected.get()?.let { throw it } } finally { receiver.close() }
                    }
                }
            } else {
                val getState = call(handle("android.net.wifi.WifiManager", wifi, "getWifiApState"), int)
                val getInterfaces = objectCall(handle(owner, connector, "getTetheredIfaces"), Array<String>::class.java)
                val getRegexs = objectCall(handle(owner, connector, "getTetherableWifiRegexs"), Array<String>::class.java)
                reader = { hotspotSnapshot(getState.integer()) {
                    val raw = getInterfaces.value() as? Array<*> ?: throw CapabilityUnavailable("热点接口快照不可读取")
                    val regexs = getRegexs.value() as? Array<*> ?: throw CapabilityUnavailable("热点接口规则不可读取")
                    require(raw.size <= 64 && raw.all { it is String && it.length <= 512 })
                    require(regexs.size <= 32 && regexs.all { it is String && it.length <= 512 })
                    val rules = regexs.map { Regex(it as String) }
                    raw.any { name -> rules.any { it.matches(name as String) } }
                } }
                register = { receiver(listOf("android.net.conn.TETHER_STATE_CHANGED", "android.net.wifi.WIFI_AP_STATE_CHANGED")) { refresh() } }
            }
        }
        private fun hotspotSnapshot(state: Int, tethered: () -> Boolean): ConnectivitySnapshot = when(state) {
            11 -> ConnectivitySnapshot.Switch(false)
            13 -> ConnectivitySnapshot.Switch(tethered())
            10, 12 -> ConnectivitySnapshot.Switch(null)
            else -> throw CapabilityUnavailable("热点状态不可用")
        }
        private fun bluetoothPeers() {
            val adapter = bluetooth
            val lifetime = readLife.get()
            fun active() = alive.get() && lifetime == readLife.get()
            val alias = select({ objectCall(handle("android.bluetooth.BluetoothDevice", null, "getAlias"), String::class.java, obj) }, { null })
            fun deviceName(device: BluetoothDevice) = ((alias?.objectArg(device) as? String) ?: device.name)?.takeIf { it.length <= 256 }
            val tracker = BluetoothPeerSnapshots()
            val refreshDevices = AtomicBoolean()
            var queries: BluetoothQueries? = null // only the isolated Bluetooth peer lane
            fun query(): BluetoothQueries = queries ?: BluetoothQueries(context, ::watch).also { queries = it }
            readResources += AutoCloseable { queries?.close(); queries = null }
            fun publish() {
                val failure = tracker.budgetFailure()
                readEvent(lifetime) {
                    if(failure!=null)invalidate(CapabilityUnavailable(failure)) else tracker.snapshot()?.let(::emit)
                }
            }
            fun refreshDevices() {
                if(!active() || !refreshDevices.compareAndSet(false, true)) return
                try { scheduler.execute(lane) {
                    try {
                        val deadline = System.nanoTime() + 15_000_000_000L
                        tracker.takeRefresh().forEach { ticket ->
                            if(System.nanoTime() >= deadline) { invalidate(DeadlineExceeded()); return@execute }
                            if(active()) try {
                                val device = adapter.getRemoteDevice(ticket.address)
                                tracker.resolve(ticket, BluetoothPeerSnapshots.Device(ticket.address, deviceName(device),
                                    device.bondState == BluetoothDevice.BOND_BONDED, query().connected(device)))
                            } catch(_: Throwable) { tracker.failed(ticket) }
                        }
                        publish()
                    } finally { refreshDevices.set(false); if(tracker.hasRefresh()) refreshDevices() }
                } } catch(t: Throwable) { refreshDevices.set(false); invalidate(t) }
            }
            fun baseline(generation: Long) {
                if(!active()) return
                try {
                    val deadline = System.nanoTime() + 15_000_000_000L
                    val devices = query().paired()
                    require(devices.size <= 256) { "已配对设备超过查询预算" }
                    val state = devices.map { device ->
                        if(!active() || !tracker.current(generation)) throw java.util.concurrent.CancellationException()
                        if(System.nanoTime() >= deadline) throw DeadlineExceeded()
                        BluetoothPeerSnapshots.Device(device.address, deviceName(device), true, query().connected(device))
                    }
                    if(tracker.seed(generation, state)) { publish(); refreshDevices() }
                } catch(t: Throwable) { if(active() && tracker.current(generation)) invalidate(CapabilityUnavailable(t.message ?: "蓝牙连接初始化失败", t)) }
            }
            val baselineQueued = AtomicBoolean()
            val requestedEpoch = AtomicLong()
            fun queueBaseline() {
                if(!active() || !baselineQueued.compareAndSet(false, true)) return
                try { scheduler.execute(lane) {
                    val generation = requestedEpoch.get()
                    try { queries?.close(); queries = null; baseline(generation) } finally {
                        baselineQueued.set(false)
                        if(active() && generation != requestedEpoch.get() && tracker.current(requestedEpoch.get())) queueBaseline()
                    }
                } } catch(t: Throwable) { baselineQueued.set(false); invalidate(t) }
            }
            register = {
                val generation = tracker.begin()
                receiver(listOf(BluetoothAdapter.ACTION_STATE_CHANGED, BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_ACL_DISCONNECTED,
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED, BluetoothDevice.ACTION_NAME_CHANGED, "android.bluetooth.device.action.ALIAS_CHANGED")) { intent ->
                    if(intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                        when(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                            BluetoothAdapter.STATE_OFF -> { tracker.off(); publish() }
                            BluetoothAdapter.STATE_ON -> {
                                val next = tracker.begin()
                                emit(ConnectivitySnapshot.Unavailable("蓝牙连接正在初始化"))
                                requestedEpoch.set(next); queueBaseline()
                            }
                            else -> { tracker.begin(); emit(ConnectivitySnapshot.Unavailable("蓝牙正在转换状态")) }
                        }
                    } else {
                        val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                        if(device != null) {
                            val address = device.address
                            val transport = intent.getIntExtra("android.bluetooth.device.extra.TRANSPORT", 0)
                            val event = when(intent.action) {
                                BluetoothDevice.ACTION_ACL_CONNECTED -> BluetoothPeerSnapshots.Event.Connected(address, transport)
                                BluetoothDevice.ACTION_ACL_DISCONNECTED -> BluetoothPeerSnapshots.Event.Disconnected(address, transport)
                                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> when(intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)) {
                                    BluetoothDevice.BOND_BONDED -> BluetoothPeerSnapshots.Event.Bond(address, true)
                                    BluetoothDevice.BOND_NONE, BluetoothDevice.BOND_BONDING -> BluetoothPeerSnapshots.Event.Bond(address, false)
                                    else -> throw CapabilityUnavailable("蓝牙配对通知缺少有效状态")
                                }
                                else -> BluetoothPeerSnapshots.Event.Name(address)
                            }
                            tracker.event(event); publish(); refreshDevices()
                        }
                    }
                }
                val initialState = adapter.state
                if(tracker.current(generation)) when(initialState) {
                    BluetoothAdapter.STATE_ON -> baseline(generation)
                    BluetoothAdapter.STATE_OFF -> { tracker.off(); publish() }
                    else -> emit(ConnectivitySnapshot.Unavailable("蓝牙正在转换状态"))
                }
            }
        }
        private fun release(owned: MutableList<AutoCloseable>) {
            var failure: Throwable? = null
            owned.asReversed().toList().forEach { resource ->
                try { resource.close(); owned.remove(resource) }
                catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) }
            }
            failure?.let { throw it }
        }
        override fun close() {
            synchronized(readGate) { alive.set(false); readLife.incrementAndGet();epoch.incrementAndGet();callback.set(null) }
            var failure: Throwable? = null
            for(owned in listOf(readResources, writeResources, sharedResources)) try { release(owned) }
                catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) }
            reader = null; writer = null; register = null; policy = null
            if(failure == null) { services.clear(); camera = null }
            failure?.let { throw it }
        }
    }

    /** Full reader families are selected before registering death; no partially lost owner. */
    private inner class BluetoothQueries(context: Context, watch: (IBinder) -> AutoCloseable) : AutoCloseable {
        private val owner = "android.bluetooth.IBluetooth"
        private val service = objectCall(staticHandle("android.bluetooth.BluetoothDevice", "getService"), type(owner)).value()
            ?: throw CapabilityUnavailable("蓝牙服务连接尚未就绪")
        private val api = type(owner)
        private val route = HukoriBluetoothContracts.select(api, BluetoothDevice::class.java, ::type)
        private val pairedCall: ConnectivityCalls
        private val connectedCall: ConnectivityCalls
        private val newReceiver: ConnectivityCalls?
        private val await: ConnectivityCalls?
        private val value: ConnectivityCalls?
        private val death: AutoCloseable
        init {
            val lookup = MethodHandles.lookup()
            var paired = lookup.unreflect(route.paired).bindTo(service)
            var connected = lookup.unreflect(route.connected).bindTo(service)
            if(route.attribution) {
                val attribution = objectCall(handle("android.content.Context", context, "getAttributionSource"), type("android.content.AttributionSource")).value()
                paired = bind(paired, 0, attribution); connected = bind(connected, 1, attribution)
            }
            if(route.receiver != null) {
                pairedCall = call(paired, void, obj); connectedCall = call(connected, void, obj, obj)
                newReceiver = call(lookup.unreflect(route.receiver), obj)
                await = call(bind(lookup.unreflect(route.await!!), 1, Duration.ofSeconds(3)), obj, obj)
                value = call(bind(lookup.unreflect(route.value!!), 1, null), obj, obj)
            } else {
                pairedCall = call(paired, obj); connectedCall = call(connected, int, obj)
                newReceiver = null; await = null; value = null
            }
            death = watch((service as IInterface).asBinder())
        }
        override fun close() = death.close()
        private fun reply(submit: (Any) -> Unit): Any {
            val receiver = newReceiver!!.value() ?: throw CapabilityUnavailable("蓝牙结果接收器不可用")
            submit(receiver)
            return value!!.objectArg(await!!.objectArg(receiver)) ?: throw CapabilityUnavailable("蓝牙查询没有有效结果")
        }
        fun paired(): List<BluetoothDevice> {
            val raw = if(newReceiver == null) pairedCall.value() else reply { pairedCall.voidObject(it) }
            val values = when(raw) { is Collection<*> -> raw.toList(); is Array<*> -> raw.toList(); else -> throw CapabilityUnavailable("已配对设备列表不可读取") }
            require(values.size <= 256 && values.all { it is BluetoothDevice }) { "已配对设备列表类型或预算无效" }
            return values.map { it as BluetoothDevice }
        }
        fun connected(device: BluetoothDevice): Boolean {
            val state = if(newReceiver == null) connectedCall.intObject(device) else reply { connectedCall.voidObjects(device, it) } as Int
            require(state >= 0) { "蓝牙连接状态未知" }
            return state != 0
        }
    }
    private class ConnectivityReceiver(event: (Intent) -> Unit) : BroadcastReceiver(), AutoCloseable {
        private val event = AtomicReference<((Intent) -> Unit)?>(event)
        override fun onReceive(context: Context, intent: Intent) { event.get()?.invoke(intent) }
        override fun close() { event.set(null) }
    }
    private class TorchCallback(private val id: String, event: (Boolean?) -> Unit) : CameraManager.TorchCallback(), AutoCloseable {
        private val event = AtomicReference<((Boolean?) -> Unit)?>(event)
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) { if(cameraId == id) event.get()?.invoke(enabled) }
        override fun onTorchModeUnavailable(cameraId: String) { if(cameraId == id) event.get()?.invoke(null) }
        override fun close() { event.set(null) }
    }
    private class SubscriptionListener(event: () -> Unit) : SubscriptionManager.OnSubscriptionsChangedListener(), AutoCloseable {
        private val event = AtomicReference<(() -> Unit)?>(event)
        override fun onSubscriptionsChanged() { event.get()?.invoke() }
        override fun close() { event.set(null) }
    }
    private class LegacyUserDataCallback(event: (Boolean) -> Unit) : PhoneStateListener(), AutoCloseable {
        private val event = AtomicReference<((Boolean) -> Unit)?>(event)
        override fun onUserMobileDataStateChanged(enabled: Boolean) { event.get()?.invoke(enabled) }
        override fun close() { event.set(null) }
    }
    // Only constructed after HukoriTelephonyContracts validates the actual callback class and both methods.
    @android.annotation.SuppressLint("NewApi")
    private class UserDataCallback(event: (Boolean) -> Unit) : TelephonyCallback(), TelephonyCallback.UserMobileDataStateListener, AutoCloseable {
        private val event = AtomicReference<((Boolean) -> Unit)?>(event)
        override fun onUserMobileDataStateChanged(enabled: Boolean) { event.get()?.invoke(enabled) }
        override fun close() { event.set(null) }
    }
    private class NetworkCallback(event: (ConnectivitySnapshot) -> Unit) : ConnectivityManager.NetworkCallback(), AutoCloseable {
        private val event = AtomicReference<((ConnectivitySnapshot) -> Unit)?>(event)
        private var current: Network? = null
        override fun onAvailable(network: Network) { current = network; event.get()?.invoke(ConnectivitySnapshot.Unavailable("默认网络正在切换")) }
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) { if(current == network) event.get()?.invoke(networkSnapshot(capabilities)) }
        override fun onLost(network: Network) { if(current == network) { current = null; event.get()?.invoke(ConnectivitySnapshot.Network(false, false, emptySet())) } }
        override fun close() { event.set(null); current = null }
    }
    private class LegacyTetheringResult(event:(Int)->Unit):ResultReceiver(null),AutoCloseable {
        private val event=AtomicReference<((Int)->Unit)?>(event)
        override fun onReceiveResult(resultCode:Int,resultData:Bundle?) { event.get()?.invoke(resultCode) }
        override fun close() { event.set(null) }
    }
    companion object {
        private fun bluetoothState(value: Int): Boolean? = when(value) { 12 -> true; 10, 14, 15, 16 -> false; 11, 13 -> null; else -> throw CapabilityUnavailable("未知蓝牙状态") }
        private fun wifiState(value: Int): Boolean? = when(value) { 3 -> true; 1 -> false; 0, 2 -> null; else -> throw CapabilityUnavailable("WiFi 状态不可用") }
        private fun networkSnapshot(caps: NetworkCapabilities): ConnectivitySnapshot.Network {
            val types = if(caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) setOf(DefaultNetworkType.VPN) else buildSet {
                if(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) add(DefaultNetworkType.WIFI)
                if(caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) add(DefaultNetworkType.MOBILE)
                if(caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) add(DefaultNetworkType.ETHERNET)
                if(isEmpty()) add(DefaultNetworkType.OTHER)
            }
            return ConnectivitySnapshot.Network(true, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), types)
        }
    }
}
