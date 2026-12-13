package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Store-backed operations replace whole-library mutation in production. */
interface RuntimeData {
    val variables: VariableRegistry? get() = null
    fun configuration(): RuleSnapshot
    fun variable(name:String):VariableValue? = configuration().globals[name]
    fun rule(id:String): RuleDefinition?
    fun executableRule(id:String):RuleDefinition? = rule(id)
    fun query(command:Boolean,title:String,description:String?):List<String>
    fun setEnabledOperation(id:String,operation:String):Boolean = synchronized(this) {
        val rule=rule(id) ?: error("指令不存在")
        require(!rule.isCommand){"请选择自动指令"}
        val enabled=when(operation){"ENABLE"->true;"DISABLE"->false;"TOGGLE"->!rule.enabled;else->error("启用操作无效")}
        setEnabled(id,enabled);enabled
    }
    fun setEnabled(id:String,enabled:Boolean)
    fun observeRuleStates(ids: Set<String>, callback: (RuleSwitchSnapshot) -> Unit): AutoCloseable =
        throw CapabilityUnavailable("当前存储尚不支持自动指令状态订阅")
    fun updateVariables(change:(Map<String,VariableValue>)->Map<String,VariableValue>)
    fun applicationSetSettings(): ApplicationSetsSettings = ApplicationSetsSettings()
    fun applicationSetSettings(checkActive:()->Unit):ApplicationSetsSettings {
        checkActive()
        return applicationSetSettings().also { checkActive() }
    }
    fun mutateApplicationSets(change:(ApplicationSetsSettings)->ApplicationSetsSettings): ApplicationSetsSettings =
        throw CapabilityUnavailable("当前运行环境不支持应用集存储")
    fun mutateApplicationMembers(change: (ApplicationSetsSettings, ApplicationProfileKey?) -> ApplicationSetsSettings): ApplicationSetsSettings =
        mutateApplicationSets { change(it, null) }
    /** Parsed application/component/process identities, without package or set expansion.
     * ownerOnly keeps exclusions tied to the owner while validating every referenced profile. */
    fun scopedApplicationReferences(selected: Int, references: List<ApplicationReference>, provider: String,
        ownerOnly: Boolean = false, checkActive: () -> Unit): ScopedApplicationTargets? = null
    fun scopedApplicationTargets(selected: Int, explicit: List<String>, ids: List<String>, provider: String,
        checkActive: () -> Unit): ScopedApplicationTargets? = null
    fun installedApplications(checkActive:()->Unit = {}): List<InstalledApplication> { checkActive();throw CapabilityUnavailable("当前运行环境不支持已安装应用目录") }
    fun applicationInstalled(packageName:String,checkActive:()->Unit = {}):Boolean =
        installedApplications(checkActive).any { checkActive();it.packageName==packageName }
    fun applicationSetExists(id:String):Boolean = applicationSetExists(id) {}
    fun applicationSetExists(id:String,checkActive:()->Unit):Boolean {
        checkActive()
        val settings=applicationSetSettings(checkActive)
        val exists=ApplicationSetCapabilities.isBuiltin(id) || settings.find(id)!=null
        checkActive()
        return exists
    }
    fun applicationSetPackages(id:String,checkActive:()->Unit = {}):List<String> {
        checkActive()
        val settings=applicationSetSettings(checkActive)
        require(ApplicationSetCapabilities.name(settings,id)!=null) { "应用集不存在：$id" }
        val apps=if(ApplicationSetCapabilities.isBuiltin(id))installedApplications(checkActive)else emptyList()
        checkActive()
        return ApplicationSetCapabilities.packageNames(settings,id,apps)
    }
    fun applicationSetPackages(ids:Collection<String>,checkActive:()->Unit = {},maxPackages:Int = ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS):List<String> {
        require(ids.size<=ApplicationSetCapabilities.MAX_ACTION_SET_IDS) { "单次应用集操作过多" }
        require(maxPackages in 1..ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS) { "应用集合并预算无效" }
        checkActive()
        val settings=applicationSetSettings(checkActive)
        ids.forEach { checkActive();require(ApplicationSetCapabilities.name(settings,it)!=null) { "应用集不存在：$it" } }
        val apps=if(ids.any(ApplicationSetCapabilities::isBuiltin))installedApplications(checkActive)else emptyList()
        val result=LinkedHashSet<String>()
        ids.forEach { id ->
            checkActive()
            ApplicationSetCapabilities.packageNames(settings,id,apps).forEach { packageName ->
                checkActive();result+=packageName
                require(result.size<=maxPackages) { "应用与应用集成员超过 $maxPackages 个" }
            }
        }
        return result.toList()
    }
    fun applicationSetMembers(id:String,checkActive:()->Unit = {}):List<InstalledApplication> {
        checkActive()
        val settings=applicationSetSettings(checkActive)
        require(ApplicationSetCapabilities.name(settings,id)!=null) { "应用集不存在：$id" }
        return ApplicationSetCapabilities.members(settings,id,installedApplications(checkActive)).also { checkActive() }
    }
    fun applicationSetContains(id:String,packageName:String,checkActive:()->Unit = {}):Boolean {
        checkActive()
        val settings=applicationSetSettings(checkActive)
        val contains=if(!ApplicationSetCapabilities.isBuiltin(id))settings.find(id)?.packages?.contains(packageName) ?: false
            else ApplicationSetCapabilities.contains(settings,id,packageName,installedApplications(checkActive))
        checkActive()
        return contains
    }
}
