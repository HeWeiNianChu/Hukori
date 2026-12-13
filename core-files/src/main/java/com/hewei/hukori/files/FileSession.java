package com.hewei.hukori.files;

import java.io.*;
import java.util.*;
import static com.hewei.hukori.files.FileWire.*;

/** All native handles are owned by one script execution, including its Java stream wrappers. */
public final class FileSession implements AutoCloseable {
    private static final class Connection {
        final FileManager manager;final FileWorker worker;final long owner;final FileCancellation cancellation;
        boolean begun;
        Connection(FileManager manager,FileWorker worker,long owner,FileCancellation cancellation,boolean begun){
            this.manager=manager;this.worker=worker;this.owner=owner;this.cancellation=cancellation;this.begun=begun;
        }
    }
    private final java.util.concurrent.atomic.AtomicReference<Connection> connection;
    private volatile AutoCloseable cancelRegistration;
    FileSession(FileManager manager,FileWorker worker,long owner,FileCancellation cancellation,boolean begun) {
        connection=new java.util.concurrent.atomic.AtomicReference<>(new Connection(manager,worker,owner,cancellation,begun));
        cancelRegistration=cancellation.onCancel(this::close);
        if(connection.get()==null)unregister();
    }
    private void unregister(){AutoCloseable listener=cancelRegistration;cancelRegistration=null;if(listener!=null)try{listener.close();}catch(Exception ignored){}}
    private Connection requireConnection() throws IOException {
        Connection current=connection.get();
        if(current==null)throw new IOException("File handle belongs to a finished script execution");
        return current;
    }
    private interface Decoder<T> { T read(DataInputStream reply) throws IOException; }
    private <T> T call(int operation, Encoder body, Decoder<T> decode) throws IOException {
        return call(operation,body,DEFAULT_REQUEST,replyLimit(operation),decode);
    }
    private <T> T call(int operation, Encoder body, int requestBytes, int replyBytes, Decoder<T> decode) throws IOException {
        try {
            Connection current;java.util.concurrent.CompletableFuture<FileReply> future;
            // Serialize publication only, including close. Never wait for a reply under this lock.
            synchronized(this) {
                current=requireConnection();current.cancellation.check();
                future=current.worker.submit(current.owner,operation|(current.begun?0:BEGIN_WITH),body,requestBytes,replyBytes);
                current.begun=true;
            }
            try(FileReply reply=current.worker.await(future,current.cancellation)) { return decode.read(reply); }
            catch(FileError error) {
                if(error.errno!=BEGIN_REJECTED)throw error;
                // Admission itself was refused, unlike an operation failure after BEGIN.
                // Only a later explicit call may try again; never replay this operation.
                synchronized(this) { if(connection.get()==current)current.begun=false; }
                throw new FileError(16,"Native file owner budget exceeded");
            }
        } catch(InterruptedIOException|java.util.concurrent.CancellationException e) { close();throw e; }
    }
    private void call(int operation,Encoder body) throws IOException { call(operation,body,r->null); }
    private <T> T path(int op,File file,Decoder<T> decode) throws IOException {return call(op,out->string(out,file.getAbsolutePath()),decode);}
    private void path(int op,File file) throws IOException {path(op,file,r->null);}
    public long[] stat(File file) throws IOException {
        try {return path(STAT,file,r->new long[]{Integer.toUnsignedLong(r.readInt()),r.readLong(),r.readLong()});}
        catch(FileError e){if(e.errno==2||e.errno==20||e.errno==13)return new long[]{0,0,0};throw e;}
    }
    public boolean access(File file,int mode) throws IOException {return call(ACCESS,out->{string(out,file.getAbsolutePath());out.writeInt(mode);},r->r.readInt()!=0);}
    public String[] list(File directory) throws IOException {
        List<String> names=new ArrayList<>();int[] bytes={0};long[] handle={0};
        Decoder<Boolean> page=r->{
            handle[0]=r.readLong();int n=r.readInt(),eof=r.readInt();
            if(n<0||n>128||(eof!=0&&eof!=1)||(eof==1&&handle[0]!=0)||(eof==0&&handle[0]<=0))
                throw new IOException("Invalid file listing page");
            for(int i=0;i<n;i++){String name=string(r);bytes[0]+=name.length()*2+40;
                if(bytes[0]>8*1024*1024)throw new IOException("Directory listing exceeds the 8 MiB result budget; result was not truncated");
                names.add(name);
            }
            return eof!=0;
        };
        try {
            boolean done;
            try{done=path(LIST_OPEN,directory,page);}catch(FileError e){if(e.errno==2||e.errno==20||e.errno==13)return null;throw e;}
            while(!done){requireConnection().cancellation.check();long current=handle[0];done=call(LIST_NEXT,out->out.writeLong(current),page);}
            return names.toArray(new String[0]);
        }finally{if(handle[0]!=0)closeHandle(handle[0]);}
    }
    public long open(File file,boolean write,boolean append) throws IOException {
        try{return call(OPEN,out->{string(out,file.getAbsolutePath());out.writeInt(write?(append?2:1):0);},DataInputStream::readLong);}
        catch(FileError e){FileNotFoundException failure=new FileNotFoundException(file+": "+e.getMessage());failure.initCause(e);throw failure;}
    }
    public int read(long handle,byte[] bytes,int offset,int length) throws IOException {
        Objects.checkFromIndexSize(offset,length,bytes.length);if(length==0)return 0;
        int amount=Math.min(length,CHUNK);
        return call(READ,out->{out.writeLong(handle);out.writeInt(amount);},32,amount+4,r->{
            int n=r.readInt();if(n < -1||n>amount)throw new IOException("Invalid read response");if(n>0)r.readFully(bytes,offset,n);return n;
        });
    }
    public void write(long handle,byte[] bytes,int offset,int length) throws IOException {
        Objects.checkFromIndexSize(offset,length,bytes.length);
        for(int at=0;at<length;){final int start=offset+at,amount=Math.min(CHUNK,length-at);
            int n=call(WRITE,out->{out.writeLong(handle);out.writeInt(amount);out.write(bytes,start,amount);},32+amount,4,DataInputStream::readInt);
            if(n!=amount)throw new IOException("Short file write; not retried");at+=amount;
        }
    }
    /** Same execution, bounded work per request; failures after submission are never replayed. */
    long copy(long input,long output) throws IOException {
        long n=call(COPY,out->{out.writeLong(input);out.writeLong(output);out.writeInt(COPY_BYTES);},DataInputStream::readLong);
        if(n<0 || n>COPY_BYTES)throw new IOException("Invalid native copy count");return n;
    }
    public long skip(long handle,long count) throws IOException {
        if(count<=0)return 0;
        long before=call(SEEK,out->{out.writeLong(handle);out.writeLong(0);},DataInputStream::readLong);
        long after=call(SEEK,out->{out.writeLong(handle);out.writeLong(count);},DataInputStream::readLong);return after-before;
    }
    public int available(long handle) throws IOException {return (int)Math.min(Integer.MAX_VALUE,call(AVAILABLE,out->out.writeLong(handle),DataInputStream::readLong));}
    public void closeHandle(long handle) throws IOException {if(connection.get()!=null)call(CLOSE,out->out.writeLong(handle));}
    public boolean create(File file) throws IOException {try{path(CREATE,file);return true;}catch(FileError e){if(e.errno==17)return false;throw e;}}
    public boolean mkdir(File file) throws IOException {return boolPath(MKDIR,file);}
    public boolean mkdirs(File file) throws IOException {
        if(mkdir(file))return true;if(stat(file)[0]!=0)return false;
        File parent=file.getAbsoluteFile().getParentFile();return parent!=null&&(mkdirs(parent)||(stat(parent)[0]&0170000)==0040000)&&mkdir(file);
    }
    public boolean delete(File file) throws IOException {return boolPath(REMOVE,file);}
    private boolean boolPath(int op,File file) throws IOException {try{path(op,file);return true;}catch(FileError e){return false;}}
    public boolean rename(File from,File to) throws IOException {Objects.requireNonNull(to);try{call(RENAME,out->{string(out,from.getAbsolutePath());string(out,to.getAbsolutePath());});return true;}catch(FileError e){return false;}}
    public boolean chmod(File file,int bits,boolean set) throws IOException {try{call(CHMOD,out->{string(out,file.getAbsolutePath());out.writeInt(bits);out.writeInt(set?1:0);});return true;}catch(FileError e){return false;}}
    public boolean mtime(File file,long value) throws IOException {if(value<0)throw new IllegalArgumentException("Negative time");try{call(MTIME,out->{string(out,file.getAbsolutePath());out.writeLong(value);});return true;}catch(FileError e){return false;}}
    public long space(File file,int part) throws IOException {try{return path(SPACE,file,r->{long v=0;for(int i=0;i<=part;i++)v=r.readLong();return v;});}catch(FileError e){return 0;}}
    public String canonical(File file) throws IOException {return path(REALPATH,file,FileWire::string);}
    @Override public void close(){
        Connection current;
        synchronized(this) {
            current=connection.getAndSet(null);if(current==null)return;
            // FIFO retirement cannot overtake a lazy first operation or resurrect a closed owner.
            if(current.begun)current.manager.retireOwner(current.worker,current.owner);
            else current.manager.release();
        }
        unregister();
    }
}
