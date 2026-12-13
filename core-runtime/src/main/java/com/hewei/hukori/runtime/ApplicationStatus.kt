package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Detached rows; never retain ProcessRecord, ActivityRecord, Context, or Binder in a decision. */
data class ApplicationProcess(val name: String, val user: Int, val pid: Int, val packages: Set<String>)
data class ApplicationVisibility(val packageName: String, val user: Int, val display: Int)
/** Bounds both the detached rows and their index; charged while reading live rows too. */
class ApplicationSnapshotBudget {
    private var entries=0
    private var bytes=0L
    fun process(name:String,packages:Set<String>) {
        require(name.length<=512 && packages.size<=256) { "进程身份超过预算" }
        packages.forEach { add(it,name.length) }
    }
    fun visibility(packageName:String) = add(packageName,0)
    private fun add(value:String,extra:Int) {
        require(value.length<=512 && ++entries<=65536) { "应用快照条目超过预算" }
        bytes+=64L+(value.length.toLong()+extra)*2
        require(bytes<=4*1024*1024) { "应用快照超过 4 MiB" }
    }
}
class ApplicationProcessSnapshot(rows: List<ApplicationProcess>) {
    private val byOwner: Map<Pair<Int,String>,Set<String>>
    init {
        require(rows.size <= 8192) { "进程快照超过预算" }
        val budget=ApplicationSnapshotBudget()
        val index = HashMap<Pair<Int,String>,MutableSet<String>>()
        rows.filter { it.pid > 0 }.forEach { row ->
            budget.process(row.name,row.packages)
            row.packages.forEach { pkg -> index.getOrPut(row.user to pkg) { HashSet() }.add(row.name) }
        }
        byOwner = index.mapValues { it.value.toSet() }
    }
    fun running(user: Int, packageName: String, process: String? = null): Boolean =
        byOwner[user to packageName]?.let { process == null || process in it } ?: false
}
class ApplicationVisibilitySnapshot(rows: List<ApplicationVisibility>) {
    private val displays: Map<Pair<Int,String>,Set<Int>>
    init {
        require(rows.size <= 8192) { "可见界面快照超过预算" }
        val budget=ApplicationSnapshotBudget();rows.forEach {budget.visibility(it.packageName)}
        displays = rows.groupBy { it.user to it.packageName }.mapValues { (_,items) -> items.map { it.display }.toSet() }
    }
    fun visible(user: Int, packageName: String, allDisplays: Boolean): Boolean =
        displays[user to packageName]?.let { if(allDisplays) it.isNotEmpty() else 0 in it } ?: false
}
object ApplicationMatching {
    fun match(plan: SystemControlPlan, predicate: (String) -> Boolean): Boolean {
        val states = ApplicationCapabilities.packages(plan).map { predicate(it) == (plan.text("state") == "ON") }
        require(states.isNotEmpty()) { "请选择应用" }
        return if(plan.text("combination") == "ALL") states.all { it } else states.any { it }
    }
}
