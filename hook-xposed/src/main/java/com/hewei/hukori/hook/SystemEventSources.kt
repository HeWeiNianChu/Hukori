package com.hewei.hukori.hook

import android.content.Context
import android.content.Intent
import android.os.Build
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.TriggerRouter
import kotlinx.serialization.json.*
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicLong

/** Sources validate their own contracts; callbacks never change the original invocation. */
internal class SystemEventSources(private val process: String, private val loader: ClassLoader,
    private val context: Context?, private val user: () -> Int, private val interests: () -> TriggerRouter.Plan,
    private val install: (Method, String, Observer) -> AutoCloseable,
    private val screens: ScreenEventSources?, private val emit: (TriggerEvent, Long) -> Unit, private val problem: (String, String?) -> Unit,
    private val waitStates: WaitStateBus? = null, private val acceptsApplicationUser: (Int, String) -> Boolean = { id, _ -> id == user() },
    private val installBroadcast: ((Method, String, BroadcastHookCallback.Observer) -> AutoCloseable)? = null,
    private val callbackGate: com.hewei.hukori.ipc.GenerationGate = com.hewei.hukori.ipc.GenerationGate(),
    private val clipboardHistory: SystemClipboardHistoryService? = null): AutoCloseable {
    companion object {
        fun requiredSources(providers: Set<String>, highBroadcast: Boolean): Set<String> =
            (providers - Providers.HOOK - Providers.BROADCAST).flatMap { when (it) {
                in ApplicationTriggers.ids -> ApplicationEventSources.dependencies(it)
                in StateTriggers.ids -> SystemStateSources.dependencies(it)
                in DeviceTriggers.ids -> DeviceEventSources.dependencies(it)
                else -> setOf(it)
            } }.toSet() + if (highBroadcast) setOf(Providers.BROADCAST) else emptySet()
    }
    interface Observer {
        fun before(receiver: Any?, args: Array<Any?>): Any? = null
        fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {}
        fun cancelled(state: Any?) {}
    }
    private val registeredBroadcasts = context?.let { RegisteredBroadcastSource(it, user, interests, emit, problem, callbackGate) }
    private fun broadcastProblem(message: String?) = problem(BroadcastTriggers.sourceKey(BroadcastMode.PRIVILEGED), message)
    private fun sourceProblem(id: String, message: String?) =
        if (id == Providers.BROADCAST) broadcastProblem(message) else problem(id, message)
    private val handles = HashMap<String, SourceResources>()
    private val directScope = SourceEventScope(user, { interests().revision })
    private val sequence = AtomicLong()
    private val session = java.util.UUID.randomUUID().toString()
    private val methods = SystemSourceMethods(loader)
    @Volatile private var requested = emptySet<String>()
    private val sourceProblems = HashMap<String, String>()
    private val retired = ArrayList<Pair<String, SourceResources>>()
    private val dependencyFailures = HashSet<String>()
    private fun retire(id: String) {
        val resources = handles.remove(id) ?: return
        try { resources.close() }
        catch (failure: Throwable) { retired += id to resources; sourceProblem(id, "来源释放失败：${failure.javaClass.simpleName}") }
    }
    private fun retryRetired() {
        val pending = retired.toList(); retired.clear()
        pending.forEach { (id, resources) ->
            try { resources.close() }
            catch (failure: Throwable) { retired += id to resources; sourceProblem(id, "来源释放失败：${failure.javaClass.simpleName}") }
        }
    }
    private fun newStates() = SystemStateSources(context, loader, user, { interests().revision },
        { id, values, capturedNanos, revision, sourceUser -> publish(id, sourceUser, values, capturedNanos = capturedNanos, revision = revision) }, problem)
    private fun newDevices() = DeviceEventSources(loader, user, { interests().revision },
        { id, sourceUser, values, truncated, nanos, revision -> publish(id, sourceUser, values, truncated, nanos, revision) }, problem, waitStates, clipboardHistory)
    private fun newApplications() = ApplicationEventSources(loader, context, user, { interests().revision },
        { id, sourceUser, values, truncated, nanos, revision -> publish(id, sourceUser, values, truncated, nanos, revision) }, problem, acceptsApplicationUser)
    private val privacy = PrivacyEventSources(loader, user, { interests().revision },
        { sourceUser, values, nanos, revision -> publish(ApplicationTriggers.PRIVACY, sourceUser, values, capturedNanos = nanos, revision = revision) }, problem, { id -> acceptsApplicationUser(id, ApplicationTriggers.PRIVACY) })
    private var applications = newApplications()
    private var states = newStates()
    private var devices = newDevices()
    fun userChanged() {
        directScope.invalidate()
        runCatching { registeredBroadcasts?.close() }.onFailure { failure ->
            problem(BroadcastTriggers.sourceKey(BroadcastMode.RECEIVER), "旧用户广播释放失败：${failure.javaClass.simpleName}")
        }
        (handles.keys - Providers.BROADCAST).toList().forEach(::retire)
        fun reset(ids: Set<String>, close: () -> Unit, replace: () -> Unit = {}) {
            try { close(); replace() }
            catch (failure: Throwable) { ids.forEach { problem(it, "旧用户来源释放失败：${failure.javaClass.simpleName}") } }
        }
        reset(setOf(ApplicationTriggers.PRIVACY), privacy::close)
        reset(StateTriggers.ids, states::close) { states = newStates() }
        reset(DeviceTriggers.ids, devices::close) { devices = newDevices() }
        reset(ApplicationTriggers.ids, applications::close) { applications = newApplications() }
        screens?.userChanged()
    }
    fun bootCompleted(bootId: String, capturedNanos: Long) {
        if (DeviceTriggers.BOOT in requested && DeviceTriggers.BOOT in handles)
            publish(DeviceTriggers.BOOT, user(), mapOf("bootId" to JsonPrimitive(bootId)), capturedNanos = capturedNanos)
    }
    fun update(providers: Set<String>) {
        retryRetired()
        (requested - providers).forEach { id -> if (retired.none { it.first == id }) sourceProblem(id, null); dependencyFailures.remove(id) }
        requested = providers
        fun prepare(ids: Set<String>, action: () -> Unit): Boolean = try { action(); true }
            catch (failure: Throwable) {
                ids.forEach { problem(it, "来源准备失败：${failure.message ?: failure.javaClass.simpleName}") }; false
            }
        val sourceProviders = if (clipboardHistory?.capturing() == true) providers + DeviceTriggers.CLIPBOARD else providers
        val applicationsPrepared = prepare(providers.intersect(ApplicationTriggers.ids)) {
            if (applications.needsReset || applications.needsRestart(sourceProviders - ApplicationTriggers.PRIVACY)) {
                handles.keys.filter { it in ApplicationTriggers.ids && it != ApplicationTriggers.PRIVACY }.toList().forEach(::retire)
                applications.close(); applications = newApplications()
            }
            applications.configure(sourceProviders - ApplicationTriggers.PRIVACY)
        }
        val statesPrepared = prepare(providers.intersect(StateTriggers.ids)) { states.configure(providers) }
        val devicesPrepared = prepare(providers.intersect(DeviceTriggers.ids)) { devices.configure(providers) }
        prepare(setOf(BroadcastTriggers.sourceKey(BroadcastMode.RECEIVER))) {
            if (registeredBroadcasts == null && interests().broadcasts.receiverRows.isNotEmpty()) error("普通广播需要系统用户上下文")
            registeredBroadcasts?.update()
        }
        val wanted = requiredSources(sourceProviders, interests().broadcasts.needsHighSource)
        fun report(id: String, message: String?) {
            if (message == null) sourceProblems.remove(id) else sourceProblems[id] = message
            if (id == Providers.BROADCAST) broadcastProblem(message) else if (id in requested) problem(id, message)
        }
        (handles.keys - wanted).toList().forEach { id -> retire(id); if (retired.none { it.first == id }) sourceProblem(id, null) }
        wanted.sortedBy { if (it == Providers.BROADCAST) 0 else if (it == ApplicationTriggers.PROCESS) 1 else 2 }.forEach { id -> if (id !in handles) {
            val resources = SourceResources()
            val installed = resources.handles
            fun observe(method: Method, observer: Observer): AutoCloseable {
                val captured = if (id in setOf(Providers.AUTHENTICATION, Providers.CREDENTIAL, Providers.SETTING)) directScope.observer(observer) else observer
                return install(method, id, resources.observer(captured))
            }
            try {
                check(retired.none { it.first == id }) { "旧来源尚未完全释放：$id" }
                if (id in ApplicationTriggers.ids) {
                    check(applicationsPrepared || id == ApplicationTriggers.PRIVACY) { "应用来源尚未准备就绪" }
                    val missingDependencies = (ApplicationEventSources.dependencies(id) - id) - handles.keys
                    check(missingDependencies.isEmpty()) { missingDependencies.joinToString("；") { sourceProblems[it] ?: "应用依赖来源尚未安装：$it" } }
                }
                require(id in Providers.triggers) { "触发来源未安装：$id" }
                check(id !in StateTriggers.ids || statesPrepared) { "状态来源尚未准备就绪" }
                check(id !in DeviceTriggers.ids || devicesPrepared) { "设备来源尚未准备就绪" }
                when (id) {
                    Providers.AUTHENTICATION -> if (process == "com.android.systemui") credentials(installed, ::observe) else biometrics(installed, ::observe)
                    Providers.CREDENTIAL -> credentialChanges(installed, ::observe)
                    Providers.BROADCAST -> broadcasts(resources)
                    Providers.SETTING -> settings(installed, ::observe)
                    in ScreenTriggers.ids -> requireNotNull(screens) { "屏幕事件来源不可用" }.install(id, installed) { method, observer -> observe(method, observer) }
                    ApplicationTriggers.PRIVACY -> privacy.install(installed) { method, observer -> observe(method, observer) }
                    in ApplicationTriggers.ids -> applications.install(id, installed) { method, observer -> observe(method, observer) }
                    in DeviceTriggers.ids -> devices.install(id, installed) { method, observer -> observe(method, observer) }
                    else -> states.install(id, installed) { method, observer -> observe(method, observer) }
                }
                handles[id] = resources; report(id, null)
            } catch (e: Throwable) {
                try { resources.close() } catch (cleanup: Throwable) { e.addSuppressed(cleanup); retired += id to resources }
                report(id, e.message ?: e.javaClass.simpleName)
            }
        } }
        providers.intersect(StateTriggers.ids).forEach { id ->
            if (!statesPrepared) return@forEach // Preserve preparation failures even with retained hooks.
            val missing = SystemStateSources.dependencies(id) - handles.keys
            if (missing.isNotEmpty()) { dependencyFailures += id; problem(id, missing.joinToString("；") { sourceProblems[it] ?: "状态来源尚未安装：$it" }) }
            else if (dependencyFailures.remove(id)) problem(id, null)
        }
        providers.intersect(DeviceTriggers.ids).forEach { id ->
            if (!devicesPrepared) return@forEach
            val missing = DeviceEventSources.dependencies(id) - handles.keys
            problem(id, if (missing.isEmpty()) null else missing.joinToString("；") { sourceProblems[it] ?: "设备来源尚未安装：$it" })
        }
        providers.intersect(ApplicationTriggers.ids).forEach { id ->
            if (id != ApplicationTriggers.PRIVACY && !applicationsPrepared) return@forEach
            val missing = ApplicationEventSources.dependencies(id) - handles.keys
            // A baseline/queue failure can arrive before this update completes. Keep that fault visible.
            problem(id, if (missing.isEmpty()) applications.failure(id) else missing.joinToString("；") { sourceProblems[it] ?: "应用事件来源尚未安装：$it" })
        }
        prepare(setOf(ApplicationTriggers.PRIVACY).intersect(providers)) { privacy.refresh() }
        val availableStates = providers.intersect(StateTriggers.ids).filter { handles.keys.containsAll(SystemStateSources.dependencies(it)) }.toSet()
        val availableDevices = providers.intersect(DeviceTriggers.ids).filter { handles.keys.containsAll(DeviceEventSources.dependencies(it)) }.toSet()
        if (statesPrepared && prepare(availableStates) { states.configure(availableStates) }) states.initialize(availableStates, handles.keys.toSet())
        if (devicesPrepared) prepare(availableDevices) { devices.configure(availableDevices) }
        screens?.update()
    }
    private fun method(className: String, name: String, vararg parameters: String, classLoader: ClassLoader = loader): Method {
        fun type(name: String): Class<*> = when(name) {
            "int" -> Int::class.javaPrimitiveType!!; "long" -> Long::class.javaPrimitiveType!!; "boolean" -> Boolean::class.javaPrimitiveType!!
            else -> Class.forName(name, false, classLoader)
        }
        return Class.forName(className, false, classLoader).getDeclaredMethod(name, *parameters.map(::type).toTypedArray()).apply { isAccessible = true }
    }
    private fun add(list: MutableList<AutoCloseable>, observe: (Method, Observer) -> AutoCloseable, method: Method, observer: Observer) { list += observe(method,observer) }
    private fun publish(provider: String, userId: Int, values: Map<String, JsonElement>, truncated: Boolean = false, capturedNanos: Long = System.nanoTime(), revision: Long = interests().revision) {
        if(userId != user() && (provider !in ApplicationTriggers.ids || !acceptsApplicationUser(userId, provider))) return
        emit(TriggerEvent(id = "$session:${sequence.incrementAndGet()}", provider = provider, userId = userId, values = values, truncated = truncated, capturedNanos = capturedNanos), revision)
    }
    private fun publishDirect(provider: String, userId: Int, values: Map<String, JsonElement>) {
        val stamp = directScope.activeOrCapture()
        if (directScope.owns(stamp)) publish(provider, userId, values, capturedNanos = stamp.nanos, revision = stamp.revision)
    }
    private fun classOrNull(name: String): Class<*>? = try { Class.forName(name, false, loader) }
        catch (_: ClassNotFoundException) { null }

    private data class AuthenticationCapture(val user: Int, val method: String, val success: Boolean)
    private fun publishAuthentication(capture: AuthenticationCapture) = publishDirect(Providers.AUTHENTICATION, capture.user,
        mapOf("method" to JsonPrimitive(capture.method), "result" to JsonPrimitive(if (capture.success) "SUCCESS" else "FAILURE")))
    private fun credentials(h: MutableList<AutoCloseable>, observe: (Method, Observer) -> AutoCloseable) {
        val app = Class.forName("android.app.ActivityThread", false, loader).getDeclaredMethod("currentApplication").invoke(null) as? Context
            ?: error("SystemUI 上下文尚未就绪")
        check(app.packageName == "com.android.systemui") { "认证来源进程不符" }
        val info = app.applicationInfo
        val inputs = (listOf(info.sourceDir) + info.splitSourceDirs.orEmpty()).map(::javaFile)
        val layouts = SystemAuthenticationContracts.keyguardLayouts
        val callback = classOrNull("com.android.keyguard.KeyguardSecurityCallback")
        val reports = callback?.declaredMethods.orEmpty().filter { it.name == "reportUnlockAttempt" }
        check(reports.all { it.returnType == Void.TYPE && it.parameterTypes.map(SystemSourceMethods::typeName) in layouts }) {
            "锁屏认证回调签名尚未适配"
        }
        val legacy = listOf("com.android.keyguard.KeyguardSecurityContainerController", "com.android.keyguard.KeyguardSecurityContainer")
            .mapNotNull { name -> classOrNull(name)?.let { outer ->
                methods.resolveOrNull(SystemAuthenticationContracts.keyguard(outer.name), inputs, loader, outer.classLoader)?.let { outer to it }
            } }
        check(legacy.size <= 1) { "ambiguous_method：锁屏认证完成点不唯一" }
        check(legacy.isNotEmpty() || reports.isEmpty()) { "method_not_found：锁屏认证实际完成回调" }
        val scene = classOrNull(SystemAuthenticationContracts.authenticationRepository)?.let { repository ->
            methods.resolveOrNull(SystemAuthenticationContracts.scene, inputs, loader, repository.classLoader)
        }
        check(legacy.isNotEmpty() || scene != null) { "method_not_found：锁屏认证来源" }
        // Scene and legacy UI are separate real entry paths. A removed legacy callback
        // must not make the scene path unavailable. Earlier state-only repositories
        // have no credential entry and must not disable their working legacy callback.
        if (scene != null) sceneCredentials(h, observe, scene)
        legacy.singleOrNull()?.let { (outer, target) ->
            val fieldName = if (outer.name.endsWith("Controller")) "mCurrentSecurityMode" else "mCurrentSecuritySelection"
            val mode = outer.getDeclaredField(fieldName).apply { isAccessible = true }
            check(mode.type.isEnum) { "锁屏安全模式字段类型不符" }
            val owner = SystemSourceMethods.field(target.declaringClass, "this\$0", outer.name)
            val layout = SystemAuthenticationContracts.layout(target.parameterTypes.map(SystemSourceMethods::typeName))
            add(h, observe, target, object : Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any? {
                    val kind = (mode.get(owner.get(receiver)) as? Enum<*>)?.name?.uppercase(java.util.Locale.ROOT)
                    if (kind !in setOf("PASSWORD", "PIN", "PATTERN")) return null
                    val success = args[layout.success] as Boolean
                    // A positive timeout belongs to the failed attempt which caused lockout.
                    // Extra vendor flags have no assumed duplicate semantics.
                    return AuthenticationCapture(args[0] as Int, requireNotNull(kind), success)
                }
                override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                    if (error == null) (state as? AuthenticationCapture)?.let(::publishAuthentication)
                }
            })
        }
    }
    private fun javaFile(path: String) = java.io.File(path)
    private fun sceneCredentials(h: MutableList<AutoCloseable>, observe: (Method, Observer) -> AutoCloseable, target: Method) {
        val repository = SystemAuthenticationContracts.authenticationRepository
        val cls = target.declaringClass
        val credential = SystemSourceMethods.field(cls, "\$credential", "com.android.internal.widget.LockscreenCredential")
        val owner = SystemSourceMethods.field(cls, "this\$0", repository)
        val type = loader.loadClass("com.android.internal.widget.LockscreenCredential").getMethod("getType")
        check(type.returnType == Int::class.javaPrimitiveType) { "凭据类型访问不符" }
        val selectedUser = method(repository, "getSelectedUserId")
        check(selectedUser.returnType == Int::class.javaPrimitiveType) { "认证用户访问不符" }
        val resultClass = loader.loadClass("com.android.systemui.authentication.shared.model.AuthenticationResultModel")
        val successful = SystemSourceMethods.field(resultClass, "isSuccessful", "boolean")
        val duplicate = try { SystemSourceMethods.field(resultClass, "isDuplicate", "boolean") } catch (_: NoSuchFieldException) { null }
        val resultUser = try { SystemSourceMethods.field(resultClass, "userId", "int") } catch (_: NoSuchFieldException) { null }
        add(h, observe, target, object : Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                val kind = CredentialHistory.modernType(type.invoke(credential.get(receiver)) as Int)?.takeUnless { it == "NONE" } ?: return null
                return (selectedUser.invoke(owner.get(receiver)) as Int) to kind
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || result == null || !resultClass.isInstance(result)) return
                val captured = state as? Pair<*, *> ?: return
                if (duplicate?.getBoolean(result) == true) return
                val userId = resultUser?.getInt(result) ?: captured.first as Int
                publishDirect(Providers.AUTHENTICATION, userId, mapOf("method" to JsonPrimitive(captured.second as String),
                    "result" to JsonPrimitive(if (successful.getBoolean(result)) "SUCCESS" else "FAILURE")))
            }
        })
    }
    private fun biometrics(h: MutableList<AutoCloseable>, observe: (Method, Observer) -> AutoCloseable) {
        val modern = classOrNull("com.android.server.biometrics.sensors.AuthenticationClient") != null
        val auth = if (modern) "com.android.server.biometrics.sensors.AuthenticationClient" else "com.android.server.biometrics.AuthenticationClient"
        val base = if (modern) "com.android.server.biometrics.sensors.BaseClientMonitor" else "com.android.server.biometrics.ClientMonitor"
        val targetUser = method(base, "getTargetUserId")
        check(targetUser.returnType == Int::class.javaPrimitiveType) { "生物识别用户访问不符" }
        val belongsToKeyguard: (Any, String) -> Boolean = if (modern) {
            val isKeyguard = method(auth, "isKeyguard")
            check(isKeyguard.returnType == Boolean::class.javaPrimitiveType) { "生物识别归属访问不符" }
            val predicate: (Any, String) -> Boolean = { receiver, _ -> isKeyguard.invoke(receiver) == true }
            predicate
        } else {
            val owner = method(base, "getOwnerString")
            check(owner.returnType == String::class.java) { "生物识别来源包访问不符" }
            val serviceBase = loader.loadClass("com.android.server.biometrics.BiometricServiceBase")
            val isKeyguard = method(serviceBase.name, "isKeyguard", "java.lang.String")
            check(isKeyguard.returnType == Boolean::class.javaPrimitiveType) { "生物识别归属访问不符" }
            val getService = loader.loadClass("android.os.ServiceManager").getMethod("getService", String::class.java)
            val services = listOf("fingerprint" to "Fingerprint", "face" to "Face").mapNotNull { (name, prefix) ->
                val binder = getService.invoke(null, name) ?: return@mapNotNull null
                val serviceName = "com.android.server.biometrics.$name.${prefix}Service"
                val wrapper = loader.loadClass("$serviceName\$${prefix}ServiceWrapper")
                check(wrapper.isInstance(binder)) { "生物识别服务不在当前进程：$name" }
                val service = SystemSourceMethods.field(wrapper, "this\$0", serviceName).get(binder)
                check(serviceBase.isInstance(service)) { "生物识别服务归属不符：$name" }
                name.uppercase(java.util.Locale.ROOT) to service
            }.toMap()
            check(services.isNotEmpty()) { "生物识别服务不可用" }
            val predicate: (Any, String) -> Boolean = { receiver, kind -> services[kind]?.let { isKeyguard.invoke(it, owner.invoke(receiver)) == true } ?: false }
            predicate
        }
        val callback = methods.service(com.hewei.hukori.discovery.SystemMethodQuery("authentication.biometric/2", auth, "onAuthenticated", if (modern) "void" else "boolean",
            listOf(listOf("android.hardware.biometrics.BiometricAuthenticator\$Identifier", "boolean", "java.util.ArrayList"))))
        add(h, observe, callback, object : Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                receiver ?: return null
                val name = receiver.javaClass.name
                val kind = when { ".fingerprint." in name -> "FINGERPRINT"; ".face." in name -> "FACE"; else -> return null }
                if (!belongsToKeyguard(receiver, kind)) return null
                return AuthenticationCapture(targetUser.invoke(receiver) as Int, kind, args[1] == true)
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error == null) (state as? AuthenticationCapture)?.let(::publishAuthentication)
            }
        })
    }
    private fun credentialChanges(h: MutableList<AutoCloseable>, observe: (Method, Observer) -> AutoCloseable) {
        val ctx = requireNotNull(context)
        val capturedUser = user()
        val history = CredentialHistory()
        h += history
        val baselineVersion = history.baselineVersion()
        fun emitChange(change: CredentialHistory.Change, userId: Int, stamp: SourceEventScope.Stamp) {
            publish(Providers.CREDENTIAL, userId, mapOf("change" to JsonPrimitive(change.change),
                "oldType" to JsonPrimitive(change.old), "newType" to JsonPrimitive(change.next)), capturedNanos = stamp.nanos, revision = stamp.revision)
        }
        val service = loader.loadClass("com.android.server.locksettings.LockSettingsService")
        if (service.declaredMethods.any { it.name in SystemSourceContracts.credentialCommits.map { spec -> spec.name } }) {
            val credential = loader.loadClass("com.android.internal.widget.LockscreenCredential")
            val type = credential.getMethod("getType")
            check(type.returnType == Int::class.javaPrimitiveType) { "凭据类型访问不符" }
            val post = methods.serviceVariant("credential.commit/2", SystemSourceContracts.credentialCommits)
            add(h, observe, post, object : Observer {
                override fun before(receiver: Any?, args: Array<Any?>): Any? {
                    val stamp = directScope.activeOrCapture()
                    val userId = args[1] as Int
                    if (userId != capturedUser || !directScope.owns(stamp)) return null
                    val next = CredentialHistory.modernType(type.invoke(args[0]) as Int) ?: return null
                    val change = history.commit(next) ?: return null
                    if (directScope.mayPublish(stamp)) emitChange(change, userId, stamp)
                    return null
                }
            })
        } else {
            val tracker = CredentialCommitObserver(history, directScope, ::emitChange)
            val credential = classOrNull("com.android.internal.widget.LockscreenCredential")
            val type = credential?.getMethod("getType")
            if (type != null) check(type.returnType == Int::class.javaPrimitiveType) { "凭据类型访问不符" }
            val entries = SystemAuthenticationContracts.credentialEntries
            for (name in listOf("setLockCredential", "setLockCredentialWithToken")) {
                val target = methods.serviceVariant("credential.$name/1", entries.filter { it.method.name == name }.map { it.method })
                val layout = entries.single { it.method.name == name && it.method.parameters == target.parameterTypes.map(SystemSourceMethods::typeName) }
                add(h, observe, target, tracker.entry(layout.user) { args ->
                    if (layout.quality != null) CredentialHistory.legacyType(args[1] as Int, args[layout.quality] as Int)
                    else type?.let { CredentialHistory.modernType(it.invoke(args[0]) as Int) }
                })
            }
            val notify = methods.service(com.hewei.hukori.discovery.SystemMethodQuery("credential.notify/1", service.name, "notifyPasswordChanged", "void", listOf(listOf("int"))))
            add(h, observe, notify, tracker.notification)
        }
        // Install first, then perform one control-thread read. A notification received
        // during this read wins; an unknown previous type never fabricates SET/CHANGE.
        val utils = loader.loadClass("com.android.internal.widget.LockPatternUtils")
        val instance = utils.getConstructor(Context::class.java).newInstance(ctx)
        val quality = utils.getMethod("getKeyguardStoredPasswordQuality", Int::class.javaPrimitiveType).invoke(instance, capturedUser) as Int
        if (capturedUser == user()) history.initialize(baselineVersion, CredentialHistory.quality(quality))
    }
    private data class BroadcastCapture(val revision: Long, val nanos: Long, val user: Int,
        val payload: BroadcastPayload.Capture?, val state: SystemStateSources.Broadcast?)
    private fun broadcasts(resources: SourceResources) {
        val target = methods.serviceVariant("broadcast.accepted/2", SystemSourceContracts.broadcasts.map { it.method })
        val layout = SystemSourceContracts.broadcasts.single { it.method.owner == target.declaringClass.name &&
            it.method.name == target.name && it.method.parameters == target.parameterTypes.map(SystemSourceMethods::typeName) }
        val observer = object : BroadcastHookCallback.Observer {
            override fun before(chain: io.github.libxposed.api.XposedInterface.Chain): Any? {
                val intent = chain.getArg(layout.intent) as? Intent ?: return null
                val action = intent.action ?: return null
                val plan = interests()
                val keys = plan.broadcasts.highKeys(action)
                val stateInterested = states.wantsBroadcast(action)
                if (keys == null && !stateInterested) return null
                val capturedUser = user()
                val targetUser = chain.getArg(layout.user) as Int
                if (targetUser >= 0 && targetUser != capturedUser) return null
                // Only a relevant occurrence may allocate timestamps, state or payloads.
                val stateStamp = if (stateInterested) states.capture() else null
                if (stateStamp != null && (stateStamp.revision != plan.revision || stateStamp.user != capturedUser)) return null
                val nanos = stateStamp?.nanos ?: System.nanoTime()
                val uid = chain.getArg(layout.uid) as Int
                val payload = keys?.let { BroadcastPayload.capture(intent, action, it, BroadcastMode.PRIVILEGED,
                    uid, chain.getArg(1) as? String) }
                val state = stateStamp?.let { states.captureBroadcast(intent, uid, it) }
                return BroadcastCapture(plan.revision, nanos, capturedUser, payload, state)
            }
            override fun after(state: Any, result: Any?, error: Throwable?) {
                val capture = state as BroadcastCapture
                if (error == null && result == 0 && capture.user == user()) {
                    capture.payload?.let { publish(Providers.BROADCAST, capture.user, it.values, it.truncated, capture.nanos, capture.revision) }
                    capture.state?.let(states::broadcast)
                }
            }
        }
        resources.handles += requireNotNull(installBroadcast) { "广播快速观察接口不可用" }(
            target, BroadcastTriggers.sourceKey(BroadcastMode.PRIVILEGED), resources.observer(observer))
    }
    private data class SettingValue(val exists: Boolean, val value: String?)
    private data class SettingCapture(val stamp: SourceEventScope.Stamp, val revision: Long, val nanos: Long, val namespace: String, val user: Int, val values: Map<String, SettingValue>)
    private fun settings(h: MutableList<AutoCloseable>, observe: (Method, Observer) -> AutoCloseable) {
        val client = requireNotNull(context).contentResolver.acquireContentProviderClient("settings") ?: error("设置提供程序不可用")
        val provider = try { requireNotNull(client.localContentProvider) { "设置提供程序不在当前进程" } } finally { client.close() }
        val providerLoader = requireNotNull(provider.javaClass.classLoader)
        val appInfo = requireNotNull(provider.context).applicationInfo
        val inputs = (listOf(appInfo.sourceDir) + appInfo.splitSourceDirs.orEmpty()).map(::javaFile)
        val state = providerLoader.loadClass("com.android.providers.settings.SettingsState")
        val key = state.getDeclaredField("mKey").apply { isAccessible = true }
        val entries = state.getDeclaredField("mSettings").apply { isAccessible = true }
        val setting = providerLoader.loadClass("com.android.providers.settings.SettingsState\$Setting")
        val value = setting.getDeclaredMethod("getValue").apply { isAccessible = true }
        check(key.type == Int::class.javaPrimitiveType || key.type == Long::class.javaPrimitiveType) { "设置键编码类型尚未适配" }
        fun committedMethod(name: String, result: String, vararg args: String) = methods.resolve(
            com.hewei.hukori.discovery.SystemMethodQuery("settings.$name/1", state.name, name, result, listOf(args.toList())), inputs, providerLoader, providerLoader)
        fun committedVariant(name: String, result: String, layouts: List<List<String>>) = methods.resolve(
            com.hewei.hukori.discovery.SystemMethodQuery("settings.$name/2", state.name, name, result, layouts), inputs, providerLoader, providerLoader)
        val nested = ThreadLocal.withInitial { false }
        fun snapshot(receiver: Any?, names: Collection<String>): Map<String, SettingValue> {
            val map = entries.get(receiver) as Map<*, *>
            return names.associateWith { name -> val item = map[name];SettingValue(item != null,if(item == null) null else value.invoke(item) as? String) }
        }
        fun observer(bulk: Boolean) = object: Observer {
            override fun cancelled(state: Any?) { if (state is SettingCapture) nested.remove() }
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                if(nested.get()) return null
                val stamp = directScope.activeOrCapture()
                val capturedNanos = stamp.nanos
                val capturedUser = stamp.user
                val identity = SettingIdentity.local(key.get(receiver) as Number) ?: return null
                val namespace = identity.namespace
                val targetUser = identity.user
                if(namespace != "Global" && targetUser != capturedUser) return null
                val plan = interests()
                if (stamp.revision != plan.revision) return null
                val wanted = plan.settingKeys
                val names = if(bulk) wanted.asSequence().filter { it.startsWith("$namespace:") }.map { it.substringAfter(':') }.toList()
                    else listOfNotNull((args[0] as? String)?.takeIf { "$namespace:$it" in wanted })
                if(names.isEmpty()) return null
                val capture = SettingCapture(stamp,plan.revision,capturedNanos,namespace,capturedUser,snapshot(receiver,names));nested.set(true);return capture
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                val capture = state as? SettingCapture ?: return
                try {
                    val current = snapshot(receiver,capture.values.keys)
                    capture.values.forEach { (name, old) -> val next = current.getValue(name)
                        if(old != next) {
                            if (directScope.mayPublish(capture.stamp) && Providers.SETTING in requested) publish(Providers.SETTING,capture.user,mapOf("namespace" to JsonPrimitive(capture.namespace),"key" to JsonPrimitive(name),
                            "oldExists" to JsonPrimitive(old.exists),"newExists" to JsonPrimitive(next.exists),
                            "oldValue" to (old.value?.let { JsonPrimitive(it.take(2048)) } ?: JsonNull),"newValue" to (next.value?.let { JsonPrimitive(it.take(2048)) } ?: JsonNull)),
                            (old.value?.length ?: 0) > 2048 || (next.value?.length ?: 0) > 2048, capture.nanos, capture.revision)
                        }
                    }
                } finally { nested.remove() }
            }
        }
        val insert = listOf("java.lang.String", "java.lang.String", "java.lang.String", "boolean", "boolean", "java.lang.String")
        add(h,observe,committedVariant("insertSettingLocked", "boolean", listOf(insert, insert + "boolean")),observer(false))
        for(name in listOf("deleteSettingLocked","resetSettingLocked")) add(h,observe,committedMethod(name,"boolean","java.lang.String"),observer(false))
        add(h,observe,committedVariant("removeSettingsForPackageLocked", "void", listOf(
            listOf("java.lang.String"),
            listOf("java.lang.String", "int", "com.android.providers.settings.GenerationRegistry"),
            listOf("java.lang.String", "long", "com.android.providers.settings.GenerationRegistry"))),observer(true))
        // Older SettingsState writes each key through the observed insert/delete/reset
        // paths. Do not require a later bulk operation merely to observe those keys.
        if (state.declaredMethods.any { it.name == "setSettingsLocked" })
            add(h,observe,committedMethod("setSettingsLocked","java.util.List","java.lang.String","java.util.Map","java.lang.String"),observer(true))
    }
    fun diagnostics(): Map<String, Long> = states.diagnostics() + devices.diagnostics() + applications.diagnostics() + privacy.diagnostics()
    override fun close() {
        directScope.invalidate()
        requested = emptySet()
        handles.keys.toList().forEach(::retire)
        var failure: Throwable? = null
        listOfNotNull<AutoCloseable>(states, devices, applications, privacy, registeredBroadcasts).forEach { source ->
            try { source.close() } catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
        }
        sourceProblems.clear(); dependencyFailures.clear()
        retryRetired()
        check(retired.isEmpty()) { "部分事件来源资源尚未释放" }
        failure?.let { throw it }
    }
}
