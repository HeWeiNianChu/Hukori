package com.hewei.hukori.files;

import java.io.*;
import java.nio.charset.StandardCharsets;

final class FileWire {
    static final int HELLO=1, STAT=2, ACCESS=3, LIST_OPEN=4, LIST_NEXT=5, CLOSE=6,
        OPEN=7, READ=8, WRITE=9, SEEK=10, AVAILABLE=11, SYNC=12, MKDIR=13, CREATE=14,
        RENAME=15, REMOVE=16, CHMOD=17, MTIME=18, SPACE=19, REALPATH=20, END=21, CANCEL=22, BEGIN=23, COPY=24;
    static final int VERSION=3, BEGIN_WITH=0x10000, BEGIN_REJECTED=0x10001, CHUNK=1024*1024, MAX_FRAME=CHUNK+64;
    static final int IN_FLIGHT_BYTES=8*1024*1024, COPY_BYTES=8*1024*1024;
    static final int DEFAULT_REQUEST=2*(4096+4)+28;
    static int replyLimit(int op) { return op==READ ? CHUNK+4 : (op==LIST_NEXT||op==LIST_OPEN) ? 64*1024 : 4104; }
    interface Encoder { void write(DataOutputStream out) throws IOException; }
    static void string(DataOutputStream out,String text) throws IOException {
        byte[] bytes=text.getBytes(StandardCharsets.UTF_8);
        if(text.indexOf('\0')>=0 || bytes.length>4096)throw new IOException("Invalid file path");
        out.writeInt(bytes.length);out.write(bytes);
    }
    static String string(DataInputStream in) throws IOException {
        int n=in.readInt();if(n<0||n>4096)throw new IOException("Invalid file string frame");
        byte[] b=new byte[n];in.readFully(b);return new String(b,StandardCharsets.UTF_8);
    }
    static final class FileError extends IOException {
        final int errno;
        FileError(int errno,String message) { super(message+" (errno="+errno+")");this.errno=errno; }
    }
}
