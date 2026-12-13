package com.hewei.hukori.model

import kotlinx.serialization.json.*

object SqlCapability {
    const val PROVIDER="database.sql"
    const val MIN_RUNTIME_VERSION=25
    val operations=listOf("query","scalar","execute","batch","script","validate","explain","schema","columns","indexes","check","cipherCheck","export","import","backup","convert","rekey")
    val labels=mapOf("query" to "查询数据","scalar" to "读取单值","execute" to "执行写入","batch" to "事务批量写入","script" to "运行 SQL 脚本","validate" to "校验 SQL","explain" to "执行计划","schema" to "数据库结构","columns" to "表字段","indexes" to "表索引","check" to "完整性检查","cipherCheck" to "加密完整性检查","export" to "导出文件","import" to "导入文件","backup" to "一致性备份","convert" to "加解密转换","rekey" to "更换密钥")
    val parameters=listOf(
        ParameterField("operation","操作",ParameterType.CHOICE,defaultValue=JsonPrimitive("query"),choices=operations),
        ParameterField("path","数据库路径",required=true),
        ParameterField("profile","数据库格式",ParameterType.CHOICE,defaultValue=JsonPrimitive("plain"),choices=listOf("plain","sqlcipher1","sqlcipher2","sqlcipher3","sqlcipher4")),
        ParameterField("secret","数据库密钥（支持变量引用）"),
        ParameterField("access","访问模式",ParameterType.CHOICE,defaultValue=JsonPrimitive("readOnly"),choices=listOf("readOnly","readWrite")),
        ParameterField("root","通过 Root 访问",ParameterType.BOOLEAN,defaultValue=JsonPrimitive(false)),
        ParameterField("live","应用正在使用的原库",ParameterType.BOOLEAN,defaultValue=JsonPrimitive(false)),
        ParameterField("create","路径不存在时创建",ParameterType.BOOLEAN,defaultValue=JsonPrimitive(false)),
        ParameterField("cipher","自定义加密参数（JSON）",defaultValue=JsonPrimitive("{}"),multiline=true),
        ParameterField("sql","SQL",multiline=true),
        ParameterField("args","绑定参数（JSON 数组或变量引用）",defaultValue=JsonPrimitive("[]"),multiline=true),
        ParameterField("rows","批量参数（二维 JSON 数组）",defaultValue=JsonPrimitive("[]"),multiline=true),
        ParameterField("table","表名称"),
        ParameterField("file","输入或输出文件路径"),
        ParameterField("format","文件格式",ParameterType.CHOICE,defaultValue=JsonPrimitive("jsonl"),choices=listOf("jsonl","csv","sql")),
        ParameterField("targetProfile","目标数据库格式",ParameterType.CHOICE,defaultValue=JsonPrimitive("plain"),choices=listOf("plain","sqlcipher1","sqlcipher2","sqlcipher3","sqlcipher4")),
        ParameterField("targetSecret","目标密钥（支持变量引用）"),
        ParameterField("targetCipher","目标加密参数（JSON）",defaultValue=JsonPrimitive("{}"),multiline=true),
        ParameterField("maxRows","内存查询最大行数",ParameterType.INTEGER,defaultValue=JsonPrimitive(1000)),
        ParameterField("maxBytes","内存查询最大字节数",ParameterType.INTEGER,defaultValue=JsonPrimitive(4194304)),
    )
    val definition=CapabilityDefinition(id="builtin.database.sql",kind=CapabilityKind.ACTION,name="SQL 数据库",description="查询、事务写入、备份与加解密 SQLite 数据库",category="数据库",keywords=listOf("SQL","SQLite","SQLCipher","微信","数据库","解密"),icon="material:Storage",parameters=parameters,outputs="result：查询结构、标量、写入统计或导出结果",script=ScriptNode(provider=PROVIDER),createdAt=0)
    fun fields(values:Map<String,JsonElement>):List<ParameterField> {
        fun text(key:String,default:String="")=(values[key] as? JsonPrimitive)?.content ?: default
        val op=text("operation","query");val keys=mutableSetOf("operation","path","profile","access","root","live","create")
        if(text("profile","plain")!="plain")keys+=listOf("secret","cipher")
        if(op in setOf("query","scalar","execute","batch","script","validate","explain","export"))keys+="sql"
        if(op in setOf("query","scalar","execute","explain","export"))keys+="args"
        if(op=="batch")keys+="rows"
        if(op in setOf("columns","indexes","import"))keys+="table"
        if(op in setOf("export","import","backup","convert"))keys+="file"
        if(op in setOf("export","import"))keys+="format"
        if(op in setOf("backup","convert")){keys+="targetProfile";if(text("targetProfile","plain")!="plain")keys+=listOf("targetSecret","targetCipher")}
        if(op=="rekey")keys+="targetSecret"
        if(op=="query")keys+=listOf("maxRows","maxBytes")
        return parameters.filter{it.key in keys}
    }
    fun validate(node:ScriptNode, template:Boolean=false) {
        if(node.provider!=PROVIDER)return
        val values=node.configuration+node.boundParameters
        fun text(key:String,default:String="")=(values[key] as? JsonPrimitive)?.content ?: default
        require(text("operation","query") in operations){"未知数据库操作"}
        if(template && values.isEmpty())return
        require(text("path").isNotBlank()){"需要数据库路径"}
        val operation=text("operation","query")
        require(operation!="rekey" || text("live","false")!="true"){"应用原库不能在线换密钥，请转换到新文件"}
        if(operation in setOf("execute","batch","script","import","rekey"))require(text("access","readOnly")=="readWrite"){"此操作需要读写模式"}
        if(operation in setOf("export","import","backup","convert"))require(text("file").isNotBlank()){"需要输入或输出文件路径"}
    }
}
