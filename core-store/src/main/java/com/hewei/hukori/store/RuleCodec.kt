package com.hewei.hukori.store

import com.hewei.hukori.model.*
import com.google.protobuf.ByteString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import com.hewei.hukori.store.proto.StoreProto as P

object RuleCodec {
    private val providerTitles: Map<String, String> by lazy {
        buildMap {
            BuiltinCapabilities.definitions.forEach { definition ->
                definition.script?.provider?.takeIf { it.isNotBlank() }?.let { putIfAbsent(it, definition.name) }
                definition.trigger?.provider?.takeIf { it.isNotBlank() }?.let { putIfAbsent(it, definition.name) }
            }
        }
    }

    private fun actionLabel(action: ScriptNode): String {
        action.component?.let { ref ->
            BuiltinCapabilities.find(ref.id, ref.version)?.name?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (action.provider.isNotBlank()) {
            providerTitles[action.provider]?.let { return it }
            return action.provider.substringAfterLast('.')
        }
        return action.language.displayName()
    }

    private fun triggerLabel(trigger: TriggerInstance): String {
        trigger.component?.let { ref ->
            BuiltinCapabilities.find(ref.id, ref.version)?.name?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val provider = trigger.spec.provider
        if (provider.isNotBlank()) {
            providerTitles[provider]?.let { return it }
            return provider.substringAfterLast('.')
        }
        return trigger.spec.hook?.methodName?.takeIf { it.isNotBlank() } ?: "触发器"
    }

    private fun actionsSummary(actions: List<ScriptNode>): String {
        if (actions.isEmpty()) return ""
        val labels = actions.map(::actionLabel)
        return if (labels.size <= 3) labels.joinToString(" · ")
        else "${labels.take(3).joinToString(" · ")} 等 ${labels.size} 个动作"
    }

    fun card(r: RuleDefinition): P.Card = P.Card.newBuilder().setId(r.id).setName(r.name)
        .setDescription(r.description).setIcon(r.icon).setColor(r.color).setGroup(r.group)
        .setPinned(r.pinned).setOrder(r.order).setCreatedAt(r.createdAt).setUpdatedAt(r.updatedAt).setEnabled(r.enabled)
        .setCommand(r.isCommand).setMethod(r.triggerInstances().firstOrNull()?.spec?.let { it.hook?.methodName ?: it.provider }.orEmpty()).setActionCount(r.actions.size)
        .setSummary(r.description.ifBlank {
            if (r.triggers == null) {
                r.hook?.let { "当 ${it.methodName}\n执行 ${r.actions.size} 个动作" } ?: actionsSummary(r.actions)
            } else {
                val instances = r.triggerInstances()
                when {
                    instances.size == 1 -> "当 ${triggerLabel(instances.first())} · ${r.actions.size} 个动作"
                    instances.isNotEmpty() -> "${instances.size} 个触发器 · 执行 ${r.actions.size} 个动作"
                    else -> actionsSummary(r.actions)
                }
            }
        }.take(512)).build()
    fun encode(r: RuleDefinition): P.Rule = encodeCanonical(InputReferences.normalize(r))
    private fun encodeCanonical(r: RuleDefinition): P.Rule = P.Rule.newBuilder().setSchema(if(ContextOutputNames.requiredBy(r)) 5 else if((r.commandParameters.values+r.locals.values).any{it.type==VariableType.DICTIONARY}) 4 else if(r.commandParameters.isNotEmpty()) 3 else if(r.automatic != null || r.triggers != null || r.componentRefs().isNotEmpty() || (r.actions+r.conditions).any{it.provider.isNotEmpty() || it.configuration.isNotEmpty()}) 2 else 1).setCard(card(r))
        .putAllLocals(r.locals.mapValues { value(it.value) }).putAllParameters(r.parameters).putAllCommandParameters(r.commandParameters.mapValues { value(it.value) })
        .setConditionMode(r.conditionMode.ordinal).addAllConditions(r.conditions.map(::node))
        .addAllActions(r.actions.map(::node)).apply { r.automatic?.let { setAutomatic(it) }; r.hook?.let { setHook(hook(it)) }; r.triggers?.let { setTriggersDefined(true); addAllTriggers(it.map(::trigger)) } }.build()
    fun decode(r: P.Rule): RuleDefinition {
        require(r.schema in 1..5) { "unsupported_rule_schema" }
        val c = r.card
        return RuleDefinition(id=c.id,name=c.name,description=c.description,icon=c.icon,color=c.color,group=c.group,
            pinned=c.pinned,order=c.order,createdAt=if(c.createdAt == 0L)c.order else c.createdAt,updatedAt=c.updatedAt,enabled=c.enabled,
            locals=r.localsMap.mapValues { value(it.value) },parameters=r.parametersMap, commandParameters=r.commandParametersMap.mapValues { value(it.value) },
            automatic=if(r.hasAutomatic()) r.automatic else null, hook=if(r.hasHook()) hook(r.hook) else null,conditionMode=enum(r.conditionMode),
            conditions=r.conditionsList.map(::node),actions=r.actionsList.map(::node), triggers=if(r.triggersDefined) r.triggersList.map(::trigger) else null).let(InputReferences::normalize)
    }
    fun summary(c: P.Card) = RuleDefinition(id=c.id,name=c.name,description=c.summary,icon=c.icon,color=c.color,
        group=c.group,pinned=c.pinned,order=c.order,createdAt=if(c.createdAt == 0L)c.order else c.createdAt,updatedAt=c.updatedAt,enabled=c.enabled,
        hook=if(c.command) null else HookSpec(methodName=c.method),actions=emptyList())
    private inline fun <reified T: Enum<T>> enum(n: Int): T = enumValues<T>().getOrNull(n) ?: error("unknown_enum:$n")
    private fun value(v: VariableValue) = P.Value.newBuilder().setScalar(v.scalar).setHasItems(v.items!=null)
        .addAllItems(v.items.orEmpty()).setType(v.type.ordinal).setIsSet(v.isSet).setSecret(v.secret).apply { v.dictionary?.let{setDictionaryJson(ByteString.copyFromUtf8(Wire.json.encodeToString(DictionaryValues.durable(it))))} }.build()
    private fun value(v: P.Value) = VariableValue(v.scalar,if(v.hasItems) v.itemsList else null,enum(v.type),v.isSet,v.secret,if(v.dictionaryJson.isEmpty)null else v.dictionaryJson.toStringUtf8().let{DictionaryValues.checkJsonDepth(it);DictionaryValues.freeze(Wire.json.decodeFromString<DictionaryValue>(it))})
    private fun node(n: ScriptNode) = P.Node.newBuilder().setId(n.id).setLanguage(n.language.ordinal).setSource(n.source)
        .setEnabled(n.enabled).setInvert(n.invert).setTimeoutMs(n.timeoutMs).setThread(n.thread.ordinal)
        .setShellChannel(n.shellChannel.ordinal).setSingleShot(n.singleShot).setOutputKey(n.outputKey)
        .putAllContextKeyOverrides(n.contextKeyOverrides).setNote(n.note).setContinueOnError(n.continueOnError).setRoot(n.root).setProvider(n.provider).apply { if(n.configuration.isNotEmpty())setConfigurationJson(ByteString.copyFromUtf8(Wire.json.encodeToString(n.configuration))) }.apply { n.component?.let { setComponent(ref(it)) } }.build()
    private fun node(n: P.Node) = ScriptNode(n.id,enum(n.language),n.source,n.enabled,n.invert,n.timeoutMs,
        enum(n.thread),enum(n.shellChannel),n.singleShot,n.outputKey,n.continueOnError,n.root,
        if(n.hasComponent()) ref(n.component) else null, provider=n.provider, configuration=if(n.configurationJson.isEmpty)emptyMap()else Wire.json.decodeFromString(n.configurationJson.toStringUtf8()), note=n.note, contextKeyOverrides=n.contextKeyOverridesMap)
    private fun ref(r: CapabilityRef) = P.ComponentRef.newBuilder().setId(r.id).setVersion(r.version)
        .putAllArgumentsJson(r.arguments.mapValues { it.value.toString() }).build()
    private fun ref(r: P.ComponentRef) = CapabilityRef(r.id, r.version, r.argumentsJsonMap.mapValues { Wire.json.parseToJsonElement(it.value) })
    private fun trigger(t: TriggerInstance) = P.Trigger.newBuilder().setId(t.id).setEnabled(t.enabled).setNote(t.note).setTag(t.tag).putAllContextKeyOverrides(t.contextKeyOverrides)
        .setConfigurationJson(ByteString.copyFromUtf8(Wire.json.encodeToString(t.spec)))
        .apply { t.component?.let { setComponent(ref(it)) } }.build()
    private fun trigger(t: P.Trigger) = TriggerInstance(t.id, t.enabled, Wire.json.decodeFromString(t.configurationJson.toStringUtf8()),
        if(t.hasComponent()) ref(t.component) else null, note=t.note, tag=t.tag, contextKeyOverrides=t.contextKeyOverridesMap)
    fun hook(h: HookSpec) = P.Hook.newBuilder().setPackageName(h.packageName).setProcessName(h.processName)
        .setClassName(h.className).setMethodName(h.methodName).addAllParameterTypes(h.parameterTypes)
        .setReturnType(h.returnType).setPhase(h.phase.ordinal).setMatchString(h.matchString).setMode(h.mode.ordinal)
        .setPriority(h.priority).setCallbackBudgetMs(h.callbackBudgetMs)
        .addAllExpressions(h.expressions.map{P.HookExpression.newBuilder().setExpressionMvel(it.expressionMVEL).setContextKey(it.contextKey).build()}).build()
    fun hook(h: P.Hook) = HookSpec(h.packageName,h.processName,h.className,h.methodName,h.parameterTypesList,h.returnType,enum(h.phase),h.matchString,
        enum(h.mode),h.expressionsList.map{HookExpression(it.expressionMvel,it.contextKey)},h.priority,if(h.hasCallbackBudgetMs())h.callbackBudgetMs else 5)
}
