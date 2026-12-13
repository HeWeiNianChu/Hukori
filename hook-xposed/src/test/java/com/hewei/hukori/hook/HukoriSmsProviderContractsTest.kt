package com.hewei.hukori.hook

import com.hewei.hukori.discovery.*
import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HukoriSmsProviderContractsTest {
    private fun source(root:File,name:String)=File(root,name).apply {
        ZipOutputStream(outputStream()).use { zip->zip.putNextEntry(ZipEntry("classes.dex"));zip.write("dex\n039\u0000".toByteArray()+ByteArray(104)) }
    }
    private fun scenario(block:(File)->Unit) { val root=Files.createTempDirectory("hukori-sms-contract").toFile();try {block(root)} finally {root.deleteRecursively()} }
    private fun descriptor(q:SystemMethodQuery)=SystemMethodDescriptor(q.declaringClass,q.name,q.parameters.first(),q.returnType)
    @Test fun wholeInstalledProfileNormalizesBothFilteringAndOutputWithoutProviderExecution()=scenario { root->
        val source=source(root,"base.apk");var scans=0
        val resolver=SystemDexResolver(File(root,"cache")) { _,q->scans++;listOf(descriptor(q)) }
        val profile=HukoriSmsProviderContracts.inspect(resolver,listOf(source),"installed-authority-version",HukoriSmsProviderContracts.PROVIDER)
        assertEquals("sim_id",profile.subscriptionColumn);assertEquals(3,scans)
        assertThrows(CapabilityUnavailable::class.java) { HukoriSmsProviderContracts.inspect(resolver,listOf(source),"installed-authority-version","vendor.OtherSmsProvider") }
        assertEquals(profile,HukoriSmsProviderContracts.inspect(resolver,listOf(source),"installed-authority-version",HukoriSmsProviderContracts.PROVIDER));assertEquals(3,scans)
        assertEquals(profile,HukoriSmsProviderContracts.inspect(resolver,listOf(source),"replaced-provider",HukoriSmsProviderContracts.PROVIDER));assertEquals(6,scans)
    }
    @Test fun normalizedInsertAcceptsReviewedCallerUidLayoutButRejectsTwoOrigins()=scenario { root ->
        val source=source(root,"base.apk")
        val modern=SystemDexResolver(File(root,"modern-insert")) { _,q ->
            listOf(descriptor(q).let { if(q.name=="insertInner")it.copy(parameters=q.parameters.last()) else it })
        }
        assertEquals(HukoriSmsProviderContracts.Profile.NORMALIZED_SIM,
            HukoriSmsProviderContracts.inspect(modern,listOf(source),"hyper17",HukoriSmsProviderContracts.PROVIDER))
        val duplicate=SystemDexResolver(File(root,"duplicate-insert")) { _,q ->
            q.parameters.map { descriptor(q).copy(parameters=it) }
        }
        assertTrue(assertThrows(IllegalStateException::class.java) {
            HukoriSmsProviderContracts.inspect(duplicate,listOf(source),"ambiguous",HukoriSmsProviderContracts.PROVIDER)
        }.message!!.startsWith("ambiguous_method"))
    }

    @Test fun absenceIsDifferentFromPartialProfileAmbiguityAndUnreadableInput()=scenario { root->
        val source=source(root,"base.apk")
        val absent=SystemDexResolver(File(root,"absent")) { _,_->emptyList() }
        assertEquals("sub_id",HukoriSmsProviderContracts.inspect(absent,listOf(source),"p",HukoriSmsProviderContracts.PROVIDER).subscriptionColumn)
        val partial=SystemDexResolver(File(root,"partial")) { _,q->if(q.name=="wrapSubId")listOf(descriptor(q)) else emptyList() }
        assertThrows(CapabilityUnavailable::class.java) { HukoriSmsProviderContracts.inspect(partial,listOf(source),"p",HukoriSmsProviderContracts.PROVIDER) }
        val failed=SystemDexResolver(File(root,"failed")) { _,_->error("native-scan-failed") }
        assertEquals("native-scan-failed",assertThrows(IllegalStateException::class.java) { HukoriSmsProviderContracts.inspect(failed,listOf(source),"p",HukoriSmsProviderContracts.PROVIDER) }.message)
        val malformed=SystemDexResolver(File(root,"false-absence")) { _,q->error("method_not_found：${q.id}") }
        assertThrows(IllegalStateException::class.java) {
            HukoriSmsProviderContracts.inspectPrepared(malformed,listOf(source),"p",HukoriSmsProviderContracts.PROVIDER)
        }
        val duplicate=source(root,"split.apk")
        val valid=SystemDexResolver(File(root,"duplicate")) { _,q->listOf(descriptor(q)) }
        assertTrue(assertThrows(IllegalStateException::class.java) { HukoriSmsProviderContracts.inspect(valid,listOf(source,duplicate),"p",HukoriSmsProviderContracts.PROVIDER) }.message!!.startsWith("ambiguous_method"))
    }
    @Test fun legacySqlLimitRequiresTheWholeInspectedProviderContractAndKeepsSentinelRow()=scenario { root ->
        val source=source(root,"base.apk")
        val complete=SystemDexResolver(File(root,"complete-limit")) { _,q->listOf(descriptor(q)) }
        val prepared=HukoriSmsProviderContracts.inspectPrepared(complete,listOf(source),"miui",HukoriSmsProviderContracts.PROVIDER)
        assertEquals(HukoriSmsProviderContracts.Profile.NORMALIZED_SIM,prepared.profile)
        assertTrue(prepared.limitInSort)
        assertEquals("date DESC, _id DESC LIMIT 2",prepared.sortOrder(1))
        assertEquals("date DESC, _id DESC LIMIT 1001",prepared.sortOrder(1000))
        assertThrows(IllegalArgumentException::class.java) { prepared.sortOrder(Int.MAX_VALUE) }
        val missingGuard=SystemDexResolver(File(root,"missing-limit-guard")) { _,q->
            if(q.name=="checkToken")emptyList() else listOf(descriptor(q)) }
        val ordinary=HukoriSmsProviderContracts.inspectPrepared(missingGuard,listOf(source),"other",HukoriSmsProviderContracts.PROVIDER)
        assertEquals(prepared.profile,ordinary.profile);assertFalse(ordinary.limitInSort)
        assertEquals("date DESC, _id DESC",ordinary.sortOrder(1))
    }

    @Test fun renamedSelectGuardKeepsTheLimitButUnknownNamesAndDuplicateOriginsDoNot()=scenario { root ->
        val source=source(root,"base.apk")
        fun prepare(name: String, duplicates: Boolean = false): HukoriSmsProviderContracts.Prepared {
            val resolver=SystemDexResolver(File(root,"guard-$name-$duplicates")) { _,q ->
                val found=descriptor(q).let { if(q.name=="checkToken")it.copy(name=name) else it }
                if(duplicates && q.name=="checkToken")listOf(found,found.copy(name="checkToken")) else listOf(found)
            }
            return HukoriSmsProviderContracts.inspectPrepared(resolver,listOf(source),"guard-$name",HukoriSmsProviderContracts.PROVIDER)
        }
        assertTrue(prepare("checkTokenForSelect").limitInSort)
        assertFalse(prepare("checkTokenForOther").limitInSort)
        assertTrue(assertThrows(IllegalStateException::class.java) {
            prepare("checkTokenForSelect",true)
        }.message!!.startsWith("ambiguous_method"))
    }

    @Test fun historicalUnknownSimDoesNotBecomeAConfidentCurrentSlotMatch() {
        val miui=HukoriSmsSubscriptionSelection(HukoriSmsProviderContracts.Profile.NORMALIZED_SIM,7,setOf(7,8))
        assertTrue(miui.belongs(7));assertFalse(miui.belongs(8));assertFalse(miui.belongs(15))
        assertFalse(miui.belongs(0));assertFalse(miui.belongs(null))
        assertEquals(listOf("7","0","7","8"),miui.arguments)
        val platform=HukoriSmsSubscriptionSelection(HukoriSmsProviderContracts.Profile.PLATFORM,0,setOf(0))
        assertTrue(platform.belongs(0));assertFalse(platform.belongs(-1))
        val all=HukoriSmsSubscriptionSelection(HukoriSmsProviderContracts.Profile.NORMALIZED_SIM,null)
        assertNull(all.predicate);assertTrue(all.belongs(0));assertTrue(all.belongs(null))
    }

}
