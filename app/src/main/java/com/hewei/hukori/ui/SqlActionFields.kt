package com.hewei.hukori.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import com.hewei.hukori.model.SqlCapability
import com.hewei.hukori.ui.design.HukoriFormSwap
import kotlinx.serialization.json.JsonElement

@Composable internal fun SqlActionFields(values:Map<String,JsonElement>, change:(Map<String,JsonElement>)->Unit) {
    val visible=SqlCapability.fields(values).mapTo(hashSetOf()){it.key}
    val groups=listOf(listOf("operation","path","profile"),listOf("secret","cipher"),
        listOf("access","root","live","create"),listOf("sql"),listOf("args"),listOf("rows"),
        listOf("table"),listOf("file","format"),listOf("targetProfile"),listOf("targetSecret","targetCipher"),listOf("maxRows","maxBytes"))
    groups.forEach { group -> key(group.first()) {
        HukoriFormSwap(group.filter{it in visible}) { shown ->
            if(shown.isNotEmpty())ParameterInputs(SqlCapability.parameters.filter{it.key in shown},values,choiceLabel={name,value->when(name){
                "operation"->SqlCapability.labels[value] ?: value
                "profile","targetProfile"->if(value=="plain")"普通 SQLite" else "SQLCipher ${value.last()} 兼容格式"
                "access"->if(value=="readOnly")"只读" else "读写"
                else->value
            }},change=change)
        }
    } }
}
