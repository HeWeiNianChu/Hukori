package com.hewei.hukori.files;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.CharBuffer;

final class RemoteStreams {
    interface Remote {}
    static final class Input extends FileInputStream implements Remote {
        private final FileSession session;private final long handle;private boolean closed;
        Input(FileSession session,File file) throws IOException {super(new FileDescriptor());this.session=session;this.handle=session.open(file,false,false);}
        private void check() throws IOException {if(closed)throw new IOException("Stream closed");}
        @Override public synchronized int read() throws IOException {byte[] b=new byte[1];int n=read(b,0,1);return n<0?-1:b[0]&255;}
        @Override public int read(byte[] b) throws IOException {return read(b,0,b.length);}
        @Override public synchronized int read(byte[] b,int off,int len) throws IOException {check();return session.read(handle,b,off,len);}
        // FileInputStream implements bulk reads through private native FD methods on some JDKs.
        // Override those entry points as well; no operation may touch the dummy superclass FD.
        @Override public byte[] readAllBytes() throws IOException {
            ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[65536];int n;
            while((n=read(b))!=-1){if(out.size()>32*1024*1024-n)throw new IOException("Bulk read exceeds 32 MiB; use chunked reads");out.write(b,0,n);}
            return out.toByteArray();
        }
        @Override public int readNBytes(byte[] b,int offset,int length) throws IOException {
            java.util.Objects.checkFromIndexSize(offset,length,b.length);int total=0,n;
            while(total<length&&(n=read(b,offset+total,length-total))!=-1)total+=n;return total;
        }
        @Override public byte[] readNBytes(int length) throws IOException {
            if(length<0)throw new IllegalArgumentException("Negative length");
            if(length>32*1024*1024)throw new IOException("Bulk read exceeds 32 MiB; use chunked reads");
            byte[] b=new byte[length];return java.util.Arrays.copyOf(b,readNBytes(b,0,length));
        }
        @Override public long transferTo(OutputStream out) throws IOException {
            java.util.Objects.requireNonNull(out);
            if(out instanceof Output && ((Output)out).session==session) {
                Output target=(Output)out;
                // Only this direction acquires both locks; close/read/write never acquire the other stream.
                synchronized(this) { synchronized(target) {
                    check();target.check();long total=0,n;
                    do { n=session.copy(handle,target.handle);total=Math.addExact(total,n); } while(n==FileWire.COPY_BYTES);
                    return total;
                }}
            }
            byte[] b=new byte[65536];long total=0;int n;
            while((n=read(b))!=-1){out.write(b,0,n);total+=n;}return total;
        }
        @Override public synchronized long skip(long n) throws IOException {check();return session.skip(handle,n);}
        @Override public synchronized int available() throws IOException {check();return session.available(handle);}
        @Override public synchronized void close() throws IOException {if(closed)return;closed=true;session.closeHandle(handle);}
        @Override public FileChannel getChannel(){throw new UnsupportedOperationException("Native file streams do not expose a system-process FileChannel");}
    }
    static final class Output extends FileOutputStream implements Remote {
        private final FileSession session;private final long handle;private boolean closed;
        Output(FileSession session,File file,boolean append) throws IOException {super(new FileDescriptor());this.session=session;this.handle=session.open(file,true,append);}
        private void check() throws IOException {if(closed)throw new IOException("Stream closed");}
        @Override public void write(int value) throws IOException {write(new byte[]{(byte)value},0,1);}
        @Override public void write(byte[] b) throws IOException {write(b,0,b.length);}
        @Override public synchronized void write(byte[] b,int off,int len) throws IOException {check();session.write(handle,b,off,len);}
        // Each request is acknowledged after write(2). Like FileOutputStream.flush, no implicit fsync.
        @Override public synchronized void flush() throws IOException {check();}
        @Override public synchronized void close() throws IOException {if(closed)return;closed=true;session.closeHandle(handle);}
        @Override public FileChannel getChannel(){throw new UnsupportedOperationException("Native file streams do not expose a system-process FileChannel");}
    }
    static final class Reader extends FileReader implements Remote {
        private final InputStreamReader delegate;
        Reader(FileSession s,File f,Charset charset) throws IOException {super(new FileDescriptor());delegate=new InputStreamReader(new Input(s,f),charset);}
        @Override public int read() throws IOException {return delegate.read();}
        @Override public int read(char[] b,int off,int len) throws IOException {return delegate.read(b,off,len);}
        @Override public int read(CharBuffer target) throws IOException {return delegate.read(target);}
        @Override public boolean ready() throws IOException {return delegate.ready();}
        @Override public String getEncoding(){return delegate.getEncoding();}
        @Override public void close() throws IOException {delegate.close();}
    }
    static final class Writer extends FileWriter implements Remote {
        private final OutputStreamWriter delegate;
        Writer(FileSession s,File f,boolean append,Charset charset) throws IOException {super(new FileDescriptor());delegate=new OutputStreamWriter(new Output(s,f,append),charset);}
        @Override public void write(int c) throws IOException {delegate.write(c);}
        @Override public void write(char[] b,int off,int len) throws IOException {delegate.write(b,off,len);}
        @Override public void write(String s,int off,int len) throws IOException {delegate.write(s,off,len);}
        @Override public String getEncoding(){return delegate.getEncoding();}
        @Override public void flush() throws IOException {delegate.flush();}
        @Override public void close() throws IOException {delegate.close();}
    }
}
