package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale
import java.util.UUID

@Serializable
data class ApplicationSet(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val packages: List<String> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val description: String = "",
) {
    val memberKeys: Set<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        HashSet<String>((packages.size / 0.75f).toInt() + 1).apply { addAll(packages) }
    }
}

@Serializable
data class ApplicationSetsSettings(val sets: List<ApplicationSet> = emptyList()) {
    fun validate(): ApplicationSetsSettings {
        require(sets.size <= ApplicationSetCapabilities.MAX_SETS) { "应用集数量超过上限" }
        require(sets.map { it.id }.all { ApplicationSetCapabilities.validId(it) && !ApplicationSetCapabilities.isBuiltin(it) } &&
            sets.map { it.id }.distinct().size == sets.size) { "应用集 ID 无效或重复" }
        val names = sets.map { it.name.trim().lowercase(Locale.ROOT) }
        require(sets.map { it.name }.all { it == it.trim() } &&
            names.all { it.isNotBlank() && it.length <= ApplicationSetCapabilities.MAX_NAME_LENGTH } && names.distinct().size == names.size) {
            "应用集名称为空、未规范化、过长或重复"
        }
        var packageCount = 0
        sets.forEach { set ->
            require(set.description.length <= ApplicationSetCapabilities.MAX_DESCRIPTION_LENGTH) { "应用集描述过长" }
            require(set.packages.size <= ApplicationSetCapabilities.MAX_PACKAGES_PER_SET) { "单个应用集成员过多" }
            packageCount += set.packages.size
            require(packageCount <= ApplicationSetCapabilities.MAX_TOTAL_PACKAGES) { "应用集成员总数超过上限" }
            require(set.packages.distinct().size == set.packages.size && set.packages.all(ApplicationReference::validApplication)) { "应用集含无效或重复包名" }
            require(set.createdAt >= 0 && set.updatedAt >= set.createdAt) { "应用集时间戳无效" }
        }
        return this
    }

    val scopedIds: Set<String> by lazy { sets.filter { set -> set.packages.any { '@' in it } }.mapTo(HashSet()) { it.id } }
    private val byId by lazy(LazyThreadSafetyMode.PUBLICATION) {
        HashMap<String, ApplicationSet>((sets.size / 0.75f).toInt() + 1).apply { sets.forEach { put(it.id, it) } }
    }
    fun find(id: String): ApplicationSet? = byId[id]
}

object ApplicationSetCapabilities {
    const val ALL = "all"
    const val SYSTEM = "system"
    const val USER = "user"
    const val XPOSED = "xposed"
    const val CREATE = "system.app.set.create"
    const val RENAME = "system.app.set.rename"
    const val ADD = "system.app.set.add"
    const val REMOVE = "system.app.set.remove"
    const val DELETE = "system.app.set.delete"
    const val EXISTS = "system.app.set.exists"
    const val CONTAINS = "system.app.set.contains"
    const val INSTALLED = "system.app.installed"
    const val ITERATE = "flow.application-set"
    const val MAX_SETS = 128
    const val MAX_NAME_LENGTH = 64
    const val MAX_DESCRIPTION_LENGTH = 4096
    const val MIN_RUNTIME_VERSION = 61
    const val PROFILE_RUNTIME_VERSION = 69
    const val MAX_PACKAGES_PER_SET = 4096
    const val MAX_TOTAL_PACKAGES = 32768
    const val MAX_ACTION_PACKAGES = 256
    const val MAX_ACTION_SET_IDS = 128
    const val MAX_INSTALLED_APPLICATIONS = 8192
    const val MAX_PACKAGE_NAME_LENGTH = 255
    const val MAX_PACKAGE_INPUT_LENGTH = 32768
    private val idPattern = Regex("[A-Za-z0-9_-]{1,64}")
    val actions = setOf(CREATE, RENAME, ADD, REMOVE, DELETE)
    val conditions = setOf(EXISTS, CONTAINS, INSTALLED)
    val providers = actions + conditions

    val builtins = listOf(
        BuiltinApplicationSet(ALL, "全部应用"),
        BuiltinApplicationSet(SYSTEM, "系统应用"),
        BuiltinApplicationSet(USER, "用户应用"),
        BuiltinApplicationSet(XPOSED, "Xposed 模块"),
    )

