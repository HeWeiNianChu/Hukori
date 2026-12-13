package com.hewei.hukori.hook

import com.hewei.hukori.model.FileMediaTriggers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Source diagnostics only; discovery and actual framework hooks require separate acceptance. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
class MediaSourceHealthTest {
    @Test fun exhaustedTransactionsRemainUnavailableUntilSourceReset() {
        val source=MediaLibraryEventSource(RuntimeEnvironment.getApplication(),javaClass.classLoader!!,
            { _,_,_ -> error("No hook installation in a diagnostics test") },
            { _,_ -> error("Uncommitted rows must not publish") },{ _,_ -> })
        try {
            @Suppress("UNCHECKED_CAST")
            val pending=MediaLibraryEventSource::class.java.getDeclaredField("transactions")
                .apply { isAccessible=true }.get(source) as MediaTransactionEvents<Any>
            val readWarnings=MediaLibraryEventSource::class.java.getDeclaredMethod("warnings").apply { isAccessible=true }
            @Suppress("UNCHECKED_CAST")
            fun warnings()=readWarnings.invoke(source) as Map<String,String>
            assertTrue(warnings().isEmpty())
            val owners=List(64){Any()}
            owners.forEach { assertTrue(pending.append(it,listOf(Any()))) }
            assertFalse(pending.append(Any(),listOf(Any())))
            assertEquals(FileMediaTriggers.media,warnings().keys)
            assertTrue(warnings().values.all { it.isNotBlank() })
            owners.forEach { assertTrue(pending.finish(it,true).isEmpty()) }
            assertFalse(pending.append(Any(),listOf(Any())))
            assertEquals(FileMediaTriggers.media,warnings().keys)
            source.close()
            assertTrue(warnings().isEmpty())
            assertFalse(pending.capacityExhausted())
        } finally { source.close() }
    }
}
