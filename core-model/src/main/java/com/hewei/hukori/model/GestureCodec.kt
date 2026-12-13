package com.hewei.hukori.model

import com.google.protobuf.CodedInputStream
import com.google.protobuf.CodedOutputStream
import java.io.*

/** Length-delimited Protobuf packets, bounded before allocating or descending. No Android dependency. */
object GestureCodec {
    private val magic = byteArrayOf(72, 75, 71, 1)
    private fun message(block: (CodedOutputStream) -> Unit): ByteArray = ByteArrayOutputStream().also { b ->
        val o = CodedOutputStream.newInstance(b); block(o); o.flush()
    }.toByteArray()
    private fun CodedOutputStream.child(field: Int, block: (CodedOutputStream) -> Unit) = writeByteArray(field, message(block))
    fun encode(packet: GesturePacket): ByteArray = message { o -> when (packet) {
        is GesturePacket.Geometry -> o.child(1) { g -> g.writeUInt32(1,packet.value.width); g.writeUInt32(2,packet.value.height); g.writeUInt32(3,packet.value.rotation) }
        is GesturePacket.Motion -> o.child(2) { v ->
            val m = packet.value; v.writeUInt32(1,m.action); v.writeUInt64(2,m.downMs)
            m.pointers.forEach { p -> v.child(3) { it.writeUInt32(1,p.id); it.writeUInt32(2,p.tool) } }
            m.samples.forEach { s -> v.child(4) { x ->
                x.writeUInt64(1,s.timeMs); s.coords.forEach { c -> x.child(2) { a ->
                    a.writeTag(1,2); a.writeUInt32NoTag(44); c.values().forEach(a::writeFloatNoTag)
                } }
            } }
            v.writeUInt32(5,m.source); v.writeUInt32(6,m.metaState); v.writeUInt32(7,m.buttonState); v.writeUInt32(8,m.edgeFlags); v.writeUInt32(9,m.flags)
        }
        is GesturePacket.End -> o.child(3) { it.writeString(1,packet.reason); it.writeBool(2,packet.truncated) }
    } }.also { require(it.size in 1..GestureLimits.PACKET_BYTES) { "手势数据块过大" } }
    private inline fun fields(bytes: ByteArray, block: (Int,CodedInputStream) -> Boolean) {
        val input = CodedInputStream.newInstance(bytes); input.setSizeLimit(GestureLimits.PACKET_BYTES); input.setRecursionLimit(8)
        while (!input.isAtEnd) { val tag = input.readTag(); require(tag != 0); if (!block(tag,input)) require(input.skipField(tag)) }
    }
    fun decode(bytes: ByteArray): GesturePacket {
        require(bytes.size in 1..GestureLimits.PACKET_BYTES)
        var packet: GesturePacket? = null
        fields(bytes) { tag, i -> when(tag) {
            10 -> { require(packet == null); var w=0;var h=0;var r=0
                fields(i.readByteArray()) { t,g -> when(t) {8->{w=g.readUInt32();true};16->{h=g.readUInt32();true};24->{r=g.readUInt32();true};else->false} }
                packet=GesturePacket.Geometry(GestureGeometry(w,h,r));true }
            18 -> { require(packet == null); packet=GesturePacket.Motion(motion(i.readByteArray()));true }
            26 -> { require(packet == null);var reason="";var truncated=false
                fields(i.readByteArray()) {t,g->when(t){10->{reason=g.readStringRequireUtf8();true};16->{truncated=g.readBool();true};else->false}}
                require(reason.length <= 128);packet=GesturePacket.End(reason,truncated);true }
            else -> false
        } }
        return requireNotNull(packet) { "不支持的手势数据块" }
    }
    private fun motion(bytes: ByteArray): GestureMotion {
        var action=0;var down=0L;var source=0;var meta=0;var buttons=0;var edges=0;var flags=0
        val pointers=ArrayList<GesturePointer>();val samples=ArrayList<GestureSample>()
        fields(bytes) {t,i->when(t) {
            8->{action=i.readUInt32();true};16->{down=i.readUInt64();true}
            26->{require(pointers.size<32);var id=0;var tool=0
                fields(i.readByteArray()){p,v->when(p){8->{id=v.readUInt32();true};16->{tool=v.readUInt32();true};else->false}}
                pointers+=GesturePointer(id,tool);true}
            34->{require(samples.size<256);samples+=sample(i.readByteArray());true}
            40->{source=i.readUInt32();true};48->{meta=i.readUInt32();true};56->{buttons=i.readUInt32();true}
            64->{edges=i.readUInt32();true};72->{flags=i.readUInt32();true};else->false
        } }
        return GestureMotion(action,down,pointers,samples,source,meta,buttons,edges,flags)
    }
    private fun sample(bytes: ByteArray): GestureSample {
        var time=0L;val coords=ArrayList<GestureCoords>()
        fields(bytes){t,i->when(t){
            8->{time=i.readUInt64();true}
            18->{require(coords.size<32);var axes:FloatArray?=null
                fields(i.readByteArray()){c,v->if(c==10){require(axes==null);val raw=v.readByteArray();require(raw.size==44)
                    val values=CodedInputStream.newInstance(raw);axes=FloatArray(11){values.readFloat()};true}else false}
                val a=requireNotNull(axes);coords+=GestureCoords(a[0],a[1],a[2],a[3],a[4],a[5],a[6],a[7],a[8],a[9],a[10]);true}
            else->false
        }}
        return GestureSample(time,coords)
    }
    class Writer(private val output: OutputStream) : Closeable {
        var bytes = 4L; private set
        init { output.write(magic) }
        fun append(packet: GesturePacket) {
            val data=encode(packet);val size=CodedOutputStream.computeUInt32SizeNoTag(data.size)
            require(bytes+size+data.size<=GestureLimits.BYTES) { "手势文件达到32MiB上限" }
            val c=CodedOutputStream.newInstance(output);c.writeUInt32NoTag(data.size);c.writeRawBytes(data);c.flush()
            bytes+=size+data.size
        }
        fun flush()=output.flush()
        override fun close()=output.close()
    }
    class Reader(private val input: InputStream) : Closeable {
        var bytes=4L;private set
        init { require(ByteArray(4) { input.read().also { require(it>=0) }.toByte() }.contentEquals(magic)) { "不支持的手势文件版本" } }
        fun next(): GesturePacket? {
            val first=input.read();if(first<0)return null
            var size=first and 127;var b=first;var shift=7;bytes++
            while(b and 128!=0) {require(shift<=21);b=input.read();require(b>=0);bytes++;size=size or ((b and 127) shl shift);shift+=7}
            require(size in 1..GestureLimits.PACKET_BYTES && bytes+size<=GestureLimits.BYTES) { "手势数据预算超限" }
            val data=ByteArray(size);var at=0
            while(at<size){val n=input.read(data,at,size-at);require(n>0){"手势文件不完整"};at+=n};bytes+=size
            return decode(data)
        }
        override fun close()=input.close()
    }
    fun validate(input: InputStream): GestureSummary = Reader(input).use { reader ->
        val validator=GestureValidator();while(true)validator.accept(reader.next() ?: break);validator.finish()
    }
}

/** Snapshot after an accepted event; lifted pointers must not appear in a later synthetic CANCEL. */
fun GestureMotion.activeAfter(): GestureMotion? = when(phase) {
    1,3 -> null
    6 -> copy(action=2,pointers=pointers.filterIndexed { i,_->i!=index },
        samples=listOf(samples.last().let { it.copy(coords=it.coords.filterIndexed { i,_->i!=index }) }))
    else -> copy(action=2,samples=listOf(samples.last()))
}