    fun validId(value: String) = idPattern.matches(value)
    fun isBuiltin(id: String) = builtins.any { it.id == id }
    fun name(settings: ApplicationSetsSettings, id: String): String? = builtins.firstOrNull { it.id == id }?.name ?: settings.find(id)?.name

    fun packageNames(settings: ApplicationSetsSettings, id: String, applications: List<InstalledApplication>): List<String> = when(id) {
        ALL -> applications.map { it.packageName }
        SYSTEM -> applications.asSequence().filter { it.isSystem }.map { it.packageName }.toList()
        USER -> applications.asSequence().filterNot { it.isSystem }.map { it.packageName }.toList()
        XPOSED -> applications.asSequence().filter { it.isXposedModule }.map { it.packageName }.toList()
        else -> settings.find(id)?.packages.orEmpty()
    }

    fun members(settings: ApplicationSetsSettings, id: String, applications: List<InstalledApplication>, userId: Int = applications.firstOrNull()?.userId ?: 0): List<InstalledApplication> {
        return when(id) {
            ALL -> applications
            SYSTEM -> applications.filter { it.isSystem }
            USER -> applications.filterNot { it.isSystem }
            XPOSED -> applications.filter { it.isXposedModule }
            else -> {
                val installed = applications.associateBy { it.packageName }
                settings.find(id)?.packages.orEmpty().map { packageName ->
                    installed[packageName] ?: InstalledApplication(packageName,packageName,isSystem=false,userId=userId,isInstalled=false)
                }
            }
        }
    }

    fun contains(settings: ApplicationSetsSettings, id: String, packageName: String, applications: List<InstalledApplication>): Boolean = when(id) {
        ALL -> applications.any { it.packageName == packageName }
        SYSTEM -> applications.any { it.packageName == packageName && it.isSystem }
        USER -> applications.any { it.packageName == packageName && !it.isSystem }
        XPOSED -> applications.any { it.packageName == packageName && it.isXposedModule }
        else -> settings.find(id)?.packages?.contains(packageName) == true
    }

    fun packages(value: String, allowEmpty: Boolean = false): List<String> {
        require(value.length <= MAX_PACKAGE_INPUT_LENGTH) { "应用包名输入超过预算" }
        val rows=ArrayList<String>()
        value.lineSequence().map(String::trim).filter(String::isNotEmpty).forEach { row ->
            require(rows.size<MAX_ACTION_PACKAGES) { "单次应用集操作最多处理 $MAX_ACTION_PACKAGES 个应用" }
            rows+=row
        }
        return packages(rows,allowEmpty)
    }

    fun packages(values: Collection<String>, allowEmpty: Boolean = false): List<String> {
        require(values.size<=MAX_ACTION_PACKAGES) { "单次应用集操作最多处理 $MAX_ACTION_PACKAGES 个应用" }
        var inputLength=0
        val rows=ArrayList<String>(values.size)
        values.forEachIndexed { index,value ->
            require(value.length<=ApplicationReference.MAX_LENGTH) { "应用包名过长" }
            inputLength+=value.length+if(index>0)1 else 0
            require(inputLength<=MAX_PACKAGE_INPUT_LENGTH) { "应用包名输入超过预算" }
            value.trim().takeIf(String::isNotEmpty)?.let(rows::add)
        }
        require(allowEmpty || rows.isNotEmpty()) { "请选择应用或填写包名" }
        rows.forEach { require(ApplicationReference.validApplication(it)) { "无效应用包名：$it" } }
        return rows.distinct()
    }

    fun parsePackageDraft(value:String):List<String> {
        require(value.length<=MAX_PACKAGE_INPUT_LENGTH) { "应用包名输入超过预算" }
        return validatePackageDraft(value.lineSequence().map(String::trim).filter(String::isNotEmpty).distinct().toList())
    }

    fun validatePackageDraft(values:List<String>):List<String> {
        require(values.size<=MAX_PACKAGES_PER_SET) { "单个应用集成员过多" }
        require(values.distinct().size==values.size) { "应用集成员重复" }
        var inputLength=0
        values.forEachIndexed { index,value ->
            require(value.isNotBlank() && value==value.trim() && value.length<=ApplicationReference.MAX_LENGTH &&
                value.substringBefore('@').length<=MAX_PACKAGE_NAME_LENGTH) { "应用包名草稿无效或过长" }
            inputLength+=value.length+if(index>0)1 else 0
            require(inputLength<=MAX_PACKAGE_INPUT_LENGTH) { "应用包名输入超过预算" }
        }
        return values
    }

