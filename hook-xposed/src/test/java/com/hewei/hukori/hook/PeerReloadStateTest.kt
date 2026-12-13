package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.HookOwner
import com.hewei.hukori.store.proto.StoreProto as P
import org.junit.Assert.*
import org.junit.Test

class PeerReloadStateTest {
    private val owner=HookOwner("owned",73,HookSpec(packageName="com.android.systemui",processName="com.android.systemui",
        className="owned.Fixture",methodName="value",parameterTypes=listOf("int"),returnType="int",mode=HookMode.MUTATE,
        expressions=listOf(HookExpression("param.setResult(7)","result"))),commandId="parent-command")
    @Test fun restoresHooksWithNoBackendAndRetainsExpressions() {
        val original=arrayListOf(owner)
        val bytes=PeerReloadState.encode(original,10)
        original.clear()
        assertEquals(listOf(owner),PeerReloadState.decode(bytes,"com.android.systemui","com.android.systemui",10))
    }
    @Test fun emptyPlansStillRestoreWithoutBackend() {
        assertTrue(PeerReloadState.decode(PeerReloadState.encode(emptyList(),0),"owned","owned",0).isEmpty())
    }
    @Test fun differentUsersAndTargetsCannotReuseAPlan() {
        val bytes=PeerReloadState.encode(listOf(owner),10)
        assertThrows(IllegalStateException::class.java){PeerReloadState.decode(bytes,"com.android.systemui","com.android.systemui",0)}
        assertThrows(IllegalStateException::class.java){PeerReloadState.decode(bytes,"other","other",10)}
        assertThrows(IllegalStateException::class.java){PeerReloadState.decode(bytes,"com.android.systemui","com.android.systemui:worker",10)}
    }
    @Test fun duplicateOrIncompletePlansCannotRestorePartialHooks() {
        val duplicate=PeerReloadState.encode(listOf(owner,owner),10)
        assertThrows(IllegalStateException::class.java){PeerReloadState.decode(duplicate,"com.android.systemui","com.android.systemui",10)}
        val partial=P.HookPlan.parseFrom(PeerReloadState.encode(listOf(owner),10)).toBuilder().setNext("more").build().toByteArray()
        assertThrows(IllegalStateException::class.java){PeerReloadState.decode(partial,"com.android.systemui","com.android.systemui",10)}
    }
    @Test fun invalidBytesFailBeforeTheNewGenerationAcceptsWork() {
        assertThrows(Exception::class.java){PeerReloadState.decode(byteArrayOf(-1),"owned","owned",0)}
    }
    @Test fun nativeSmsInterestSurvivesReloadWithoutBecomingMethodExpressions() {
        val sms=HookOwner("sms",91,HookSpec(packageName="com.android.phone",processName="com.android.phone",
            className="com.android.internal.telephony.InboundSmsHandler",methodName="smsReception"),
            provider=TelephonyTriggers.SMS,smsNormal=true,smsBlocked=true)
        val result=PeerReloadState.decode(PeerReloadState.encode(listOf(sms),10),"com.android.phone","com.android.phone",10).single()
        assertEquals(sms,result);assertTrue(result.spec.expressions.isEmpty())
    }
}
