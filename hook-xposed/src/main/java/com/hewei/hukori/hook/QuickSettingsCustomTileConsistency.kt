package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable

/** Checks the sources which affect CustomTileMapper beyond the committed Tile itself.
 * Ready sources are borrowed directly. Unready sources may await one event from their original
 * shared warm-up; no allocating service getter, duplicate binding flow or user write is used.
 */
internal class QuickSettingsCustomTileConsistency(m: SystemBarMembers) {
    private val prefix = "com.android.systemui.qs.tiles.impl.custom."
    private val sourceName = prefix + "domain.interactor.CustomTileDataInteractor"
    private val serviceName = prefix + "domain.interactor.CustomTileServiceInteractor"
    private val interactorName = prefix + "domain.interactor.CustomTileInteractor"
    private val dataName = prefix + "domain.model.CustomTileDataModel"
    private val defaultsName = prefix + "data.repository.CustomTileDefaultsRepositoryImpl"
    private val resultName = "${defaultsName}\$DefaultsResult"
    private val requestName = "${defaultsName}\$DefaultsRequest"
    private val defaultsResultName = prefix + "data.model.CustomTileDefaults\$Result"
    private val managerName = "com.android.systemui.qs.external.TileServiceManager"
    private val servicesName = "com.android.systemui.qs.external.TileServices"
    private val serviceType = m.type(serviceName)
    private val defaultsType = m.type(defaultsName)
    private val resultType = m.type(resultName)
    private val requestType = m.type(requestName)
    private val defaultDataType = m.type(defaultsResultName)
    private val managerType = m.type(managerName)
    private val stateFlowType = m.type("kotlinx.coroutines.flow.StateFlow")
    private val service = m.field(sourceName, "serviceInteractor", serviceName)
    private val defaults = m.field(sourceName, "defaultsRepository")
    private val serviceUser = m.field(serviceName, "currentUser", "android.os.UserHandle")
    private val interactorUser = m.field(interactorName, "currentUser", "android.os.UserHandle")
    private val manager = m.field(serviceName, "tileServiceManager", managerName)
    private val services = m.field(serviceName, "tileServices", servicesName)
    private val receiver = m.field(serviceName, "tileReceivingInterface")
    private val registrations = m.field(servicesName, "mServices")
    private val started = m.method(managerName, "isLifecycleStarted", "boolean")
    private val pending = m.method(managerName, "hasPendingBind", "boolean")
    private val callingIds = m.method(serviceName, "getCallingAppIds", "kotlinx.coroutines.flow.Flow")
    private val stateValue = m.method(stateFlowType.name, "getValue", "java.lang.Object")
    private val replay = m.method("kotlinx.coroutines.flow.SharedFlow", "getReplayCache", "java.util.List")
    private val userId = m.method("android.os.UserHandle", "getIdentifier", "int")
    private val defaultFlow = m.field(defaultsName, "defaults", "kotlinx.coroutines.flow.SharedFlow")
    private val requestFlow = m.field(defaultsName, "defaultsRequests", "kotlinx.coroutines.flow.MutableSharedFlow")
    private val resultUser = m.field(resultName, "user", "android.os.UserHandle")
    private val resultData = m.field(resultName, "data", prefix + "data.model.CustomTileDefaults")
    private val requestUser = m.field(requestName, "user", "android.os.UserHandle")
    private val requestComponent = m.field(requestName, "componentName", "android.content.ComponentName")
    private val packageName = m.method("android.content.ComponentName", "getPackageName", "java.lang.String")
    private val className = m.method("android.content.ComponentName", "getClassName", "java.lang.String")
    private val defaultIcon = m.field(defaultsResultName, "icon", "android.graphics.drawable.Icon")
    private val defaultLabel = m.field(defaultsResultName, "label", "java.lang.CharSequence")
    private val dataUid = m.field(dataName, "callingAppUid", "int")
    private val dataPending = m.field(dataName, "hasPendingBind", "boolean")
    private val dataIcon = m.field(dataName, "defaultTileIcon", "android.graphics.drawable.Icon")
    private val dataLabel = m.field(dataName, "defaultTileLabel", "java.lang.CharSequence")
    private val dataComponent = m.field(dataName, "componentName", "android.content.ComponentName")

    private fun unavailable(): Nothing = throw CapabilityUnavailable("自定义磁贴绑定、调用方或默认资源状态已变化或尚未就绪")
    private fun single(flow: Any?, type: Class<*>): Any {
        if (flow == null) unavailable()
        val values = replay.invoke(flow) as? List<*> ?: unavailable()
        if (values.size != 1 || !type.isInstance(values[0])) unavailable()
        return requireNotNull(values[0])
    }
    private fun sameUser(value: Any?, user: Int): Boolean = value != null && userId.invoke(value) == user
    private fun sameComponent(first: Any?, second: Any?): Boolean = first != null && second != null &&
        packageName.invoke(first) == packageName.invoke(second) && className.invoke(first) == className.invoke(second)