    private fun memberKey(value: String, owner: ApplicationProfileKey?): String =
        if (owner != null && '@' !in value) owner.qualify(value) else value

    fun create(settings: ApplicationSetsSettings, name: String, packages: List<String> = emptyList(), id: String = UUID.randomUUID().toString(), description: String = "", owner: ApplicationProfileKey? = null): ApplicationSetsSettings {
        require(settings.find(id) == null && !isBuiltin(id)) { "应用集 ID 已存在" }
        val next = ApplicationSet(id = id, name = name.trim(), packages = packages.distinctBy { memberKey(it, owner) }, description = description).let { settings.copy(sets = settings.sets + it) }
        return next.validate()
    }

    fun rename(settings: ApplicationSetsSettings, id: String, name: String): ApplicationSetsSettings {
        require(!isBuiltin(id)) { "内置应用集不可修改" }
        val current=settings.find(id) ?: error("应用集不存在")
        val normalized=name.trim()
        if(current.name==normalized)return settings
        return settings.copy(sets = settings.sets.map { if (it.id == id) it.copy(name = normalized, updatedAt = maxOf(System.currentTimeMillis(),it.createdAt)) else it }).validate()
    }

    fun add(settings: ApplicationSetsSettings, id: String, packages: List<String>, owner: ApplicationProfileKey? = null): ApplicationSetsSettings {
        require(!isBuiltin(id)) { "内置应用集为只读" }
        val current = settings.find(id) ?: error("应用集不存在")
        val known = current.packages.mapTo(HashSet()) { memberKey(it, owner) }
        val nextPackages = current.packages + packages.filter { known.add(memberKey(it, owner)) }
        if (nextPackages == current.packages) return settings.validate()
        return settings.copy(sets = settings.sets.map { set ->
            if (set.id == id) set.copy(packages = nextPackages, updatedAt = maxOf(System.currentTimeMillis(), set.createdAt)) else set
        }).validate()
    }

    fun remove(settings: ApplicationSetsSettings, id: String, packages: Set<String>, owner: ApplicationProfileKey? = null): ApplicationSetsSettings {
        require(!isBuiltin(id)) { "内置应用集为只读" }
        val current = settings.find(id) ?: error("应用集不存在")
        val removed = packages.mapTo(HashSet()) { memberKey(it, owner) }
        val nextPackages = current.packages.filterNot { memberKey(it, owner) in removed }
        if (nextPackages == current.packages) return settings.validate()
        return settings.copy(sets = settings.sets.map { set ->
            if (set.id == id) set.copy(packages = nextPackages, updatedAt = maxOf(System.currentTimeMillis(), set.createdAt)) else set
        }).validate()
    }

    fun delete(settings: ApplicationSetsSettings, id: String): ApplicationSetsSettings {
        require(!isBuiltin(id)) { "内置应用集不可删除" }
        check(settings.find(id) != null) { "应用集不存在" }
        return settings.copy(sets = settings.sets.filterNot { it.id == id }).validate()
    }

    fun mergeDraft(
        baseline: ApplicationSetsSettings,
        working: ApplicationSetsSettings,
        current: ApplicationSetsSettings,
    ): ApplicationSetsSettings {
        baseline.validate(); working.validate(); current.validate()
        val before = baseline.sets.associateBy { it.id }
        val desired = working.sets.associateBy { it.id }
        val merged = current.sets.toMutableList()
        baseline.sets.forEach { original ->
            val next = desired[original.id]
            if (next == original) return@forEach
            val actual = merged.firstOrNull { it.id == original.id }
            if (next == null) {
                check(actual == null || actual == original) { "应用集在其他位置发生变化，请重新加载后再保存" }
                merged.removeAll { it.id == original.id }
            } else if (actual == null) {
                check(next == original) { "应用集已在其他位置删除" }
            } else {
                fun <T> mergeField(base: T, local: T, remote: T): T = when {
                    local == base -> remote
                    remote == base || remote == local -> local
                    else -> error("应用集在其他位置发生变化，请重新加载后再保存")
                }
                val combined = original.copy(
                    name = mergeField(original.name, next.name, actual.name),
                    description = mergeField(original.description, next.description, actual.description),
                    packages = mergeField(original.packages, next.packages, actual.packages),
                    updatedAt = maxOf(next.updatedAt, actual.updatedAt, original.createdAt),
                )
                val index = merged.indexOfFirst { it.id == original.id }
                merged[index] = combined
            }
        }
        working.sets.filter { it.id !in before }.forEach { added ->
            check(merged.none { it.id == added.id }) { "应用集 ID 已在其他位置使用" }
            merged += added
        }
        return current.copy(sets = merged).validate()
    }

