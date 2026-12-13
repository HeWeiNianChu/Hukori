package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

class SensorElfTest {
    @Test fun malformedInputsFailClosed() {
        for(data in listOf(ByteArray(0),ByteArray(80),ByteArray(53) { 0x7f.toByte() })) assertThrows(Exception::class.java) { SensorElf.parse(data) }
    }
    @Test fun fileSizeBudgetRejectsOversizedInputBeforeParsing() {
        assertThrows(IllegalArgumentException::class.java) { SensorElf.parse(image().copyOf(SensorElf.MAX_FILE + 1)) }
    }
    @Test fun incompleteSymbolsCannotBecomeCallableAddresses() {
        assertThrows(IllegalArgumentException::class.java) { SensorElf.Image(64,183,emptyMap()).addresses() }
        val symbols=mapOf(SensorElf.READ to SensorElf.Symbol(0x1000,80,2),SensorElf.UPDATE to SensorElf.Symbol(0x2000,200,2))
        assertThrows(IllegalArgumentException::class.java) { SensorElf.Image(64,183,symbols).addresses() }
    }
    @Test fun suppliedRealElfIsParsedWithoutExecutingNativeCode() {
        val path=System.getProperty("hukori.sensor.sample")
        org.junit.Assume.assumeTrue("Supply -Dhukori.sensor.sample to verify the archived real ELF", path != null)
        val data=File(requireNotNull(path)).readBytes()
        val image=SensorElf.parse(data)
        assertEquals(64,image.bits);assertEquals(183,image.machine)
        assertTrue(image.addresses()[0]>0);assertTrue(image.addresses()[2]>0)
        assertThrows(Exception::class.java) { SensorElf.parse(data.copyOf(data.size/2)) }
    }
    private fun image(extra: Pair<String,SensorElf.Symbol>?=null, debug:ByteArray?=null):ByteArray {
        val names=listOf(SensorElf.READ,SensorElf.UPDATE,SensorElf.DESTRUCTOR,SensorElf.DELETE,SensorElf.GONE,SensorElf.ACTIVE,SensorElf.IDLE)
        val symbols=names.mapIndexed { i,name->name to SensorElf.Symbol(0x4000L+i*256,64,2) }+listOfNotNull(extra)
        val sectionNames="\u0000.shstrtab\u0000.strtab\u0000.symtab\u0000.gnu_debugdata\u0000"
        val strings=buildString { append('\u0000');symbols.forEach { append(it.first);append('\u0000') } }
        val out=ByteArray(4096+(debug?.size ?: 0));val b=ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0,0x464c457f);out[4]=2;out[5]=1;out[6]=1;b.putShort(16,3);b.putShort(18,183)
        b.putLong(40,64);b.putShort(58,64);b.putShort(60,if(debug==null)4 else 5);b.putShort(62,1)
        fun section(index:Int,name:String,type:Int,offset:Long,size:Long,link:Int=0,entry:Long=0) {
            val at=64+index*64;b.putInt(at,sectionNames.indexOf(name));b.putInt(at+4,type);b.putLong(at+24,offset);b.putLong(at+32,size);b.putInt(at+40,link);b.putLong(at+56,entry)
        }
        section(1,".shstrtab",3,512,sectionNames.length.toLong());sectionNames.toByteArray().copyInto(out,512)
        section(2,".strtab",3,1024,strings.length.toLong());strings.toByteArray().copyInto(out,1024)
        section(3,".symtab",2,2048,(symbols.size+1)*24L,2,24)
        symbols.forEachIndexed { i,(name,symbol)->val at=2048+(i+1)*24;b.putInt(at,strings.indexOf(name));out[at+4]=symbol.type.toByte();b.putShort(at+6,1);b.putLong(at+8,symbol.value);b.putLong(at+16,symbol.size) }
        if(debug!=null) { section(4,".gnu_debugdata",1,4096,debug.size.toLong());debug.copyInto(out,4096) }
        return out
    }
    private fun compress(data:ByteArray):ByteArray=ByteArrayOutputStream().also { out->XZOutputStream(out,LZMA2Options(0)).use { it.write(data) } }.toByteArray()
    @Test fun duplicateWrongTypeAndCorruptRangesNeverProduceCallableSymbols() {
        val parsed=SensorElf.parse(image())
        assertEquals(0x4000L,parsed.addresses()[0])
        assertEquals(0L,parsed.copy(symbols=parsed.symbols-SensorElf.UPDATE).addresses()[2])
        assertThrows(Exception::class.java) { SensorElf.parse(image(SensorElf.READ to SensorElf.Symbol(0x9999,64,2))) }
        assertThrows(Exception::class.java) { SensorElf.parse(image(SensorElf.READ to SensorElf.Symbol(0x4000,64,1))) }
        val broken=image();ByteBuffer.wrap(broken).order(ByteOrder.LITTLE_ENDIAN).putLong(40,Long.MAX_VALUE)
        assertThrows(Exception::class.java) { SensorElf.parse(broken) }
    }
    @Test fun compressedSymbolsAreBoundedAndCheckedAgainstOuterImage() {
        assertEquals(0x4000L,SensorElf.parse(image(debug=compress(image()))).addresses()[0])
        val wrongAbi=image();ByteBuffer.wrap(wrongAbi).order(ByteOrder.LITTLE_ENDIAN).putShort(18,62)
        assertThrows(Exception::class.java) { SensorElf.parse(image(debug=compress(wrongAbi))) }
        assertThrows(Exception::class.java) { SensorElf.parse(image(debug=compress(ByteArray(16*1024*1024+1)))) }
        assertThrows(Exception::class.java) { SensorElf.parse(image(debug=byteArrayOf(1,2,3))) }
    }

}
