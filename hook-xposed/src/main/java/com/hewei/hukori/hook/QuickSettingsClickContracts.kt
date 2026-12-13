package com.hewei.hukori.hook

import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Exact original pipeline entry points. All hooks must be verified before they are installed.
 * Only this owner's action identities may use these members; ordinary SystemUI input is borrowed.
 * Current evidence: AOSP android-16.0.0_r1 and the retained Android16 SystemUI classes2/3.dex.
 */
internal class QuickSettingsClickContracts(private val m: SystemBarMembers) {
    private val modelName = "com.android.systemui.qs.tiles.base.ui.viewmodel.QSTileViewModelImpl"
    private val continuationName = "kotlin.coroutines.Continuation"
    private val objectName = "java.lang.Object"
    private val inputName = "com.android.systemui.qs.tiles.base.domain.model.QSTileInput"
    private val actionName = "com.android.systemui.qs.tiles.base.shared.model.QSTileUserAction"
    private val updateName = "com.android.systemui.qs.tiles.base.domain.model.DataUpdateTrigger\$UserInput"
    private val throttleName = "com.android.systemui.util.kotlin.FlowKt\$throttle\$1\$1\$1"
    val model = m.type(modelName)
    val action = m.type(actionName)
    val user = m.type("android.os.UserHandle")
    val job = m.type("kotlinx.coroutines.Job")
    val unit = requireNotNull(m.field("kotlin.Unit", "INSTANCE").get(null))
    val suspended = requireNotNull(m.type("kotlin.coroutines.intrinsics.CoroutineSingletons").enumConstants)
        .single { (it as Enum<*>).name == "COROUTINE_SUSPENDED" }
    val tileModel = m.field("com.android.systemui.qs.tiles.base.ui.viewmodel.QSTileViewModelAdapter", "qsTileViewModel")
    val inputs = field(modelName, "userInputs", "kotlinx.coroutines.flow.MutableSharedFlow")
    val state = field(modelName, "state", "kotlinx.coroutines.flow.StateFlow")
    val stateValue = m.method("kotlinx.coroutines.flow.StateFlow", "getValue", objectName)
    val supportedActions = m.field("com.android.systemui.qs.tiles.base.shared.model.QSTileState", "supportedActions", "java.util.Set")
    private val clickKind = m.field("com.android.systemui.qs.tiles.base.shared.model.QSTileState\$UserAction", "CLICK")
    fun supportsClick(value: Any?): Boolean = value != null &&
        (supportedActions.get(value) as? Set<*>)?.contains(requireNotNull(clickKind.get(null))) == true
    val background = m.field(modelName, "backgroundDispatcher", "kotlinx.coroutines.CoroutineDispatcher")
    val tileScope = field(modelName, "tileScope", "kotlinx.coroutines.CoroutineScope")
    val scopeContext = m.method("kotlinx.coroutines.CoroutineScope", "getCoroutineContext", "kotlin.coroutines.CoroutineContext")
    val contextJob = m.method("kotlin.coroutines.CoroutineContext", "get", "kotlin.coroutines.CoroutineContext\$Element", "kotlin.coroutines.CoroutineContext\$Key")
    private val jobKeyField = m.optionalField("kotlinx.coroutines.Job", "Key")
        ?: m.field("kotlinx.coroutines.Job\$Key", "\$\$INSTANCE", "kotlinx.coroutines.Job\$Key")
    val jobKey by lazy { requireNotNull(jobKeyField.get(null)) }
    val jobActive = m.method(job.name, "isActive", "boolean")
    val currentUser = m.method(modelName, "getCurrentTileUser", "int")
    val userId = m.method(user.name, "getIdentifier", "int")
    val emit = m.method("kotlinx.coroutines.flow.SharedFlowImpl", "emit", objectName, objectName, continuationName)
    val subscriptionCount = m.optional("kotlinx.coroutines.flow.internal.AbstractSharedFlow", "getSubscriptionCount", "kotlinx.coroutines.flow.StateFlow")
        ?: m.method("kotlinx.coroutines.flow.internal.AbstractSharedFlow", "getSubscriptionCount", "kotlinx.coroutines.flow.internal.SubscriptionCountStateFlow")
    val replay = m.field("kotlinx.coroutines.flow.SharedFlowImpl", "replay", "int")
    val buffer = m.field("kotlinx.coroutines.flow.SharedFlowImpl", "bufferCapacity", "int")
    val collectors = m.field("kotlinx.coroutines.flow.internal.AbstractSharedFlow", "nCollectors", "int")
    private val sourceSlots = m.field("kotlinx.coroutines.flow.internal.AbstractSharedFlow", "slots",
        "kotlinx.coroutines.flow.internal.AbstractSharedFlowSlot[]")
    private val sourceIndex = m.field("kotlinx.coroutines.flow.SharedFlowSlot", "index", "long")
    /** One bounded snapshot under the original monitor; no polling or retained backing array. */
    fun activeInputSlots(flow: Any): List<Any> {
        check(Thread.holdsLock(flow))
        val count = collectors.getInt(flow)
        check(count in 0..64) { "磁贴原输入订阅超过观察容量" }
        val slots = sourceSlots.get(flow) as? Array<*> ?: return emptyList<Any>().also { check(count == 0) }
        check(slots.size <= 128) { "磁贴原输入槽数组超过读取预算" }
        return slots.filterNotNull().filter { sourceIndex.getLong(it) >= 0 }.also {
            check(it.size == count) { "磁贴原输入槽与订阅数不一致" }
        }
    }
    val sourceFrame = m.type("kotlinx.coroutines.flow.SharedFlowImpl\$collect\$1")
    val sourceFlow = m.field(sourceFrame.name, "L\$0", objectName)
    val sourceSlot = m.field(sourceFrame.name, "L\$2", objectName)
    val throttleFrame = m.type("$throttleName\$emit\$1")
    val throttleLabel = m.field(throttleFrame.name, "label", "int")
    private val click = m.type("$actionName\$Click").getDeclaredConstructor(m.type("com.android.systemui.animation.Expandable")).apply { isAccessible = true }
    private val triggerInput = m.field(updateName, "input", inputName)
    private val inputAction = m.field(inputName, "action", actionName)
    private val inputUser = m.field(inputName, "user", user.name)

