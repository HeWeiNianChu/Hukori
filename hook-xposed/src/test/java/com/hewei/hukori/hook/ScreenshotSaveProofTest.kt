package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class ScreenshotSaveProofTest {
    private val uri="content://media/external/images/media/42"
    @Test fun swallowedUpdateFailuresOrGuessedSizesNeverPublish() {
        for(rows in listOf(0,2,-1)) {
            val proof=ScreenshotSaveProof();proof.size(uri,100);proof.commit(uri,rows,0)
            assertFalse(proof.complete(uri,true))
        }
        val proof=ScreenshotSaveProof();proof.commit(uri,1,0);proof.size(uri,0)
        assertFalse(proof.complete(uri,true));proof.size(uri,100);assertTrue(proof.complete(uri,true))
    }
    @Test fun ignoredCompressBooleanAndHelperFailureRemainFailures() {
        for((compress,helper) in listOf(false to true,true to false,false to false)) {
            val proof=ScreenshotSaveProof();proof.commit(uri,1,null);proof.written(uri,compress,helper)
            assertFalse(proof.complete(uri,false))
        }
        val proof=ScreenshotSaveProof();proof.commit(uri,1,1);proof.written(uri,true,true)
        assertFalse(proof.complete(uri,false));proof.commit(uri,1,0);assertTrue(proof.complete(uri,false))
    }
    @Test fun mediaRowUserAndQueryIdentityCannotBeBorrowed() {
        val proof=ScreenshotSaveProof();proof.size(uri,1);proof.commit("$uri?notifyMtp=1",1,0)
        assertTrue(proof.complete(uri,true))
        assertFalse(proof.complete("content://10@media/external/images/media/42",true))
        assertFalse(proof.complete(uri+"0",true))
        assertNull(ScreenshotSaveProof.key("$uri?other=1"));assertNull(ScreenshotSaveProof.key("$uri#fragment"))
        assertNull(ScreenshotSaveProof.key("content://evil/external/images/media/42"))
        assertEquals(uri,ScreenshotSaveProof.updatedUri(uri.substringBeforeLast('/'),"_id=?",arrayOf("42")))
        assertNull(ScreenshotSaveProof.updatedUri(uri.substringBeforeLast('/'),"_id=? OR 1=1",arrayOf("42")))
    }
    @Test fun sequentialFullAndLongSaveOfSameRowNeedIndependentProof() {
        val full=ScreenshotSaveProof();full.commit(uri,1,0);full.written(uri,true,true)
        assertTrue(full.complete(uri,false))
        val long=ScreenshotSaveProof();long.commit(uri,1,0);assertFalse(long.complete(uri,false))
        long.written(uri,true,true);assertTrue(long.complete(uri,false))
    }
}
