package com.hewei.hukori.store

import java.io.File

object StoreFactory {
    const val DEFAULT="sqlite-relational"
    val engines=setOf("sqlite","lmdb","sqlite-relational","lmdb-batch","hybrid","hybrid-optimized")
    fun open(engine:String,directory:File,secrets:SecretCodec?=null,automatic:Boolean=true):RuleStore=when(engine) {
        "sqlite"->IndexedRuleStore(SQLiteKeyValueStore(directory),secrets)
        "lmdb"->IndexedRuleStore(LmdbKeyValueStore(directory),secrets)
        "sqlite-relational"->RelationalRuleStore(directory,secrets)
        "lmdb-batch"->IndexedRuleStore(BatchLmdbKeyValueStore(directory),secrets)
        "hybrid-optimized"->{
            val primary=RelationalRuleStore(File(directory,"authority"),secrets,trackReplica=true)
            HybridRuleStore(primary,{reset->val cache=File(directory,"read-index")
                check(!java.nio.file.Files.isSymbolicLink(cache.toPath())){"index_symlink"}
                if(reset&&cache.exists())check(cache.deleteRecursively()){"index_reset_failed"}
                BatchLmdbKeyValueStore(cache)
            },automatic)
        }
        "hybrid"->{
            val primary=IndexedRuleStore(SQLiteKeyValueStore(File(directory,"authority")),secrets,compact=true)
            HybridRuleStore(primary,{ reset->
                val cache=File(directory,"read-index")
                check(!java.nio.file.Files.isSymbolicLink(cache.toPath())){"index_symlink"}
                if(reset && cache.exists())check(cache.deleteRecursively()){"index_reset_failed"}
                LmdbKeyValueStore(cache)
            },automatic)
        }
        else->throw StoreException("unknown_engine")
    }
}
