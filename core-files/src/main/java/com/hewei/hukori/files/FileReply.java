package com.hewei.hukori.files;

import java.io.*;

/** Keeps the transfer reservation until the caller has consumed (or discarded) the reply. */
final class FileReply extends DataInputStream {
    private static final ByteArrayInputStream EMPTY=new ByteArrayInputStream(new byte[0]);
    private Runnable release;
    FileReply(byte[] bytes, Runnable release) { super(bytes.length==0?EMPTY:new ByteArrayInputStream(bytes)); this.release = release; }
    @Override public synchronized void close() {
        if (release == null) return;
        Runnable action = release; release = null;
        in = EMPTY;
        action.run();
    }
}
