package com.hewei.hukori.hook

import android.system.Os
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.GestureLibraryPort
import com.hewei.hukori.store.*
import com.hewei.hukori.store.proto.StoreProto as P
import java.io.File
import java.io.FileOutputStream

internal class SystemGestureLibrary(private val users:UserStores,private val changed:(Int,P.Commit)->Unit):GestureLibraryPort {
    override fun temporary(user:Int):File {
        val dir=File(users.directory(user),"gesture-work")
        require(!java.nio.file.Files.isSymbolicLink(dir.toPath()));check(dir.isDirectory || dir.mkdirs());Os.chmod(dir.path,448)
        return File.createTempFile("hukori-gesture-",".hkg",dir).also{Os.chmod(it.path,384)}
    }
    override fun save(user:Int,name:String,file:File):GestureMetadata = users.withUser(user) {
        val opened=users.get(user);check(!opened.readOnly){"手势库为只读，录制未保存"}
        val metadata=GestureStore.describe(file,name)
        val commit=opened.store.commit(GestureStore.put(metadata,file));check(commit.durable){"手势持久化未完成"}
        changed(user,commit);metadata
    }
    override fun materialize(user:Int,id:String):Pair<GestureMetadata,File> {
        val file=temporary(user)
        try { return users.withUser(user) {
            val store=users.get(user).store;val metadata=GestureStore.metadata(store,id) ?: error("GESTURE_MISSING: 手势不存在")
            FileOutputStream(file).use{GestureStore.copy(store,metadata,it)}
            metadata to file
        } } catch(t:Throwable){file.delete();throw t}
    }
}
