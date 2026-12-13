package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

class KeyMouseButtonsTest {
    @Test fun partialButtonPressSnapshotsDoNotInventReleases() {
        val mouse=KeyMouseButtons(8f);var id=0L
        assertEquals(2,mouse.update(1,0,3,0f,0f){++id}.transitions.size)
        assertTrue(mouse.update(1,0,1,0f,0f,1,true){++id}.transitions.isEmpty())
        assertTrue(mouse.update(1,0,3,0f,0f,2,true){++id}.transitions.isEmpty())
        assertEquals(3,mouse.buttons(1,0))
        assertEquals(1,mouse.update(1,0,2,0f,0f,1,false){++id}.transitions.size)
        assertEquals(1,mouse.update(1,0,0,0f,0f,2,false){++id}.transitions.size)
        assertTrue(mouse.update(1,0,0,0f,0f){++id}.transitions.isEmpty())
    }
    @Test fun duplicateMotionActionsProduceOnePhysicalClick() {
        val m=KeyMouseButtons(8f);var id=0L
        assertEquals(1,m.update(1,0,1,20f,20f){++id}.transitions.size)
        assertTrue(m.update(1,0,1,20f,20f){++id}.transitions.isEmpty())
        assertEquals(1,m.update(1,0,0,20f,20f){++id}.transitions.size)
        assertTrue(m.update(1,0,0,20f,20f){++id}.transitions.isEmpty());assertEquals(1,id)
    }
    @Test fun dragCancelsPendingOnlyOnceAndKeepsWholeChord() {
        val m=KeyMouseButtons(8f);var id=0L
        m.update(1,0,3,20f,20f){++id};assertTrue(m.update(1,0,3,25f,24f){++id}.dragged.isEmpty())
        assertEquals(setOf(1L,2L),m.update(1,0,3,30f,24f){++id}.dragged)
        assertTrue(m.update(1,0,3,50f,50f){++id}.dragged.isEmpty())
    }
    @Test fun deviceDisplayIsolation() {
        val m=KeyMouseButtons(8f);var id=0L
        m.update(1,0,1,20f,20f){++id};m.update(2,0,1,20f,20f){++id};m.update(1,1,1,20f,20f){++id}
        assertEquals(setOf(1L),m.active(1,0));m.remove(1);assertTrue(m.active(1,1).isEmpty());assertEquals(setOf(2L),m.active(2,0))
    }
}
