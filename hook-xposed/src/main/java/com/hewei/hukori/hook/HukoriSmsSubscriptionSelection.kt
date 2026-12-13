package com.hewei.hukori.hook

/** Historical rows can lose their SIM mapping. A filtered query must not turn those rows
 * into a confident negative or assign the old/default value to the current SIM. */
internal class HukoriSmsSubscriptionSelection(
    private val profile: HukoriSmsProviderContracts.Profile,
    val selected: Int?,
    private val active: Set<Int> = emptySet(),
) {
    init {
        require(active.size <= 32 && active.all { it >= 0 })
        require(selected == null || selected in active)
    }
    private val unknownMaximum = if(profile == HukoriSmsProviderContracts.Profile.NORMALIZED_SIM) 0 else -1
    val predicate: String? = selected?.let {
        val column=profile.subscriptionColumn
        "($column = ? OR $column IS NULL OR $column <= ? OR $column NOT IN (${active.joinToString(",") { "?" }}))"
    }
    val arguments: List<String> = if(selected==null)emptyList() else
        listOf(selected.toString(),unknownMaximum.toString())+active.map(Int::toString)
    fun belongs(value: Int?): Boolean = selected==null || value!=null && value>unknownMaximum && value==selected
}
