package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class HookMutationTest {
    open class Parent {fun inherited(value:Int)=value}
    class Child:Parent()
    class Target {fun increment(value:Int)=value+1}
    interface DefaultContract {fun value(value:Int):Int=value+10}
    class DefaultTarget:DefaultContract
    class DescriptorTarget {fun value(first:IntArray,second:Array<String>,third:Long):Boolean=first.isEmpty()&&second.isEmpty()&&third==0L}
    private val method=Target::class.java.getDeclaredMethod("increment",Int::class.javaPrimitiveType)
    private fun plan(expression:String,phase:Phase=Phase.BEFORE,id:String="rule")=PreparedHookMutation(
        HookOwner(id,1,HookSpec(mode=HookMode.MUTATE,phase=phase,callbackBudgetMs=0,expressions=listOf(HookExpression(expression,"out")))),javaClass.classLoader!!){_,_->}
    private fun call(before:List<PreparedHookMutation> = emptyList(),after:List<PreparedHookMutation> = emptyList(),proceed:(Array<Any?>)->Any? = { (it[0] as Int)+1 }):Any? =
        HookMutationCall.invoke(method,Target(),arrayOf(1),before,after,Any(),{_,_->},{_,_,_,_,_->},proceed)
    @Test fun modifyArgumentAndAfterResult(){assertEquals(12,call(listOf(plan("param.args[0] = 5")),listOf(plan("param.setResult(param.result * 2)",Phase.AFTER))))}
    @Test fun setResultBeforeDoesNotSkip(){assertEquals(2,call(listOf(plan("param.setResult(9)"))))}
    @Test fun returnAndSkipCallsOriginalZeroTimes(){assertEquals(7,call(listOf(plan("param.returnAndSkip(7)"))){error("must not proceed")})}
    @Test fun exceptionPreservedUnlessExplicitlyCleared(){
        assertThrows(IllegalStateException::class.java){call(after=listOf(plan("param.setResult(7)",Phase.AFTER))){throw IllegalStateException("original")}}
        assertEquals(7,call(after=listOf(plan("param.setThrowable(null); param.setResult(7)",Phase.AFTER))){throw IllegalStateException("original")})
    }
    @Test fun throwAndSkip(){assertThrows(IllegalArgumentException::class.java){call(listOf(plan("param.throwAndSkip(new java.lang.IllegalArgumentException('skip'))"))){error("must not proceed")}}}
    @Test fun invalidTypesDoNotCorruptOriginalCall(){assertEquals(2,call(listOf(plan("param.args[0] = 'bad'"))));assertEquals(2,call(after=listOf(plan("param.setResult('bad')",Phase.AFTER))))}
    @Test fun multipleOwnersSeeEarlierMutations(){assertEquals(10,call(listOf(plan("param.args[0] = 3",id="first"),plan("param.args[0] = param.args[0] * 3",id="second"))))}
    @Test fun mutationBeforeExpressionFailureIsRetained(){assertEquals(6,call(listOf(plan("param.args[0] = 5; throw new java.lang.IllegalStateException('test')"))))}
    @Test fun inheritedMethodResolvesAgainstItsDeclaringClass(){
        val spec=HookSpec(className=Child::class.java.name,methodName="inherited",parameterTypes=listOf("int"),returnType="int")
        assertEquals(Parent::class.java,ExactHookResolver().resolve(spec,javaClass.classLoader!!).declaringClass)
    }
    @Test fun defaultMethodUsesExactSignatureAndOrdinaryKeysRemainStable(){
        val spec=HookSpec(className=DefaultTarget::class.java.name,methodName="value",parameterTypes=listOf("int"),returnType="int")
        val method=ExactHookResolver().resolve(spec,javaClass.classLoader!!)
        assertEquals(11,method.invoke(DefaultTarget(),1))
        assertEquals(HookMethodKey.of(method),HookMethodKey.of(ExactHookResolver().resolve(spec,javaClass.classLoader!!)))
        val declaration=DefaultContract::class.java.getDeclaredMethod("value",Int::class.javaPrimitiveType)
        assertTrue(declaration.isDefault)
        val failure=assertThrows(IllegalStateException::class.java){ExactHookResolver().resolve(spec.copy(className=DefaultContract::class.java.name),javaClass.classLoader!!)}
        assertTrue(failure.message!!.startsWith("interface_default_requires_concrete_target"))
        assertThrows(IllegalStateException::class.java){ExactHookResolver().resolve(spec.copy(returnType="long"),javaClass.classLoader!!)}
        val signature=DescriptorTarget::class.java.getDeclaredMethod("value",IntArray::class.java,Array<String>::class.java,Long::class.javaPrimitiveType)
        assertEquals("([I[Ljava/lang/String;J)Z",AndroidVirtualMethod.descriptor(signature))
    }
    @Test fun callbackPublishFailureNeverRepeatsOriginal(){
        var calls=0
        val value=HookMutationCall.invoke(method,Target(),arrayOf(2),emptyList(),emptyList(),Any(),{_,_->},{_,_,_,_,_->error("queue failure")}){calls++;3}
        assertEquals(3,value);assertEquals(1,calls)
    }
    @Test fun synchronousContextsPreserveShortXStringValues(){
        val expression=PreparedHookMutation(HookOwner("rule",1,HookSpec(mode=HookMode.MUTATE,callbackBudgetMs=0,
            expressions=listOf(HookExpression("null","empty"),HookExpression("7","number"),HookExpression("'last'","number")))),javaClass.classLoader!!){_,_->}
        val param=HukoriHookParam(method,Target(),arrayOf(1),null,null,true)
        assertEquals(mapOf("empty" to "","number" to "last"),expression.evaluate(param,Any()))
    }
    @Test fun concurrentSynchronousModificationNeverSilentlyDrops(){
        val prepared=plan("param.args[0] = param.args[0]+5")
        val gate=java.util.concurrent.CountDownLatch(1);val failures=java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val threads=(0..15).map{Thread({try{gate.await();repeat(50){assertEquals(7,call(listOf(prepared)))}}catch(e:Throwable){failures.add(e)}}).apply{start()}}
        gate.countDown();threads.forEach{it.join(10000)};assertTrue(threads.none{it.isAlive});assertTrue(failures.joinToString(),failures.isEmpty())
    }
}
