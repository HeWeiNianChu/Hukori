package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** Application identity is package + execution user, never merely a shared UID. */
object ApplicationCapabilities {
    const val START_PROCESS = "application.start_process"
    const val LAUNCH = "application.launch"
    const val PROCESS_RUNNING = "application.process_running"
    const val RUNNING = "application.running"
    const val FOREGROUND = "application.foreground"
    const val MIN_RUNTIME_VERSION = 54
    val actions = setOf(START_PROCESS, LAUNCH)
    val conditions = setOf(PROCESS_RUNNING, RUNNING, FOREGROUND)
    val providers = actions + conditions
    private val packagePattern = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")
    private val processPattern = Regex("[A-Za-z_][A-Za-z0-9_.]*(?::[A-Za-z0-9_.]+)?")
    fun providerOf(node: ScriptNode): String = node.provider.takeIf { it in providers }
        ?: node.component?.id?.substringAfter("builtin.action.")?.takeIf { it in providers }
        ?: node.component?.id?.substringAfter("builtin.condition.")?.takeIf { it in providers }.orEmpty()
    fun processName(packageName: String, value: String): String = if(value.startsWith(':')) packageName + value else value
    fun packages(plan: SystemControlPlan): List<String> = (plan.content as? ResolvedApplicationPackages)?.packages ?: plan.text("packageName").lines().map(String::trim).filter(String::isNotEmpty).distinct()
    fun sampleKey(plan: SystemControlPlan): Any = Triple(plan.provider, plan.values, plan.content)
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): SystemControlPlan {
        val definition = definitions.first { it.script?.provider == node.provider }
        val raw = definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
        require(raw.keys.all { key -> definition.parameters.any { it.key == key } }) { "未知应用参数" }
        val values = raw.mapValues { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= 32768) { "$key 需要文本" };value.content
        }
        definition.parameters.filter { it.type == ParameterType.CHOICE }.forEach {
            require(values[it.key] in it.choices) { "${it.label}无效" }
        }
        val plan = SystemControlPlan(node.provider, node.id, values)
        val targets = packages(plan)
        val many = node.provider == RUNNING || node.provider == FOREGROUND || node.provider == LAUNCH
        require(targets.size <= if(many)64 else 1) { if(many)"最多选择 64 个应用" else "请选择一个应用" }
        val sets = if(many) ApplicationActions.setIds(plan.text("applicationSetIds"), deferred) else emptyList()
        require(template || targets.isNotEmpty() || sets.isNotEmpty()) { "请选择应用或应用集" }
        targets.forEach { require(deferred && InputReferences.mayDeferValidation(it) || packagePattern.matches(it) || many && ApplicationReference.validApplication(it)) { "应用包名无效：$it" } }
        val process = plan.text("processName").trim()
        if(process.isNotEmpty() && !(deferred && InputReferences.mayDeferValidation(process))) {
            require(processPattern.matches(processName(targets.firstOrNull() ?: "app",process))) { "进程名无效" }
        }
        return plan
    }
    val definitions: List<CapabilityDefinition> by lazy {
        fun text(key: String, label: String, multiline: Boolean = false) = ParameterField(key,label,defaultValue=JsonPrimitive(""),multiline=multiline)
        fun choice(key: String, label: String, vararg choices: String) = ParameterField(key,label,ParameterType.CHOICE,defaultValue=JsonPrimitive(choices.first()),choices=choices.toList())
        fun item(id: String, name: String, description: String, fields: List<ParameterField>): CapabilityDefinition {
            val kind = if(id in actions) CapabilityKind.ACTION else CapabilityKind.CONDITION
            return CapabilityDefinition(id="builtin.${kind.name.lowercase()}.$id",kind=kind,name=name,
                category="应用",description=description,parameters=fields,
                script=ScriptNode(provider=id,timeoutMs=30_000),icon="material:Apps",keywords=listOf(name,"应用","进程"),createdAt=0)
        }
        val one = text("packageName","应用包名")
        val process = text("processName","进程名（留空为主进程）")
        val state = choice("state","状态","ON","OFF")
        val many = listOf(text("packageName","应用包名（每行一个）",true),
            text("applicationSetIds","应用集 ID（每行一个）",true),choice("combination","匹配方式","ANY","ALL"))
        val launchTargets = listOf(text("packageName","应用包名（每行一个）",true), text("applicationSetIds","应用集 ID（每行一个）",true))
        listOf(
            item(START_PROCESS,"启动进程","启动主进程或应用声明的普通进程，不打开界面。复用已有进程；成功表示系统接受请求，不保证就绪或保活。",listOf(one,process)),
            item(LAUNCH,"启动应用","打开所选应用或应用集的桌面启动入口；选择多个应用时按顺序启动。",launchTargets),
            item(PROCESS_RUNNING,"进程是否运行","按执行用户、包归属和精确进程名判断，包含后台进程；状态无法读取时报告不可用。",listOf(one,process,state)),
            item(RUNNING,"应用是否运行","应用所属任一进程正在运行即为运行，包含后台和缓存进程。读取失败不会当作未运行。",many+state),
            item(FOREGROUND,"应用是否在前台","判断应用是否有可见界面，包含分屏和画中画；可选择主显示或全部显示。",many+state+choice("display","显示范围","DEFAULT","ALL")),
        )
    }
}
