package com.hewei.hukori.runtime

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class SqlMvelSamplesTest {
    class Result { fun toJson()="rcontact" }
    class Database {
        fun query(path:String, sql:String, args:Any?, options:Map<*,*>):Result {
            require(path=="fixture" && sql.contains("sqlite_schema") && args is List<*>)
            require(options["profile"]=="sqlcipher1" && options["key"]=="key")
            return Result()
        }
        fun int64(text:String)=text.toLong()
        fun batch(path:String, sql:String, rows:List<*>, options:Map<*,*>):Map<String,Long> {
            require(path=="fixture" && sql.contains("UPDATE") && options["access"]=="readWrite")
            require((rows.single() as List<*>)[1]==9007199254740993L)
            return mapOf("changes" to 1L)
        }
    }
    class Facade {fun getSql()=Database();fun getParams()=mapOf("dbPath" to "fixture","dbKey" to "key")}
    @Test fun shippedMvelSamplesUseSupportedSyntaxAndTypedArguments() {
        val facade=Facade()
        MvelEngine().use{engine->
            val bindings=mapOf("hukori" to facade,"shortx" to facade)
            assertEquals("rcontact",engine.evaluate(File("../examples/sql/query.mvel").readText(),bindings,RunToken()))
            assertEquals(1L,engine.evaluate(File("../examples/sql/transaction.mvel").readText(),bindings,RunToken()))
        }
    }
}
