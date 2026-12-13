package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*

internal object SqlActionRuntime {
    fun register(handlers:CapabilityHandlers,host:RuntimeHost) {
        handlers.registerPrepared(SqlCapability.PROVIDER,{node->
            SqlCapability.validate(node)
            val configuration=node.configuration+node.boundParameters
            PreparedScript { bindings,token ->
                token.check();val source=RuntimeInputReferences(host,bindings)
                fun value(key:String,default:Any?=null):Any?=configuration[key]?.let{raw->if(raw is JsonPrimitive && raw.isString)InputReferences.resolve(raw.content,source).value else CapabilityRules.plain(raw)} ?: default
                fun text(key:String,default:String="")=value(key,default)?.toString().orEmpty()
                fun json(key:String,fallback:String):Any? {val raw=value(key,fallback);return if(raw is String)CapabilityRules.plain(Json.parseToJsonElement(raw.ifBlank{fallback}))else raw}
                val api=(bindings["hukori"] as? HukoriScriptApi ?: error("数据库缺少执行上下文")).getSql()
                val options=mapOf("profile" to text("profile","plain"),"key" to value("secret"),"access" to text("access","readOnly"),"root" to (text("root","false")=="true"),"live" to (text("live","false")=="true"),"create" to (text("create","false")=="true"),"cipher" to json("cipher","{}"))
                api.open(text("path"),options).use { db ->
                    val sql=text("sql");val args=json("args","[]")
                    when(text("operation","query")) {
                        "query"->db.query(sql,args,mapOf("maxRows" to text("maxRows","1000").toInt(),"maxBytes" to text("maxBytes","4194304").toInt())).asMap()
                        "scalar"->db.scalar(sql,args)
                        "execute"->db.execute(sql,args)
                        "batch"->db.batch(sql,json("rows","[]"))
                        "script"->db.script(sql)
                        "validate"->db.validate(sql)
                        "explain"->db.explain(sql,args).asMap()
                        "schema"->db.schema().asMap()
                        "columns"->db.columns(text("table")).asMap()
                        "indexes"->db.indexes(text("table")).asMap()
                        "check"->db.check().asMap()
                        "cipherCheck"->db.check(true).asMap()
                        "export"->mapOf("rows" to db.export(sql,args,text("file"),text("format","jsonl")),"path" to text("file"))
                        "import"->mapOf("rows" to db.importFile(text("file"),text("format","jsonl"),text("table")))
                        "backup","convert"->{val target=mapOf("profile" to text("targetProfile","plain"),"key" to value("targetSecret"),"cipher" to json("targetCipher","{}"));if(text("operation")=="backup")db.backup(text("file"),target)else db.convert(text("file"),target)}
                        "rekey"->{db.rekey(value("targetSecret"));true}
                        else->error("未知数据库操作")
                    }
                }
            }
        },ConditionHandler{error("SQL 数据库是动作；条件请在 JS/MVEL 中调用查询接口")})
    }
}
