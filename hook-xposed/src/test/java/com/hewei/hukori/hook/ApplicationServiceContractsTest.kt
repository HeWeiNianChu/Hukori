package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test

class ApplicationServiceContractsTest {
    class OldProcess { var reason="";fun kill(message:String,noisy:Boolean) { check(noisy);reason=message } }
    class MiddleProcess { var reason="";fun kill(message:String,code:Int,noisy:Boolean) { check(code==13 && noisy);reason=message } }
    class NewProcess { var reason="";fun killLocked(message:String,code:Int,noisy:Boolean) { check(code==13 && noisy);reason=message } }
    class IntSim { fun setUiccApplicationsEnabled(enabled:Boolean,sub:Int):Int { check(!enabled && sub==42);return 1 } }
    class VoidSim { var called=false;fun setUiccApplicationsEnabled(enabled:Boolean,sub:Int) { check(enabled && sub==73);called=true } }
    class WrongSim { fun setUiccApplicationsEnabled(enabled:Boolean,sub:Int):Boolean = enabled && sub==1 }
    @Test fun processAdaptersPreserveExactKnownSignatures() {
        for(process in listOf(OldProcess(),MiddleProcess(),NewProcess())) {
            val method=applicationProcessKillMethod(process.javaClass)
            if(method.parameterCount==2) ApplicationMembers.call(method,process,"test",true)
            else ApplicationMembers.call(method,process,"test",13,true)
            val reason=process.javaClass.getMethod("getReason").invoke(process)
            assertEquals("test",reason)
        }
    }
    @Test fun simAdaptersPreserveReturnMeaningAndNeverGuessAnotherSignature() {
        val old=IntSim();val oldCall=applicationSimMutation(HukoriCallTarget(old,IntSim::class.java))
        assertEquals(1,oldCall.invokeWithArguments(false,42))
        val fresh=VoidSim();val freshCall=applicationSimMutation(HukoriCallTarget(fresh,VoidSim::class.java))
        assertNull(freshCall.invokeWithArguments(true,73));assertTrue(fresh.called)
        assertThrows(CapabilityUnavailable::class.java) { applicationSimMutation(HukoriCallTarget(WrongSim(),WrongSim::class.java)) }
    }
}