    private val dataConstructor = m.type(dataName).getDeclaredConstructor(
        m.type("android.os.UserHandle"), m.type("android.content.ComponentName"), m.type("android.service.quicksettings.Tile"),
        java.lang.Boolean.TYPE, java.lang.Integer.TYPE, java.lang.Boolean.TYPE,
        CharSequence::class.java, m.type("android.graphics.drawable.Icon"),
    ).apply { isAccessible = true }
    private val committed = m.method(interactorName, "getTile", "android.service.quicksettings.Tile", "android.os.UserHandle")
    private val toggleable = m.method(interactorName, "isTileToggleable", "java.lang.Object", "kotlin.coroutines.Continuation")
    private val background = m.field(defaultsName, "backgroundDispatcher", "kotlinx.coroutines.CoroutineDispatcher")

    private val desiredUser = m.optionalField(sourceName, "mutableUserFlow", "kotlinx.coroutines.flow.MutableStateFlow")
    private val binding = m.optionalField(sourceName, "bindingFlow", "kotlinx.coroutines.flow.SharedFlow")
    private val sharedFlowType = m.type("kotlinx.coroutines.flow.SharedFlow")
    private val unit = m.field("kotlin.Unit", "INSTANCE", "kotlin.Unit").get(null)
    private val sourceInteractor = m.field(sourceName, "customTileInteractor", interactorName)

