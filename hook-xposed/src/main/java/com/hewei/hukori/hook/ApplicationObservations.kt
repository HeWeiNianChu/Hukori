package com.hewei.hukori.hook

import com.hewei.hukori.model.ApplicationTriggers as A
import kotlinx.serialization.json.*

/** Serial-worker state. All inputs are immutable snapshots; no Android objects cross this boundary. */
internal class ApplicationObservations(private val capacity: Int = 8192, private val noticeBudget: Int = 4_194_304) {
    data class Owner(val packageName: String, val userId: Int)
    data class Event(val provider: String, val owner: Owner, val values: Map<String, JsonElement>, val truncated: Boolean = false)
    data class Activity(val token: Long, val owner: Owner, val component: String, val activityClass: String, val display: Int,
        val task: Int, val state: String, val visible: Boolean, val intentUri: String? = null)
    data class Process(val uid: Int, val pid: Int, val sequence: Long, val userId: Int, val name: String, val packageName: String, val packages: Set<String>) {
        val key get() = Triple(uid,pid,sequence)
        val owners get() = (packages + packageName).filter(String::isNotBlank).map { Owner(it,userId) }.toSet()
    }
    data class Notice(val key: String, val identity: Long, val owner: Owner, val id: Int, val tag: String?, val channel: String?,
        val title: String?, val text: String?, val ongoing: Boolean, val foregroundService: Boolean, val truncated: Boolean = false) {
        val characters get() = key.length+owner.packageName.length+(tag?.length ?: 0)+(channel?.length ?: 0)+(title?.length ?: 0)+(text?.length ?: 0)
        fun values() = mapOf("key" to JsonPrimitive(key), "notificationId" to JsonPrimitive(id), "tag" to json(tag), "channelId" to json(channel),
            "title" to json(title), "text" to json(text), "ongoing" to JsonPrimitive(ongoing), "foregroundService" to JsonPrimitive(foregroundService))
    }
    data class Task(val owner: Owner, val id: Int)
    data class Focus(val owner: Owner, val uid: Int, val client: String, val value: Int?) {
        val key get() = Triple(uid,owner.packageName,client)
    }
    data class Player(val id: Int, val uid: Int, val pid: Int, val state: Int)
    private val activities = HashMap<Long,Activity>()
    private val resumed = HashSet<Long>()
    private val stopped = HashSet<Long>()
    private var visible = emptyMap<Pair<Owner,String>,Int>()
    private val processes = LinkedHashMap<Triple<Int,Int,Long>,Process>()
    private val notices = HashMap<String,Notice>()
    private var noticeCharacters = 0
    private val tasks = HashMap<Pair<Int,Int>,Task>()
    private val focuses = HashMap<Triple<Int,String,String>,Focus>()
    private val players = HashMap<Int,Player>()
    private val windows = HashMap<Int,Owner?>()
    private val versions = HashMap<Owner,Long?>()
    private val completedUpdates = HashSet<Owner>()
    private fun <K,V> remember(map: MutableMap<K,V>, key: K, value: V, limit: Int = capacity): V? {
        check(key in map || map.size < limit) { "应用事件状态索引超出容量" }
        return map.put(key,value)
    }
    fun retire(group: String) {
        when (group) {
            A.ACTIVITY -> seedActivities(emptyList())
            A.PROCESS -> seedProcesses(emptyList())
            A.NOTIFICATION -> seedNotices(emptyList())
            A.TASK -> seedTasks(emptyList())
            A.WINDOW_FOCUS -> seedWindows(emptyMap())
            A.AUDIO_FOCUS -> seedFocus(emptyList())
            A.PLAYBACK -> seedPlayers(emptyList())
            A.PACKAGE -> seedVersions(emptyMap())
        }
    }
    fun clear() {
        activities.clear();resumed.clear();stopped.clear();visible=emptyMap();processes.clear();notices.clear()
        tasks.clear();focuses.clear();players.clear();windows.clear();versions.clear();completedUpdates.clear();noticeCharacters=0
    }
    companion object { fun json(value: String?): JsonElement = value?.let(::JsonPrimitive) ?: JsonNull }
    private fun event(provider: String, owner: Owner, kind: String, values: Map<String,JsonElement> = emptyMap(), truncated: Boolean = false) =
        Event(provider,owner,values + mapOf("packageName" to JsonPrimitive(owner.packageName), "event" to JsonPrimitive(kind)),truncated)
    private fun Activity.values() = mapOf("componentName" to JsonPrimitive(component), "activityClass" to JsonPrimitive(activityClass), "displayId" to JsonPrimitive(display), "taskId" to JsonPrimitive(task), "activityIntentUri" to json(intentUri))
    fun seedActivities(rows: List<Activity>) { activities.clear();resumed.clear();stopped.clear();rows.forEach { remember(activities,it.token,it);if(it.state=="RESUMED")resumed+=it.token;if(it.state=="STOPPED")stopped+=it.token };visible=visibility() }
    fun activity(row: Activity, acknowledged: Boolean = false, lifecycle: Boolean = true, stoppedAcknowledged: Boolean = false): List<Event> {
        val old = remember(activities,row.token,row)
        if(row.state != "RESUMED") resumed.remove(row.token)
        if(row.state != "STOPPED") stopped.remove(row.token)
        val events = mutableListOf<Event>()
        if(acknowledged && row.state=="RESUMED" && resumed.add(row.token)) events += event(A.ACTIVITY,row.owner,"RESUMED",row.values())
        if(stoppedAcknowledged && row.state=="STOPPED" && stopped.add(row.token)) events += event(A.ACTIVITY,row.owner,"STOPPED",row.values())
        if(lifecycle && row.state == "DESTROYED" && old?.state != row.state)
            events += event(A.ACTIVITY,row.owner,row.state,row.values())
        return events
    }
    fun removeActivity(token: Long) { activities.remove(token);resumed.remove(token);stopped.remove(token) }
    fun removeDisplayActivities(display: Int) {activities.values.filter {it.display==display}.map {it.token}.forEach(::removeActivity)}
    private fun visibility(): Map<Pair<Owner,String>,Int> = buildMap {
        activities.values.filter { it.visible && it.state != "DESTROYED" }.forEach { row ->
            val scopes=if(row.display==0) listOf("MAIN","ALL") else listOf("ALL")
            scopes.forEach { scope -> val key=row.owner to scope;put(key,(get(key) ?: 0)+1) }
        }
    }
    /** Called at the end of a surface-placement transaction, never once per Activity in a transition. */
    fun visibilityCommitted(): List<Event> {
        val next=visibility();val changed=(visible.keys+next.keys).filter { ((visible[it] ?: 0)>0) != ((next[it] ?: 0)>0) }
        val events=changed.groupBy { it.first to ((next[it] ?: 0)>0) }.map { (group, keys) ->
            event(A.VISIBILITY,group.first,if(group.second) "FOREGROUND" else "BACKGROUND",mapOf(
                "displayScopes" to JsonArray(keys.map { JsonPrimitive(it.second) }),
                "visibleActivityCount" to JsonPrimitive(keys.maxOf { next[it] ?: 0 })))
        }
        visible=next;return events
    }
    private fun Process.values() = mapOf("processName" to JsonPrimitive(name), "pid" to JsonPrimitive(pid), "uid" to JsonPrimitive(uid),
        "startSequence" to JsonPrimitive(sequence), "packages" to JsonArray(owners.map { JsonPrimitive(it.packageName) }))
    private fun runningOwners() = processes.values.flatMap { it.owners }.toSet()
    fun seedProcesses(rows: List<Process>) { processes.clear();rows.filter { it.pid>0 }.forEach { remember(processes,it.key,it) } }
    fun processStarted(row: Process): List<Event> {
        if(row.pid<=0 || processes[row.key]==row) return emptyList()
        val result=mutableListOf<Event>()
        processes.values.filter { it.uid==row.uid && it.pid==row.pid && it.key!=row.key }.toList().forEach { result+=processStopped(it) }
        val oldOwners=runningOwners();val old=remember(processes,row.key,row)
        if(old==null) result+=event(A.PROCESS,Owner(row.packageName,row.userId),"STARTED",row.values())
        if(old!=null) (oldOwners-runningOwners()).forEach { owner -> result+=event(A.RUNNING,owner,"STOPPED",row.values()+("packages" to JsonArray(listOf(JsonPrimitive(owner.packageName))))) }
        (row.owners-oldOwners).forEach { owner -> result+=event(A.RUNNING,owner,"STARTED",row.values()+ ("packages" to JsonArray(listOf(JsonPrimitive(owner.packageName))))) }
        return result
    }
    fun processMembership(row: Process): List<Event> = if(row.key in processes)processStarted(row) else emptyList()
    fun processStopped(row: Process): List<Event> {
        val old=processes[row.key] ?: return emptyList()
        val oldPlaying=playbackCounts()
        processes.remove(row.key)
        players.entries.removeAll { it.value.uid==old.uid && it.value.pid==old.pid }
        val nextPlaying=playbackCounts()
        val remaining=runningOwners()
        return buildList {
            add(event(A.PROCESS,Owner(old.packageName,old.userId),"STOPPED",old.values()))
            (old.owners-remaining).forEach { owner -> add(event(A.RUNNING,owner,"STOPPED",old.values()+ ("packages" to JsonArray(listOf(JsonPrimitive(owner.packageName)))))) }
            (oldPlaying.keys-nextPlaying.keys).forEach { owner -> add(event(A.PLAYBACK,owner,"STOPPED",mapOf("activePlayers" to JsonPrimitive(0)))) }
        }
    }
    private fun keepNotice(row: Notice) {
        val size=noticeCharacters-(notices[row.key]?.characters ?: 0)+row.characters
        check(size<=noticeBudget) { "通知状态索引超出内容预算" }
        remember(notices,row.key,row,minOf(capacity,4096));noticeCharacters=size
    }
    fun seedNotices(rows: List<Notice>) {notices.clear();noticeCharacters=0;rows.forEach(::keepNotice)}
    fun posted(row: Notice, previous: Notice?): List<Event> {
        val old=notices[row.key]
        if(old?.identity==row.identity) return emptyList()
        keepNotice(row)
        val before=previous ?: old
        return listOf(event(A.NOTIFICATION,row.owner,if(before==null) "POSTED" else "UPDATED",row.values()+ mapOf(
            "oldNotification" to (before?.values()?.let(::JsonObject) ?: JsonNull), "newNotification" to JsonObject(row.values())),row.truncated || before?.truncated==true))
    }
    fun removed(row: Notice, reason: Int): List<Event> {
        val old=notices[row.key] ?: return emptyList()
        if(old.identity!=row.identity) return emptyList()
        notices.remove(row.key);noticeCharacters-=old.characters
        return listOf(event(A.NOTIFICATION,row.owner,"REMOVED",row.values()+ mapOf("oldNotification" to JsonObject(row.values()),"newNotification" to JsonNull,
            "reason" to JsonPrimitive(reason),"reasonGroup" to JsonPrimitive(when(reason) {1,2,3->"USER";8,9->"APP";else->"SYSTEM"})),row.truncated))
    }
    fun seedTasks(rows: List<Task>) {tasks.clear();rows.forEach { remember(tasks,it.owner.userId to it.id,it) }}
    fun taskAdded(row: Task) {remember(tasks,row.owner.userId to row.id,row)}
    fun taskRemoved(row: Task): List<Event> {
        val old=tasks.remove(row.owner.userId to row.id) ?: return emptyList()
        return listOf(event(A.TASK,old.owner,"REMOVED",mapOf("taskId" to JsonPrimitive(old.id))))
    }
    fun seedWindows(rows: Map<Int,Owner?>) {windows.clear();rows.forEach { (key,value)->if(value!=null)remember(windows,key,value) }}
    fun window(display: Int, owner: Owner?): List<Event> {
        val old=if(owner==null)windows.remove(display) else remember(windows,display,owner)
        if(old==owner) return emptyList()
        val values=mapOf("displayId" to JsonPrimitive(display),"oldPackageName" to json(old?.packageName),"newPackageName" to json(owner?.packageName))
        return buildList {old?.let {add(event(A.WINDOW_FOCUS,it,"LOSS",values))};owner?.let {add(event(A.WINDOW_FOCUS,it,"GAIN",values))}}
    }
    fun releaseFocus(row: Focus, reason: String): List<Event> {
        val old=focuses[row.key] ?: return emptyList()
        return if((old.value ?: 0)>0)focus(row.copy(value=null),reason) else {focuses.remove(row.key);emptyList()}
    }
    fun seedFocus(rows: List<Focus>) {focuses.clear();rows.forEach { remember(focuses,it.key,it) }}
    fun focus(row: Focus, reason: String): List<Event> {
        val old=focuses[row.key]
        if(old?.value==row.value && (old!=null || row.value==null)) return emptyList()
        if(row.value==null) focuses.remove(row.key) else remember(focuses,row.key,row)
        return listOf(event(A.AUDIO_FOCUS,row.owner,if((row.value ?: 0)>0) "GAIN" else "LOSS",mapOf(
            "uid" to JsonPrimitive(row.uid),"clientId" to JsonPrimitive(row.client), "focusChange" to (row.value?.let(::JsonPrimitive) ?: JsonNull),
            "oldFocusChange" to (old?.value?.let(::JsonPrimitive) ?: JsonNull), "reason" to JsonPrimitive(reason))))
    }
    private fun playbackCounts(): Map<Owner,Int> = buildMap {
        players.values.filter {it.state==2}.forEach { player -> processes.values.firstOrNull {it.pid==player.pid && it.uid==player.uid}?.owners.orEmpty().forEach { owner -> put(owner,(get(owner) ?: 0)+1) } }
    }
    fun seedPlayers(rows: List<Player>) {players.clear();rows.forEach { remember(players,it.id,it) }}
    fun player(row: Player): List<Event> {
        val before=playbackCounts()
        if(row.state==0) players.remove(row.id) else remember(players,row.id,row)
        val next=playbackCounts()
        return (before.keys+next.keys).filter { ((before[it] ?: 0)>0) != ((next[it] ?: 0)>0) }.map { owner ->
            event(A.PLAYBACK,owner,if((next[owner] ?: 0)>0) "PLAYING" else "STOPPED",mapOf("activePlayers" to JsonPrimitive(next[owner] ?: 0))) }
    }
    fun seedVersions(rows: Map<Owner,Long?>, pending: List<Pair<Owner,String>> = emptyList()) {
        versions.clear();rows.forEach { (key,value)->remember(versions,key,value) };completedUpdates.clear()
        // Recover membership immediately before the first captured change, independent of when PM took its snapshot.
        pending.filter { it.second != "REPLACING" }.distinctBy { it.first }.forEach { (owner,kind) ->
            when(kind) { "INSTALLED" -> versions.remove(owner); "UNINSTALLED", "UPDATED" -> remember(versions,owner,null) }
        }
    }
    fun packageChanged(owner: Owner, kind: String, version: Long?): List<Event> {
        if(kind=="REPLACING") {completedUpdates.remove(owner);return emptyList()}
        if(kind=="UPDATED" && !completedUpdates.add(owner))return emptyList()
        if(kind=="INSTALLED" && owner in versions || kind=="UNINSTALLED" && owner !in versions)return emptyList()
        val old=versions[owner]
        if(kind!="UPDATED")completedUpdates.remove(owner)
        if(kind=="UNINSTALLED")versions.remove(owner) else remember(versions,owner,version)
        return listOf(event(A.PACKAGE,owner,kind,mapOf("oldVersionCode" to (old?.let(::JsonPrimitive) ?: JsonNull),"versionCode" to (version?.let(::JsonPrimitive) ?: JsonNull))))
    }
}

/** A same-client focus request replacement must not manufacture a loss/gain pair. Per-call-thread only. */
internal class FocusRequestReplacements<T> {
    private val frames=ThreadLocal<java.util.ArrayDeque<LinkedHashMap<Triple<Int,String,String>,T>>>()
    fun begin() { (frames.get() ?: java.util.ArrayDeque<LinkedHashMap<Triple<Int,String,String>,T>>().also(frames::set)).push(LinkedHashMap()) }
    fun defer(key:Triple<Int,String,String>,value:T):Boolean {
        val frame=frames.get()?.peek() ?: return false
        check(frame.size<128 || key in frame){"焦点请求替换超出预算"};frame.putIfAbsent(key,value);return true
    }
    fun granted(key:Triple<Int,String,String>) {frames.get()?.forEach {it.remove(key)}}
    fun end():List<T> {
        val stack=frames.get() ?: return emptyList()
        val completed=stack.pop()
        if(stack.isEmpty()) {frames.remove();return completed.values.toList()}
        val parent=requireNotNull(stack.peek())
        completed.forEach {(key,value)->check(key in parent || parent.size<128){"焦点请求替换超出预算"};parent.putIfAbsent(key,value)}
        return emptyList()
    }
}
