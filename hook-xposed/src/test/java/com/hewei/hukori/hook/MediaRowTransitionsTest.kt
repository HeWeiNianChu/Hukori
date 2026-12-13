package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import com.hewei.hukori.hook.MediaRowTransitions.Change.*

class MediaRowTransitionsTest {
    private val row=MediaRowTransitions.Row(7,"external_primary","IMAGE",false,false)
    @Test fun scanFromUnknownTypePublishesOnceWhileTypeCorrectionDoesNot() {
        assertEquals(listOf(PUBLISHED),MediaRowTransitions.changes("onUpdate",row.copy(type="OTHER"),row))
        assertTrue(MediaRowTransitions.changes("onUpdate",row,row.copy(type="VIDEO")).isEmpty())
        assertTrue(MediaRowTransitions.changes("onInsert",null,row.copy(type="OTHER")).isEmpty())
    }
    @Test fun pendingPublicationTrashAndRestoreRemainDistinct() {
        assertEquals(listOf(INSERTED),MediaRowTransitions.changes("onInsert",null,row.copy(pending=true)))
        assertEquals(listOf(PUBLISHED),MediaRowTransitions.changes("onUpdate",row.copy(pending=true),row))
        assertEquals(listOf(TRASHED),MediaRowTransitions.changes("onUpdate",row,row.copy(trash=true)))
        assertTrue(MediaRowTransitions.changes("onUpdate",row.copy(trash=true),row).isEmpty())
        assertTrue(MediaRowTransitions.changes("onUpdate",row.copy(trash=true,pending=true),row).isEmpty())
        assertEquals(listOf(PERMANENT),MediaRowTransitions.changes("onDelete",row.copy(trash=true),null))
    }
    @Test fun unknownFlagsAndMismatchedIdentityCannotInventPublication() {
        assertTrue(MediaRowTransitions.changes("onUpdate",row.copy(pending=null),row).isEmpty())
        assertTrue(MediaRowTransitions.changes("onUpdate",row.copy(pending=true),row.copy(volume="0123-4567")).isEmpty())
        assertTrue(MediaRowTransitions.changes("onUpdate",row.copy(pending=true),row.copy(id=8)).isEmpty())
        assertTrue(MediaRowTransitions.changes("onUpdate",row,row).isEmpty())
    }
}
