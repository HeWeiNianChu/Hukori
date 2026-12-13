package com.hewei.hukori.hook

import android.content.Context
import com.google.protobuf.ByteString
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.ApplicationSetReadView
import com.hewei.hukori.runtime.ApplicationSetTargetIndex
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.RuntimeData
import com.hewei.hukori.runtime.RuleSwitchSnapshot
import com.hewei.hukori.runtime.RuleSwitchState
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P

internal class SystemRuntimeData(private val users:UserStores,private val user:()->Int,
    private val systemVariables:SystemVariables,private val changed:(Int,P.Commit)->Unit,
    private val applicationDirectory:SystemApplicationDirectory, private val profiles:SystemDirectoryProfiles) : RuntimeData,AutoCloseable {
    override val variables get()=systemVariables.registry(user())
    override fun observeRuleStates(ids: Set<String>, callback: (RuleSwitchSnapshot) -> Unit): AutoCloseable = user().let { selected ->
        users.withUser(selected) { users.get(selected).store.observeRuleStates(ids) { snapshot ->
            callback(RuleSwitchSnapshot(snapshot.states.mapValues { (_, value) -> value?.let { RuleSwitchState(it.automatic, it.enabled) } },
                snapshot.revision, snapshot.failure))
        } }
    }
    override fun configuration():RuleSnapshot=configurationFor(user())
    private fun configurationFor(selected:Int):RuleSnapshot {
        return users.withUser(selected){
        val s=users.get(selected).store
        repeat(8){
        val generation=s.generation();val runtime=s.entry("settings","runtime")?.value?.toStringUtf8()?.let { Wire.json.decodeFromString<RuntimePreferences>(it) } ?: RuntimePreferences()
        val globals=systemVariables.registry(selected).values(systemVariables.registry(selected).global)
        if(s.generation()==generation)return@withUser RuleSnapshot(generation=generation,runtime=runtime,globals=globals)
        }
        throw StoreException("configuration_busy")
        }
    }
    fun appearance():AppearancePreferences=user().let { selected -> users.withUser(selected) {
        users.get(selected).store.entry("settings","appearance")?.value?.toStringUtf8()?.let { Wire.json.decodeFromString<AppearancePreferences>(it) } ?: AppearancePreferences()
    } }
    override fun variable(name:String)=variables.cell(variables.global,name)?.definition
    override fun rule(id:String)=user().let{selected->users.withUser(selected){users.get(selected).store.rule(id)?.let(RuleCodec::decode)}}
    override fun executableRule(id:String)=user().let { selected -> users.withUser(selected) {
        val store=users.get(selected).store
        store.rule(id)?.let(RuleCodec::decode)?.let { rule -> CapabilityRules.resolveForRuntime(rule){CapabilityCatalog.definition(store,it)} }
    } }
    override fun query(command:Boolean,title:String,description:String?):List<String> = user().let{selected->users.withUser(selected){
        val s=users.get(selected).store
        var q=P.Query.newBuilder().setKind(if(command)1 else 2).setText(title).setLimit(200).build();val ids=ArrayList<String>()
        do {
            val page=s.query(q)
            ids+=page.cardsList.filter { it.name.contains(title) && (description==null||it.description.contains(description)) }.map { it.id }
            q=q.toBuilder().setCursor(page.nextCursor).build()
        } while(!q.cursor.isEmpty)
        ids
    }}
    override fun setEnabled(id:String,enabled:Boolean) { setEnabledOperation(id,if(enabled)"ENABLE" else "DISABLE") }
    override fun setEnabledOperation(id:String,operation:String):Boolean {
        val selected=user()
        val result=users.withUser(selected,exclusive=true) {
            val store=users.get(selected).store
            val generation=store.generation()
            val rule=store.rule(id)?.let(RuleCodec::decode) ?: error("指令不存在")
            require(!rule.isCommand){"请选择自动指令"}
            check(user()==selected){"execution_scope_changed"}
            val enabled=when(operation){"ENABLE"->true;"DISABLE"->false;"TOGGLE"->!rule.enabled;else->error("启用操作无效")}
            enabled to if(enabled==rule.enabled)null else store.commit(P.Mutation.newBuilder().setExpectedGeneration(generation)
                .addUpserts(RuleCodec.encode(rule.copy(enabled=enabled))).build())
        }
        result.second?.let { changed(selected,it) }
        return result.first
    }
    override fun updateVariables(change:(Map<String,VariableValue>)->Map<String,VariableValue>) {
        val selected=user();val r=systemVariables.registry(selected)
        r.persistenceBarrier {
            check(user()==selected){"execution_scope_changed"}
            val before=r.values(r.global);val after=change(before)
            after.forEach{(name,value)->VariableValues.name(name);VariableValues.validate(value)}
            (before.keys-after.keys).forEach{r.delete(r.global,it)}
            after.forEach{(name,value)->if(before[name]!=value)r.define(r.global,name,value)}
        }
    }

    override fun applicationSetSettings():ApplicationSetsSettings = applicationSetSettings {}
    override fun applicationSetSettings(checkActive:()->Unit):ApplicationSetsSettings {
        checkActive()
        val selected=user()
        val settings=applicationSetSettings(selected)
        checkActive()
        check(user()==selected) { "execution_scope_changed" }
        return settings
    }
    override fun applicationSetExists(id:String,checkActive:()->Unit):Boolean {
        checkActive()
        val selected=user()
        val ref = requireNotNull(ApplicationReference.set(id)) { "应用集标识无效" }
        val exists = if (ApplicationSetCapabilities.isBuiltin(ref.name)) {
            ref.profile == null || profiles.scope(selected).profiles.any { it.key == ref.profile }
        } else applicationSetSettings(selected).find(ref.name) != null
        checkActive()
        check(user()==selected) { "execution_scope_changed" }
        return exists
    }
    private fun applicationSetSettings(selected:Int):ApplicationSetsSettings = applicationSetTargetSettings(selected).second
    fun applicationSetTargetSettings(selected:Int):Pair<Long,ApplicationSetsSettings> {
        return users.withUser(selected) {
            val store=users.get(selected).store
            repeat(8) {
                val generation=store.generation()
                val settings=readApplicationSets(store)
                if(store.generation()==generation) return@withUser generation to settings
            }
            throw StoreException("application_sets_busy")
        }
    }

    override fun mutateApplicationSets(change:(ApplicationSetsSettings)->ApplicationSetsSettings):ApplicationSetsSettings =
        mutateSets(user(), change)

    override fun mutateApplicationMembers(change: (ApplicationSetsSettings, ApplicationProfileKey?) -> ApplicationSetsSettings): ApplicationSetsSettings {
        val selected = user()
        val owner = profiles.scope(selected).owner.key
        return mutateSets(selected) { change(it, owner) }
    }

    private fun mutateSets(selected: Int, change: (ApplicationSetsSettings) -> ApplicationSetsSettings): ApplicationSetsSettings {
        return users.withUser(selected,exclusive=true) {
            val store=users.get(selected).store
            repeat(8) {
                check(user()==selected) { "execution_scope_changed" }
                val generation=store.generation()
                val before=readApplicationSets(store)
                if(store.generation()!=generation) return@repeat
                val after=change(before).validate()
                if(after==before) return@withUser after
                val put=P.Entry.newBuilder().setDomain("settings").setKey(APPLICATION_SETS_KEY)
                    .setValue(ByteString.copyFromUtf8(Wire.json.encodeToString(after))).build()
                try {
                    val commit=store.commit(P.Mutation.newBuilder().setExpectedGeneration(generation).addPuts(put).build())
                    check(commit.durable) { "应用集保存尚未落盘" }
                    changed(selected,commit)
                    check(user()==selected) { "execution_scope_changed" }
                    return@withUser after
                } catch(error:StoreException) {
                    if(error.code!="conflict") throw error
                }
            }
            throw StoreException("application_sets_busy")
        }
    }

    private fun <T> readApps(selected: Int, checkActive: () -> Unit, sets: Boolean = true,
        block: (ApplicationSetReadView, com.hewei.hukori.ipc.ApplicationDirectoryWire.Scope) -> T): T {
        fun checkOwner() { checkActive(); check(user() == selected) { "execution_scope_changed" } }
        checkOwner()
        val scope = profiles.scope(selected)
        val settings = if (sets) applicationSetSettings(selected) else ApplicationSetsSettings()
        val view = ApplicationSetReadView(settings, scope.owner.key, scope.profiles.associate { it.key to it.userId },
            { target, modules -> applicationDirectory.indexedSnapshot(target, ::checkOwner, modules) }, ::checkOwner)
        val result = block(view, scope)
        checkOwner()
        val used = view.participating + scope.owner.key
        val current = profiles.scope(selected).profiles
        if (!scope.profiles.filter { it.key in used }.all { it in current })
            throw CapabilityUnavailable("应用资料已变更")
        return result
    }

    override fun installedApplications(checkActive:()->Unit):List<InstalledApplication> = readApps(user(), checkActive, false) { _, scope ->
        applicationDirectory.snapshot(scope.owner.userId, checkActive).map { it.copy(profile = scope.owner.key) }
    }
    override fun applicationInstalled(packageName:String,checkActive:()->Unit):Boolean =
        readApps(user(), checkActive, false) { view, _ -> view.installed(packageName) }

    override fun scopedApplicationTargets(selected: Int, explicit: List<String>, ids: List<String>, provider: String,
        checkActive: () -> Unit): ScopedApplicationTargets = readApps(selected, checkActive, sets = ids.isNotEmpty()) { view, scope ->
        val targets = view.expand(explicit, ids, ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS)
        val idsByKey = scope.profiles.associate { it.key to it.userId }
        val groups = targets.groupBy({ idsByKey.getValue(requireNotNull(it.profile)) }, { it.name })
        val participating = scope.profiles.filter { it.userId in groups || it == scope.owner }
        val validate = {
            checkActive(); check(user() == selected) { "execution_scope_changed" }
            val current = profiles.scope(selected).profiles
            if (!participating.all { it in current })
                throw CapabilityUnavailable("执行目标所属资料已变更")
            val executionUsers = if (provider == ApplicationActions.CLEAR_BACKGROUND) setOf(selected) else groups.keys
            if (!executionUsers.all { profiles.canExecute(selected, it, provider) })
                throw CapabilityUnavailable("目标用户未授权应用自动化操作")
        }
        validate()
        ScopedApplicationTargets(selected, groups, validate)
    }

    override fun scopedApplicationReferences(selected: Int, references: List<ApplicationReference>, provider: String,
        ownerOnly: Boolean, checkActive: () -> Unit): ScopedApplicationTargets {
        checkActive(); check(user() == selected) { "execution_scope_changed" }
        val scope = profiles.scope(selected)
        val users = scope.profiles.associate { it.key to it.userId }
        val groups = references.groupBy({ ref ->
            users[ref.profile ?: scope.owner.key] ?: throw CapabilityUnavailable("目标所属资料不可用，请重新选择")
        }, { it.name }).mapValues { (_, names) -> names.distinct() }
        val participating = scope.profiles.filter { it.userId in groups || it == scope.owner }
        val validate = {
            checkActive(); check(user() == selected) { "execution_scope_changed" }
            val current = profiles.scope(selected).profiles
            if (!participating.all { it in current })
                throw CapabilityUnavailable("执行目标所属资料已变更")
            val executionUsers = if (ownerOnly) setOf(selected) else groups.keys
            if (!executionUsers.all { profiles.canExecute(selected, it, provider) })
                throw CapabilityUnavailable("目标用户未授权应用自动化操作")
        }
        validate()
        return ScopedApplicationTargets(selected, groups, validate)
    }

    // Legacy package-only scripts describe the execution user's apps; never retarget a foreign member.
    override fun applicationSetPackages(id:String,checkActive:()->Unit):List<String> =
        readApps(user(), checkActive) { view, scope ->
            view.expand(emptyList(), listOf(id), ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS)
                .filter { it.profile == scope.owner.key }.map { it.name }
        }
    override fun applicationSetPackages(ids:Collection<String>,checkActive:()->Unit,maxPackages:Int):List<String> =
        applicationSetPackages(user(),ids,checkActive,maxPackages)

    fun applicationSetPackages(userId:Int,ids:Collection<String>,checkActive:()->Unit,maxPackages:Int):List<String> =
        readApps(userId, checkActive) { view, scope ->
            view.expand(emptyList(), ids, maxPackages).map {
                require(it.profile == scope.owner.key) { "执行器无法处理所选资料，已停止" }; it.name
            }
        }
    override fun applicationSetMembers(id:String,checkActive:()->Unit):List<InstalledApplication> =
        readApps(user(), checkActive) { view, _ -> view.members(id) }
    override fun applicationSetContains(id:String,packageName:String,checkActive:()->Unit):Boolean =
        readApps(user(), checkActive) { view, _ -> view.contains(id, packageName) }

    fun prepareApplicationSetIndex(selected: Int, required: Set<String>, settings: ApplicationSetsSettings, revision: Long): ApplicationSetTargetIndex {
        check(user() == selected) { "execution_scope_changed" }
        val scope = profiles.scope(selected)
        val authorized = scope.profiles
        val foreignEvents = if (authorized.size > 1) profiles.observableEvents() else emptySet()
        val rights = authorized.filter { it != scope.owner }.associate { it.userId to foreignEvents }
        val keys = authorized.associate { it.userId to it.key }
        val presets = mutableMapOf<String, Set<String>>()
        val valid = mutableMapOf<String, () -> Boolean>()
        var ownerDir: SystemApplicationDirectory.Prepared? = null
        for ((profile, refs) in required.mapNotNull { text ->
            val ref = ApplicationReference.set(text) ?: return@mapNotNull null
            if (!ApplicationSetCapabilities.isBuiltin(ref.name)) return@mapNotNull null
            val row = authorized.find { it.key == (ref.profile ?: scope.owner.key) } ?: return@mapNotNull null
            row to ref
        }.groupBy({ it.first }, { it.second })) {
            val prepared = applicationDirectory.preparedSnapshot(profile.userId, refs.any { it.name == ApplicationSetCapabilities.XPOSED })
            val snapshot = prepared.snapshot
            if (profile == scope.owner) ownerDir = prepared
            if (!snapshot.ready) continue
            for (ref in refs) {
                val key = ref.profile?.qualify(ref.name) ?: continue
                if (ref.name == ApplicationSetCapabilities.XPOSED && !snapshot.modulesReady) continue
                presets[key] = ApplicationSetCapabilities.packageNames(settings, ref.name, snapshot.rows.applications).toSet()
                valid[key] = prepared.isCurrent
            }
        }
        check(user() == selected) { "execution_scope_changed" }
        check(profiles.scope(selected) == scope) { "应用资料在准备期间发生变更" }
        val ordinary = ownerDir?.snapshot
        return ApplicationSetTargetIndex(selected, settings, ordinary?.takeIf { it.ready }?.rows?.applications,
            ordinary?.modulesReady == true, revision, ownerDir?.isCurrent ?: { false }).withProfiles(keys, presets, valid, rights)
    }

    fun invalidateApplicationUser() = applicationDirectory.invalidateUser()

    // Keep parsed settings and member indexes while the immutable store value is unchanged.
    private var cachedStore: RuleStore? = null
    private var cachedValue: ByteString? = null
    private var cachedSets = ApplicationSetsSettings()
    @Synchronized private fun readApplicationSets(store:RuleStore):ApplicationSetsSettings {
        val bytes = store.entry("settings", APPLICATION_SETS_KEY)?.value
        if (cachedStore !== store || cachedValue != bytes) {
            val parsed = bytes?.let { Wire.json.decodeFromString<ApplicationSetsSettings>(it.toStringUtf8()).validate() } ?: ApplicationSetsSettings()
            cachedSets = parsed; cachedValue = bytes; cachedStore = store
        }
        return cachedSets
    }

    override fun close() {
        synchronized(this) { cachedStore = null; cachedValue = null; cachedSets = ApplicationSetsSettings() }
        applicationDirectory.close()
    }

    private companion object { const val APPLICATION_SETS_KEY="application-sets" }
}
