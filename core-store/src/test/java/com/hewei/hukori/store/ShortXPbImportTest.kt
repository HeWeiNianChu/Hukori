package com.hewei.hukori.store

import com.google.protobuf.CodedOutputStream
import org.junit.Assert.*
import org.junit.Test

class ShortXPbImportTest {
    private fun message(write:(CodedOutputStream)->Unit):ByteArray {
        val out=java.io.ByteArrayOutputStream();val coded=CodedOutputStream.newInstance(out);write(coded);coded.flush();return out.toByteArray()
    }
    private fun fixture(unknown:Boolean=false):ByteArray {
        val js=message{it.writeString(1,"2+2");if(unknown)it.writeString(87,"unknown")}
        val any=message{it.writeString(1,"type.googleapis.com/ExecuteJS");it.writeByteArray(2,js)}
        val da=message{it.writeByteArray(1,any);it.writeString(2,"id");it.writeString(6,"Old DA");it.writeInt32(9,2)}
        val list=message{it.writeByteArray(1,da)}
        return message{it.writeUInt32NoTag(list.size);it.writeRawBytes(list)}
    }
    @Test fun lengthDelimitedListImportsImplementedScriptSubset() {
        val result=ShortXPbImport.parse(fixture(),"das.pb")
        assertTrue(result.issues.toString(),result.canImport);assertEquals("2+2",result.rules.single().actions.single().source)
    }
    @Test fun unknownExecutableFieldBlocksRatherThanDisappears() {
        val result=ShortXPbImport.parse(fixture(true),"das.pb");assertFalse(result.canImport);assertTrue(result.issues.any{it.contains("87")})
    }
    @Test fun malformedLengthAndAmbiguousFileAreRejected() {
        assertThrows(Exception::class.java){ShortXPbImport.parse(fixture()+byteArrayOf(0),"das.pb")}
        assertThrows(Exception::class.java){ShortXPbImport.parse(fixture(),"unknown.pb")}
    }
    @Test fun methodMutationExpressionSurvivesBinaryImport(){
        val expression=message{it.writeString(1,"param.returnAndSkip(7)");it.writeString(2,"captured")}
        val returns=message{it.writeString(1,"type.googleapis.com/MethodHookConstraintReturnType");it.writeByteArray(2,message{x->x.writeString(1,"int")})}
        val hook=message{it.writeString(1,"example.app");it.writeString(2,"example.Target");it.writeString(3,"value");it.writeBool(4,true);it.writeByteArray(5,expression);it.writeInt32(6,2);it.writeByteArray(7,returns)}
        val any=message{it.writeString(1,"type.googleapis.com/MethodHook");it.writeByteArray(2,hook)}
        val rule=message{it.writeByteArray(1,any);it.writeString(4,"test");it.writeString(9,"Mutation");it.writeInt32(18,2)}
        val list=message{it.writeByteArray(1,rule)};val result=ShortXPbImport.parse(message{it.writeUInt32NoTag(list.size);it.writeRawBytes(list)},"rules.pb")
        assertTrue(result.issues.toString(),result.canImport)
        val spec=result.rules.single().hook!!;assertEquals("example.app",spec.processName)
        assertEquals(com.hewei.hukori.model.HookMode.MUTATE,spec.mode);assertEquals("param.returnAndSkip(7)",spec.expressions.single().expressionMVEL)
        assertEquals("captured",spec.expressions.single().contextKey)
    }
    @Test fun binaryVariableImportPreservesPackedInt64ListSecretAndOperations() {
        fun any(type:String,data:ByteArray)=message{it.writeString(1,"type.googleapis.com/$type");it.writeByteArray(2,data)}
        val packed=message{it.writeInt64NoTag(Long.MAX_VALUE);it.writeInt64NoTag(-1L)}
        val typed=any("Int64ListVar",message{it.writeByteArray(1,packed)})
        val global=message{it.writeString(1,"秘密");it.writeByteArray(2,typed);it.writeByteArray(3,any("Int64ListVar",byteArrayOf()));it.writeBool(5,true)}
        val create=any("CreateGlobalVar",message{it.writeByteArray(1,global)})
        val write=any("WriteGlobalVar",message{it.writeString(1,"秘密");it.writeString(2,"1");it.writeInt32(3,15)})
        val da=message{it.writeByteArray(1,create);it.writeByteArray(1,write);it.writeString(2,"vars");it.writeString(6,"Variables");it.writeInt32(9,2)}
        val list=message{it.writeByteArray(1,da)}
        val result=ShortXPbImport.parse(message{it.writeUInt32NoTag(list.size);it.writeRawBytes(list)},"das.pb")
        assertTrue(result.issues.toString(),result.canImport)
        val nodes=result.rules.single().actions
        assertEquals("variable.global.create",nodes[0].provider)
        assertEquals("true",nodes[0].configuration.getValue("secret").toString())
        assertTrue(nodes[0].configuration.getValue("value").toString().contains(Long.MAX_VALUE.toString()))
        assertEquals("15",nodes[1].configuration.getValue("legacyOp").toString())
    }

}
