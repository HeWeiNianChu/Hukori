package com.hewei.hukori.hook

/** SQL row snapshots, before commit. Restores and ordinary metadata edits are never additions. */
internal object MediaRowTransitions {
    data class Row(val id:Long,val volume:String,val type:String,val pending:Boolean?,val trash:Boolean?) {
        val media get()=type in setOf("IMAGE","VIDEO","AUDIO")
    }
    enum class Change { INSERTED, PUBLISHED, PERMANENT, TRASHED }
    fun changes(operation:String,old:Row?,next:Row?):List<Change> = when(operation) {
        "onInsert" -> if(next?.media==true)listOf(Change.INSERTED)else emptyList()
        "onDelete" -> if(old?.media==true)listOf(Change.PERMANENT)else emptyList()
        "onUpdate" -> buildList {
            if(old==null || next==null || old.id!=next.id || old.volume!=next.volume)return@buildList
            if(next.media && next.pending==false && next.trash==false && old.trash==false &&
                (old.pending==true || !old.media))add(Change.PUBLISHED)
            if(old.media && old.trash==false && next.trash==true)add(Change.TRASHED)
        }
        else -> emptyList()
    }
}
