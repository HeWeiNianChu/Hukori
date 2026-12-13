package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

class HukoriPlatformContractsTest {
    class User(val id:Int)
    open class LegacyContext(private val user:Int=0,private val pkg:String="android") {
        var creates=0
        fun getUserId()=user
        fun getPackageName()=pkg
        fun getOpPackageName()=pkg
        open fun createPackageContextAsUser(pkg:String,flags:Int,handle:User):LegacyContext {
            assertEquals(0,flags);creates++;return LegacyContext(handle.id,pkg)
        }
    }
    class ModernContext:LegacyContext() {
        var modern=0
        fun createContextAsUser(handle:User,flags:Int):LegacyContext {assertEquals(0,flags);modern++;return LegacyContext(handle.id)}
    }
    open class ModernContract(private val user:Int=0,private val pkg:String="android",private val op:String="android") {
        var creates=0;var legacy=0;var fail=false;var wrongIdentity=false
        fun getUserId()=user
        fun getPackageName()=pkg
        fun getOpPackageName()=op
        fun createContextAsUser(handle:User,flags:Int):ModernContract {
            creates++;assertEquals(0,flags)
            if(fail)error("original-rejection")
            return ModernContract(handle.id,pkg,if(wrongIdentity)"another-package" else op)
        }
        fun createPackageContextAsUser(pkg:String,flags:Int,handle:User):ModernContract {legacy++;return ModernContract(handle.id,pkg,pkg)}
    }
    class WrongUserContext:LegacyContext() {
        override fun createPackageContextAsUser(pkg:String,flags:Int,handle:User):LegacyContext=this
    }
    @Test fun legacyCrossUserPreservesAttributionAndSameUserBorrowsContext() {
        val base=LegacyContext();val methods=HukoriUserContextMethods(LegacyContext::class.java,User::class.java)
        assertSame(base,methods.create(base,User(0),0));assertEquals(0,base.creates)
        val scoped=methods.create(base,User(10),10) as LegacyContext
        assertEquals(10,scoped.getUserId());assertEquals("android",scoped.getOpPackageName());assertEquals(1,base.creates)
    }
    @Test fun contextReturnBaseClassIsValidatedWithoutRequiringSameSubclass() {
        // Production method declarations return Context, not ContextImpl/ContextWrapper.
        val base=ModernContext()
        assertNull(HukoriMethodContracts.optional(ModernContext::class.java,"createContextAsUser",ModernContext::class.java,User::class.java,Integer.TYPE))
        assertNotNull(HukoriMethodContracts.optional(ModernContext::class.java,"createContextAsUser",LegacyContext::class.java,User::class.java,Integer.TYPE))
        val wrong=WrongUserContext();val methods=HukoriUserContextMethods(LegacyContext::class.java,User::class.java)
        assertThrows(IllegalStateException::class.java) {methods.create(wrong,User(10),10)}
    }
    @Test fun modernContextWinsWithoutExecutingLegacyOnRejectionOrWrongIdentity() {
        val base=ModernContract();val methods=HukoriUserContextMethods(ModernContract::class.java,User::class.java)
        assertEquals(12,(methods.create(base,User(12),12) as ModernContract).getUserId())
        base.fail=true
        assertEquals("original-rejection",assertThrows(IllegalStateException::class.java) {methods.create(base,User(12),12)}.message)
        base.fail=false;base.wrongIdentity=true
        assertThrows(IllegalStateException::class.java) {methods.create(base,User(12),12)}
        assertEquals(3,base.creates);assertEquals(0,base.legacy)
    }
    class Token
    interface Callback
    open class OldToast {
        var calls=0
        fun enqueueTextToast(pkg:String,token:Token,text:CharSequence,duration:Int,display:Int,callback:Callback?) {
            assertEquals("android",pkg);assertEquals("text",text);assertEquals(1,duration);assertEquals(3,display);assertNull(callback);calls++
        }
    }
    class MiddleToast {
        var calls=0
        fun enqueueTextToast(pkg:String,token:Token,text:CharSequence,duration:Int,ui:Boolean,display:Int,callback:Callback?) {assertFalse(ui);calls++}
    }
    class NewToast {
        var calls=0;var accepted=true;var fail=false
        fun enqueueTextToast(pkg:String,token:Token,text:CharSequence,duration:Int,ui:Boolean,display:Int,callback:Callback?):Boolean {
            calls++;if(fail)throw IllegalStateException("unknown-after-submit");return accepted
        }
    }
    private fun prepare(target:Any)=requireNotNull(HukoriToastMethods.prepare(target,target.javaClass,Token::class.java,Callback::class.java))
    class Compatibility {
        companion object {
            var enabled=true
            @JvmStatic fun isChangeEnabled(id:Long):Boolean {assertEquals(147798919L,id);return enabled}
        }
    }
    @Test fun toastKeepsLiveCompatibilityOverridesAndRequiresStaticBooleanContract() {
        val policy=requireNotNull(HukoriToastPolicy.prepare(Compatibility::class.java))
        Compatibility.enabled=true;assertTrue(policy.systemText())
        Compatibility.enabled=false;assertFalse(policy.systemText())
        assertNull(HukoriToastPolicy.prepare(Any::class.java))
        assertNull(HukoriMethodContracts.optional(Compatibility::class.java,"isChangeEnabled",java.lang.Boolean.TYPE,java.lang.Long.TYPE))
    }
    @Test fun toastSupportsEachObservedSignatureAndNeverReplaysFalseOrThrownCalls() {
        val old=OldToast();prepare(old).submit("android",Token(),"text",1,false,3);assertEquals(1,old.calls)
        val middle=MiddleToast();prepare(middle).submit("android",Token(),"text",1,false,3);assertEquals(1,middle.calls)
        val modern=NewToast();val call=prepare(modern)
        call.submit("android",Token(),"text",1,false,3)
        modern.accepted=false
        assertThrows(IllegalStateException::class.java) {call.submit("android",Token(),"text",1,false,3)}
        modern.fail=true
        val failure=assertThrows(IllegalStateException::class.java) {call.submit("android",Token(),"text",1,false,3)}
        assertEquals("unknown-after-submit",failure.message);assertEquals(3,modern.calls)
        assertNull(HukoriToastMethods.prepare(Any(),Any::class.java,Token::class.java,Callback::class.java))
    }
}