    /** Join the original shared warm-up only when its committed user/manager is not ready.
     * The original producer owns binding/unbinding; only this first-emission subscriber is ours.
     * An already-ready source never subscribes, and a wrong desired user is never rewritten.
     */
    private fun awaitInitialization(source: Any, interactor: Any, user: Int, calls: QuickSettingsForeignCalls) {
        val originalService = service.get(source)
        if (!serviceType.isInstance(originalService) || sourceInteractor.get(source) !== interactor) unavailable()
        if (sameUser(interactorUser.get(interactor), user) && sameUser(serviceUser.get(originalService), user) &&
            managerType.isInstance(manager.get(originalService))) return
        val userField = desiredUser ?: unavailable()
        val flowField = binding ?: unavailable()
        val users = userField.get(source)
        val flow = flowField.get(source)
        if (!stateFlowType.isInstance(users) || !sharedFlowType.isInstance(flow)) unavailable()
        val expectedUser = stateValue.invoke(users)
        if (!sameUser(expectedUser, user)) unavailable()
        val originalDefaults = defaults.get(source)
        if (!defaultsType.isInstance(originalDefaults)) unavailable()
        val dispatcher = background.get(originalDefaults) ?: unavailable()
        fun validate() {
            if (service.get(source) !== originalService || sourceInteractor.get(source) !== interactor ||
                defaults.get(source) !== originalDefaults || background.get(originalDefaults) !== dispatcher ||
                userField.get(source) !== users || flowField.get(source) !== flow || stateValue.invoke(users) !== expectedUser)
                unavailable()
        }
        validate()
        val call = calls.first(dispatcher) { validate(); requireNotNull(flow) }
        val ready = try { call.result.get(2, java.util.concurrent.TimeUnit.SECONDS) }
        catch (failure: java.util.concurrent.ExecutionException) { throw failure.cause ?: failure }
        catch (failure: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
        finally { call.cancel() }
        if (ready !== unit) unavailable()
        validate()
        // currentData below performs the complete committed-source check once, without retry.
    }

    /** View-model replay may be absent or stale; read only committed canonical sources.
     * This never calls initForUser, tileData or hasPendingBind's allocating service wrapper.
     */
    fun currentData(source: Any, interactor: Any, user: Int, calls: QuickSettingsForeignCalls): Any {
        awaitInitialization(source, interactor, user, calls)
        val originalService = service.get(source)
        val originalDefaults = defaults.get(source)
        val selectedUser = interactorUser.get(interactor)
        if (!serviceType.isInstance(originalService) || !defaultsType.isInstance(originalDefaults) ||
            !sameUser(selectedUser, user) || !sameUser(serviceUser.get(originalService), user)) unavailable()
        val originalManager = manager.get(originalService)
        if (!managerType.isInstance(originalManager)) unavailable()
        val originalServices = services.get(originalService) ?: unavailable()
        val originalReceiver = receiver.get(originalService) ?: unavailable()
        val registered = registrations.get(originalServices) as? Map<*, *> ?: unavailable()
        if (!synchronized(registered) { registered[originalReceiver] === originalManager } || started.invoke(originalManager) != true) unavailable()
        val ids = callingIds.invoke(originalService)
        if (!stateFlowType.isInstance(ids)) unavailable()
        val id = stateValue.invoke(ids) as? Int ?: unavailable()
        val bindPending = pending.invoke(originalManager) as Boolean
        val result = single(defaultFlow.get(originalDefaults), resultType)
        val request = single(requestFlow.get(originalDefaults), requestType)
        if (!sameUser(resultUser.get(result), user) || !sameUser(requestUser.get(request), user)) unavailable()
        val current = resultData.get(result)
        if (!defaultDataType.isInstance(current)) unavailable()
        val component = requestComponent.get(request) ?: unavailable()
        val icon = defaultIcon.get(current) ?: unavailable()
        val label = defaultLabel.get(current) as? CharSequence ?: unavailable()
        val tile = committed.invoke(interactor, selectedUser) ?: unavailable()
        val dispatcher = background.get(originalDefaults) ?: unavailable()
        // Bind identities before the suspending platform read. Equal field values in replacement
        // repositories/managers/flows are not evidence that the original snapshot survived it.
        val draft = dataConstructor.newInstance(selectedUser, component, tile, false, id, bindPending, label, icon)
        val validate = capture(source, interactor, draft, user)
        val call = calls.submit(dispatcher) { continuation ->
            try { toggleable.invoke(interactor, continuation) }
            catch (failure: java.lang.reflect.InvocationTargetException) { throw failure.targetException }
        }
        val toggle = try { call.result.get(2, java.util.concurrent.TimeUnit.SECONDS) as? Boolean ?: unavailable() }
        catch (failure: java.util.concurrent.ExecutionException) { throw failure.cause ?: failure }
        catch (failure: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
        finally { call.cancel() }
        if (defaults.get(source) !== originalDefaults || background.get(originalDefaults) !== dispatcher ||
            committed.invoke(interactor, selectedUser) !== tile) unavailable()
        validate()
        return dataConstructor.newInstance(selectedUser, component, tile, toggle, id, bindPending, label, icon).also {
            capture(source, interactor, it, user)()
        }
    }

    fun capture(source: Any, interactor: Any, data: Any, user: Int): () -> Unit {
        val originalService = service.get(source)
        val originalDefaults = defaults.get(source)
        if (!serviceType.isInstance(originalService) || !defaultsType.isInstance(originalDefaults)) unavailable()
        val originalManager = manager.get(originalService)
        if (!managerType.isInstance(originalManager)) unavailable()
        val originalServices = services.get(originalService) ?: unavailable()
        val originalReceiver = receiver.get(originalService) ?: unavailable()
        val registered = registrations.get(originalServices) as? Map<*, *> ?: unavailable()
        val ids = callingIds.invoke(originalService)
        if (!stateFlowType.isInstance(ids)) unavailable()
        val committedDefaults = defaultFlow.get(originalDefaults)
        val requests = requestFlow.get(originalDefaults)
        val result = single(committedDefaults, resultType)
        val request = single(requests, requestType)
        val defaultData = resultData.get(result)
        if (!defaultDataType.isInstance(defaultData)) unavailable()
        val icon = defaultIcon.get(defaultData) ?: unavailable()
        val label = defaultLabel.get(defaultData) ?: unavailable()
        val uid = stateValue.invoke(ids) as? Int ?: unavailable()
        val bindPending = pending.invoke(originalManager) as Boolean
        val component = dataComponent.get(data)
        fun validate() {
            if (service.get(source) !== originalService || defaults.get(source) !== originalDefaults ||
                !sameUser(serviceUser.get(originalService), user) || !sameUser(interactorUser.get(interactor), user) ||
                manager.get(originalService) !== originalManager || services.get(originalService) !== originalServices ||
                receiver.get(originalService) !== originalReceiver || registrations.get(originalServices) !== registered)
                unavailable()
            // TileServices uses this exact map monitor for registration/removal. No platform call
            // or manager operation runs under that shared monitor.
            if (!synchronized(registered) { registered[originalReceiver] === originalManager }) unavailable()
            if (started.invoke(originalManager) != true || pending.invoke(originalManager) != bindPending ||
                callingIds.invoke(originalService) !== ids || stateValue.invoke(ids) != uid ||
                dataUid.getInt(data) != uid || dataPending.getBoolean(data) != bindPending)
                unavailable()
            if (defaultFlow.get(originalDefaults) !== committedDefaults || requestFlow.get(originalDefaults) !== requests ||
                single(committedDefaults, resultType) !== result || single(requests, requestType) !== request ||
                !sameUser(resultUser.get(result), user) || !sameUser(requestUser.get(request), user) ||
                !sameComponent(requestComponent.get(request), component) || resultData.get(result) !== defaultData ||
                defaultIcon.get(defaultData) !== icon || defaultLabel.get(defaultData) != label ||
                dataIcon.get(data) !== icon || dataLabel.get(data) != label)
                unavailable()
        }
        validate()
        return ::validate
    }
}
