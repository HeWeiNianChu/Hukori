package com.hewei.hukori.validation;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Bounded test-only protobuf wire values for the checked-in store.proto, independent of R8 names. */
final class CapabilityStoreWire {
    static final int LIMIT = 256 * 1024;
    static void require(boolean value, String message) {
        if (!value) throw new IllegalArgumentException(message);
    }
    static final class Field {
        final int number, type; final long numberValue; final byte[] bytes;
        Field(int number, int type, long value, byte[] bytes) {
            this.number=number;this.type=type;this.numberValue=value;this.bytes=bytes;
        }
    }
    static final class Message {
        final List<Field> fields = new ArrayList<>();
        List<Field> all(int number) {
            List<Field> result=new ArrayList<>();
            for(Field value:fields)if(value.number==number)result.add(value);
            return result;
        }
        Field one(int number,int type) {
            List<Field> values=all(number);require(values.size()<=1,"Duplicate singular field "+number);
            if(values.isEmpty())return null;
            Field value=values.get(0);require(value.type==type,"Wrong wire type "+number);return value;
        }
        long number(int number) {Field v=one(number,0);return v==null?0:v.numberValue;}
        byte[] bytes(int number) {Field v=one(number,2);return v==null?new byte[0]:v.bytes;}
        String text(int number) throws Exception {return textBytes(bytes(number));}
        Message message(int number) {return decode(bytes(number));}
        List<byte[]> repeatedBytes(int number) {
            List<byte[]> result=new ArrayList<>();
            for(Field value:all(number)){require(value.type==2,"Wrong repeated wire type");result.add(value.bytes);}
            return result;
        }
    }
    static String textBytes(byte[] bytes) throws Exception {
        return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
    }
    static final class Reader {
        final byte[] bytes; int offset;
        Reader(byte[] bytes){this.bytes=bytes;require(bytes!=null&&bytes.length<=LIMIT,"Message budget");}
        long varint() {
            long value=0;
            for(int i=0;i<10;i++) {
                require(offset<bytes.length,"Truncated varint");int b=bytes[offset++]&255;
                require(i<9 || (b&254)==0,"Varint overflow");value|=(long)(b&127)<<(7*i);
                if((b&128)==0)return value;
            }
            throw new IllegalArgumentException("Unterminated varint");
        }
        byte[] take(int size) {
            require(size>=0 && size<=bytes.length-offset,"Truncated length");
            byte[] result=java.util.Arrays.copyOfRange(bytes,offset,offset+size);offset+=size;return result;
        }
    }
    static Message decode(byte[] bytes) {
        Reader r=new Reader(bytes);Message result=new Message();
        while(r.offset<bytes.length) {
            require(result.fields.size()<4096,"Field budget");long tag=r.varint();
            require(tag>0 && tag<=0xffffffffL && (tag>>>3)>0,"Invalid tag");
            int number=(int)(tag>>>3),type=(int)(tag&7);long value=0;byte[] data=null;
            switch(type) {
                case 0:value=r.varint();break;
                case 1:data=r.take(8);break;
                case 2:long size=r.varint();require(size>=0&&size<=LIMIT,"Length budget");data=r.take((int)size);break;
                case 5:data=r.take(4);break;
                default:throw new IllegalArgumentException("Unsupported wire type "+type);
            }
            result.fields.add(new Field(number,type,value,data));
        }
        return result;
    }
    static final class Writer {
        final ByteArrayOutputStream output=new ByteArrayOutputStream();
        void varint(long value) {
            do {int b=(int)(value&127);value>>>=7;output.write(value==0?b:b|128);}while(value!=0);
            require(output.size()<=LIMIT,"Message budget");
        }
        void tag(int field,int wire) {require(field>0&&field<=0x1fffffff,"Invalid field");varint(((long)field<<3)|wire);}
        Writer number(int field,long value) {tag(field,0);varint(value);return this;}
        Writer bytes(int field,byte[] value) {
            require(value.length<=LIMIT,"Value budget");tag(field,2);varint(value.length);
            require(output.size()+value.length<=LIMIT,"Message budget");output.write(value,0,value.length);return this;
        }
        Writer text(int field,String value) {return bytes(field,value.getBytes(StandardCharsets.UTF_8));}
        byte[] build(){return output.toByteArray();}
    }
}
