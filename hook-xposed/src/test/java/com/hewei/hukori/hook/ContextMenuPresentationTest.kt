package com.hewei.hukori.hook
import android.view.MenuItem
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
class ContextMenuPresentationTest {
    private fun item(id:Int,title:String)=Proxy.newProxyInstance(MenuItem::class.java.classLoader,arrayOf(MenuItem::class.java)) { _,method,_ ->
        when(method.name) { "getItemId"->id;"getTitle"->title;"getOrder"->100;"requiresOverflow"->true;"requiresActionButton"->true;else->null }
    } as MenuItem
    @Test fun remoteClickIdsRemainUniqueAndResolveOriginalObjects() {
        val copy=item(16908321,"copy");val a=item(0,"a");val b=item(0,"b")
        val result=ContextMenuPresentation.items(listOf(a,copy,b),listOf("copy","b")) { it.title.toString() }
        assertEquals(listOf("copy","b","a"),result.map { it.title.toString() })
        assertEquals(3,result.map { it.itemId }.distinct().size)
        assertEquals(16908321,result.first().itemId)
        assertSame(copy,ContextMenuPresentation.unwrap(result[0]))
        assertSame(b,ContextMenuPresentation.unwrap(result[1]))
        assertSame(a,ContextMenuPresentation.unwrap(result[2]))
        assertEquals(listOf(0,1,2),result.map { it.order })
        assertEquals(100,copy.order)
    }
}