    enum class Kind { FALSE_FILTER, POLICY, THROTTLE, MAP, HANDLER, DELAY, SEND, DELAY_RESUME, EMIT_LOCKED, TAKE, FREE }
    class Stage(val kind: Kind, val method: Method, val owner: Field? = null, val user: Field? = null,
        val action: Field? = null, val producer: Field? = null, val delayJob: Field? = null, val sendJob: Field? = null)

    private fun stage(kind: Kind, owner: String, method: String, vararg args: String,
        modelOwner: Boolean = false, capturedUser: Boolean = false, actionField: Boolean = false,
        producer: Boolean = false, delay: Boolean = false, send: Boolean = false): Stage {
        val selected = m.hook("tile.click.${kind.name.lowercase(java.util.Locale.ROOT)}",
            m.method(owner, method, when (kind) { Kind.EMIT_LOCKED -> "boolean"; Kind.FREE -> "void"; else -> objectName }, *args))
        return Stage(kind, selected,
            if (modelOwner) m.field(owner, "this\$0", modelName) else null,
            if (capturedUser) m.field(owner, "\$user\$inlined", user.name) else null,
            if (actionField) m.field(owner, "\$it", objectName) else null,
            if (producer) field(owner, "\$\$this\$channelFlow", "kotlinx.coroutines.channels.ProducerScope") else null,
            if (delay) m.field(owner, "\$delayJob", "kotlin.jvm.internal.Ref\$ObjectRef") else null,
            if (send) m.field(owner, "\$sendJob", "kotlin.jvm.internal.Ref\$ObjectRef") else null)
    }

    val stages: List<Stage> = listOf(
        stage(Kind.FALSE_FILTER, "$modelName\$filterFalseActions\$\$inlined\$filter\$1\$2", "emit",
            objectName, continuationName, modelOwner = true),
        stage(Kind.POLICY, "$modelName\$filterByPolicy\$lambda\$8\$\$inlined\$filter\$1\$2", "emit",
            objectName, continuationName, modelOwner = true, capturedUser = true),
        stage(Kind.THROTTLE, throttleName, "emit", objectName, continuationName,
            producer = true, delay = true, send = true),
        stage(Kind.MAP, "$modelName\$userInputFlow\$\$inlined\$mapNotNull\$1\$2", "emit",
            objectName, continuationName, modelOwner = true, capturedUser = true),
        stage(Kind.HANDLER, "$modelName\$userInputFlow\$2", "invoke", objectName, objectName, modelOwner = true),
        stage(Kind.DELAY, "$throttleName\$1", "invoke", objectName, objectName, actionField = true,
            producer = true, send = true),
        stage(Kind.SEND, "$throttleName\$1\$1", "invoke", objectName, objectName, actionField = true, producer = true),
        stage(Kind.DELAY_RESUME, "$throttleName\$1", "invokeSuspend", objectName, actionField = true,
            producer = true, send = true),
        stage(Kind.EMIT_LOCKED, "kotlinx.coroutines.flow.SharedFlowImpl", "tryEmitLocked", objectName),
        stage(Kind.TAKE, "kotlinx.coroutines.flow.SharedFlowImpl", "tryTakeValue", "kotlinx.coroutines.flow.SharedFlowSlot"),
        stage(Kind.FREE, "kotlinx.coroutines.flow.internal.AbstractSharedFlow", "freeSlot", "kotlinx.coroutines.flow.internal.AbstractSharedFlowSlot"),
    )
    private val element = m.field("kotlin.jvm.internal.Ref\$ObjectRef", "element", objectName)

    /** Narrowed R8 field types are allowed only when they implement the exact borrowed contract.
     * This does not widen any global method or field lookup and never accepts an Object field.
     */
    private fun field(owner: String, name: String, contract: String): Field = m.field(owner, name).also {
        check(m.type(contract).isAssignableFrom(it.type)) { "磁贴字段类型契约不匹配：$owner#$name" }
    }
    fun newAction(): Any = click.newInstance(null)
    fun action(stage: Stage, receiver: Any?, argument: Any?): Any? = when (stage.kind) {
        Kind.HANDLER -> if (argument == null || !triggerInput.declaringClass.isInstance(argument)) null
            else triggerInput.get(argument)?.let { inputAction.get(it) }
        Kind.DELAY, Kind.SEND, Kind.DELAY_RESUME -> stage.action!!.get(receiver)
        else -> argument
    }
    fun inputUser(argument: Any): Int = userId.call(inputUser.get(triggerInput.get(argument))) as Int
    fun queuedJob(field: Field?, receiver: Any?): Any? = field?.get(receiver)?.let { element.get(it) }
    fun verify(): Map<Kind, Method> {
        val methods = m.verifyHooks()
        return stages.associate { stage -> stage.kind to methods.getValue("tile.click.${stage.kind.name.lowercase(java.util.Locale.ROOT)}") }
    }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (error: InvocationTargetException) { throw error.targetException }