    private fun text(key: String, label: String, value: String = "", multiline: Boolean = false) =
        ParameterField(key, label, defaultValue = JsonPrimitive(value), multiline = multiline)

    val definitions: List<CapabilityDefinition> by lazy {
        fun item(id: String, name: String, parameters: List<ParameterField>, description: String, outputs: String = ""): CapabilityDefinition =
            CapabilityDefinition(id = "builtin.$id", kind = CapabilityKind.ACTION, name = name, category = "应用集",
                description = description, keywords = listOf(name, "应用", "应用集", "包名"), icon = "material:Apps",
                parameters = parameters, script = ScriptNode(provider = id), outputs = outputs.ifBlank { "result：Boolean" }, createdAt = 0)

        val setId = text("setId", "应用集 ID")
        val packages = text("packageNames", "应用包名（每行一个）", multiline = true)
        listOf(
            item(CREATE, "创建应用集", listOf(text("name", "名称"), text("description", "描述", multiline = true), packages), "创建一个自定义应用集，可同时添加初始成员。", "applicationSetId：String"),
            item(RENAME, "重命名应用集", listOf(setId, text("name", "新名称")), "修改指定自定义应用集的名称；稳定应用集 ID 不变。"),
            item(ADD, "添加应用到应用集", listOf(setId, packages), "将指定包名加入自定义应用集；重复成员不会重复写入。"),
            item(REMOVE, "从应用集移除应用", listOf(setId, packages), "从自定义应用集中移除指定包名。"),
            item(DELETE, "删除应用集", listOf(setId), "删除指定自定义应用集。内置应用集不可变更。"),
            CapabilityDefinition(id = "builtin.$EXISTS", kind = CapabilityKind.CONDITION, name = "应用集存在", category = "应用集",
                description = "判断指定的内置或自定义应用集是否存在。", keywords = listOf("应用集", "存在", "set"), icon = "material:Apps",
                parameters = listOf(setId), script = ScriptNode(provider = EXISTS), outputs = "result：Boolean", createdAt = 0),
            CapabilityDefinition(id = "builtin.$CONTAINS", kind = CapabilityKind.CONDITION, name = "应用集包含应用", category = "应用集",
                description = "按包名及其所属用户判断应用是否属于应用集。内置集合按选定用户的应用信息计算；未指定用户时使用当前执行用户。", keywords = listOf("应用集", "包含", "成员", "包名"), icon = "material:Apps",
                parameters = listOf(setId, text("packageName", "应用包名")), script = ScriptNode(provider = CONTAINS), outputs = "result：Boolean", createdAt = 0),
            CapabilityDefinition(id = "builtin.$INSTALLED", kind = CapabilityKind.CONDITION, name = "应用已安装", category = "应用集",
                description = "判断指定应用是否安装在其所属用户下；未指定用户时使用当前执行用户。", keywords = listOf("应用", "安装", "存在", "包名"), icon = "material:Apps",
                parameters = listOf(text("packageName", "应用包名")), script = ScriptNode(provider = INSTALLED), outputs = "result：Boolean", createdAt = 0),
        )
    }

    fun values(node: ScriptNode): Map<String, JsonPrimitive> {
        val definition=definitions.firstOrNull { it.script?.provider==node.provider } ?: error("未知应用集能力")
        val raw=definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters + node.component?.arguments.orEmpty()
        require(raw.keys.all { key -> definition.parameters.any { it.key==key } }) { "未知应用集参数" }
        return raw.mapValues { (key,value) ->
            require(value is JsonPrimitive && value.isString && value.content.length<=32768) { "$key 需要有界文本" }
            value
        }
    }

