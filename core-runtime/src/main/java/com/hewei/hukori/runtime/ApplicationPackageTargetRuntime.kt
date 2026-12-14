package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Resolves once per invocation, before effects, on the engine lane rather than an event callback. */
internal object ApplicationPackageTargetRuntime {
    fun resolve(plan: SystemControlPlan, host: RuntimeHost, token: RunToken, ownerUser: Int? = null): SystemControlPlan {
        try {
            resolveReferences(plan, host, token, ownerUser)?.let { return it }
        } catch (failure: IllegalArgumentException) {
            if (plan.provider in SystemControls.conditions) throw CapabilityUnavailable("应用目标不可用：${failure.message}", failure)
            throw failure
        }
        val excluding = plan.provider == ApplicationActions.CLEAR_BACKGROUND ||
            (plan.provider == DeviceAppControls.REMOVE_TASKS && plan.text("scope") == "ALL")
        val key = when {
            excluding -> "excludedPackages"
            plan.provider in ApplicationActions.targeted -> "packages"
            else -> ApplicationPackageTargets.packageKey(plan.provider) ?: return plan
        }
        val ids = ApplicationActions.setIds(plan.text(if (excluding) "excludedApplicationSetIds" else ApplicationPackageTargets.SET_IDS))
        val explicit = plan.text(key).lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        if (ids.isEmpty() && explicit.none { '@' in it }) return plan
        fun checkActive() { token.check(); host.checkScope(token.executionScope) }
        checkActive()
        try {
            val data = host.data ?: throw CapabilityUnavailable("当前运行环境不支持应用集")
            if (ownerUser != null) {
                val scoped = data.scopedApplicationTargets(ownerUser, explicit, ids, plan.provider, ::checkActive)
                if (scoped != null) {
                    val ownerOnly = plan.provider == DeviceAppControls.REMOVE_TASKS && plan.text("scope") == "ALL"
                    val groups = if (ownerOnly) mapOf(ownerUser to scoped.groups[ownerUser].orEmpty()) else scoped.groups
                    require(excluding || groups.isNotEmpty()) { "所选应用集没有可用目标" }
                    return plan.copy(content = scoped.copy(groups = groups))
                }
            }
            require(explicit.none { '@' in it } && ids.none { '@' in it }) { "执行环境不支持带用户的目标" }
            if (plan.provider == ApplicationActions.CLEAR_BACKGROUND || plan.provider in ApplicationActions.targeted) return plan
            val targets = LinkedHashSet<String>()
            plan.text(key).lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { targets += it }
            data.applicationSetPackages(ids, ::checkActive).forEach {
                checkActive()
                require(ApplicationActions.validPackage(it)) { "应用集含无效包名：$it" }
                targets += it
                require(targets.size <= ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS) { "应用与应用集成员超过8192个" }
            }
            require(excluding || targets.isNotEmpty()) { "所选应用集没有可用目标" }
            checkActive()
            return plan.copy(content = ResolvedApplicationPackages(targets.toList()))
        } catch(failure: IllegalArgumentException) {
            if(plan.provider in SystemControls.conditions) throw CapabilityUnavailable("应用集目标不可用：${failure.message}", failure)
            throw failure
        }
    }

    private fun resolveReferences(plan: SystemControlPlan, host: RuntimeHost, token: RunToken, owner: Int?): SystemControlPlan? {
        val key = when (plan.provider) {
            in ApplicationServices.intentActions -> "component"
            ApplicationServices.STOP_SERVICE, ApplicationServices.SERVICE_RUNNING, ApplicationServices.ACTIVITY_VISIBLE -> "components"
            ApplicationServices.KILL -> "processes"
            ApplicationActions.FINISH_ACTIVITY -> "packageName"
            in DeviceAppControls.packageConditions ->
                requireNotNull(DeviceAppControls.targetField(plan.provider, false))
            in DeviceAppControls.batchActions -> {
                val excluding = plan.provider == DeviceAppControls.REMOVE_TASKS && plan.text("scope") == "ALL"
                val setKey = if (excluding) "excludedApplicationSetIds" else ApplicationPackageTargets.SET_IDS
                if (plan.text(setKey).isNotBlank()) return null
                requireNotNull(DeviceAppControls.targetField(plan.provider, excluding))
            }
            else -> return null
        }
        val raw = plan.text(key)
        if ('@' !in raw) return plan
        val references = ApplicationServices.lines(raw).map { value ->
            when (key) {
                "packageName", "packages", "excludedPackages" -> requireNotNull(ApplicationReference.application(value)) { "应用目标无效" }
                "processes" -> requireNotNull(ApplicationReference.process(value)) { "进程目标无效" }
                else -> ApplicationServices.component(value).let { ApplicationReference(it.flattened, it.profile) }
            }
        }
        fun checkActive() { token.check(); host.checkScope(token.executionScope) }
        checkActive()
        val selected = owner ?: throw CapabilityUnavailable("执行环境不支持带用户的目标")
        val ownerOnly = plan.provider == DeviceAppControls.REMOVE_TASKS && plan.text("scope") == "ALL"
        val targets = host.data?.scopedApplicationReferences(selected, references, plan.provider, ownerOnly, ::checkActive)
            ?: throw CapabilityUnavailable("执行环境不支持带用户的目标")
        require(targets.groups.isNotEmpty()) { "目标所属资料不可用" }
        // An exclusion from another profile cannot protect an owner's same-named package.
        // Keep the original validator so all referenced identities are checked before effects.
        val groups = if (ownerOnly) mapOf(selected to targets.groups[selected].orEmpty()) else targets.groups
        val plans = groups.mapValues { (_, names) ->
            // Keep the resolved Intent, including typed Extras and flags, while removing the
            // profile suffix only at the platform boundary. The binding carries the target user.
            val content = (plan.content as? ApplicationIntent)?.let { intent ->
                intent.copy(component = intent.component?.copy(profile = null))
            } ?: plan.content
            plan.copy(values = plan.values + (key to names.joinToString("\n")), content = content)
        }
        checkActive()
        return plan.copy(content = targets.copy(groups = groups, plans = plans))
    }

}