    fun validate(node: ScriptNode, deferred: Boolean = false, template: Boolean = false) {
        val values=values(node).mapValues { it.value.content }
        fun isDynamic(value:String)=deferred && InputReferences.mayDeferValidation(value)
        fun omitted(value:String)=template && value.isEmpty()
        when(node.provider) {
            CREATE -> {
                val name=values.getValue("name")
                require(values.getValue("description").length <= MAX_DESCRIPTION_LENGTH) { "应用集描述过长" }
                require(omitted(name) || isDynamic(name) || name.isNotBlank() && name.trim().length<=MAX_NAME_LENGTH) { "请输入不超过 $MAX_NAME_LENGTH 字的应用集名称" }
                val packages=values.getValue("packageNames")
                if(packages.isNotBlank()) {
                    val rows=packages.lines().map(String::trim).filter(String::isNotEmpty)
                    require(rows.size<=MAX_ACTION_PACKAGES) { "单次应用集操作最多处理 $MAX_ACTION_PACKAGES 个应用" }
                    rows.forEach { require(isDynamic(it) || ApplicationReference.validApplication(it)) { "无效应用包名：$it" } }
                }
            }
            RENAME -> {
                val id=values.getValue("setId");val name=values.getValue("name")
                require(omitted(id) || isDynamic(id) || validId(id) && !isBuiltin(id)) { "请选择可修改的自定义应用集" }
                require(omitted(name) || isDynamic(name) || name.isNotBlank() && name.trim().length<=MAX_NAME_LENGTH) { "请输入不超过 $MAX_NAME_LENGTH 字的应用集名称" }
            }
            ADD, REMOVE -> {
                val id=values.getValue("setId")
                require(omitted(id) || isDynamic(id) || validId(id) && !isBuiltin(id)) { "请选择可修改的自定义应用集" }
                val rows=values.getValue("packageNames").lines().map(String::trim).filter(String::isNotEmpty)
                require(omitted(values.getValue("packageNames")) || rows.size in 1..MAX_ACTION_PACKAGES) { "请选择 1 至 $MAX_ACTION_PACKAGES 个应用" }
                rows.forEach { require(isDynamic(it) || ApplicationReference.validApplication(it)) { "无效应用包名：$it" } }
            }
            DELETE -> {
                val id=values.getValue("setId")
                require(omitted(id) || isDynamic(id) || validId(id) && !isBuiltin(id)) { "请选择可删除的自定义应用集" }
            }
            EXISTS -> {
                val id=values.getValue("setId")
                require(omitted(id) || isDynamic(id) || ApplicationReference.set(id) != null) { "请输入有效应用集 ID" }
            }
            CONTAINS -> {
                val id=values.getValue("setId");val pkg=values.getValue("packageName")
                require(omitted(id) || isDynamic(id) || ApplicationReference.set(id) != null) { "请输入有效应用集 ID" }
                require(omitted(pkg) || isDynamic(pkg) || ApplicationReference.validApplication(pkg)) { "请输入有效应用包名" }
            }
            INSTALLED -> {
                val pkg=values.getValue("packageName")
                require(omitted(pkg) || isDynamic(pkg) || ApplicationReference.validApplication(pkg)) { "请输入有效应用包名" }
            }
            else -> error("未知应用集能力")
        }
    }

    fun resolve(node: ScriptNode, source: InputReferences.Source): Map<String,String> = values(node).mapValues { (key,value) ->
        val resolved=InputReferences.resolve(value.content,source).value
        when(resolved) {
            is String,is Number -> resolved.toString()
            is List<*> -> {
                require(key=="packageNames" && resolved.size<=MAX_ACTION_PACKAGES && resolved.all { it is String }) {
                    "$key 的引用需要文本或有界文本列表"
                }
                resolved.joinToString("\n")
            }
            else -> error("$key 的引用需要文本或数字")
        }
    }
}

data class BuiltinApplicationSet(val id: String, val name: String)

data class InstalledApplication(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val isXposedModule: Boolean = false,
    val userId: Int = 0,
    val isInstalled: Boolean = true,
    val profile: ApplicationProfileKey? = null,
)
