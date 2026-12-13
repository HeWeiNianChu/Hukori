package com.hewei.hukori.files;

import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** One owned child and private inherited pipes. No public listener or PID-based cleanup. */
final class FileWorker implements AutoCloseable {
    final Process process;
    private final DataInputStream input;
    private final OutputStream output;
    private final ConcurrentHashMap<Long, Pending> pending = new ConcurrentHashMap<>();
    private final Semaphore requests = new Semaphore(64), retirements = new Semaphore(64);
    private static final byte[] EMPTY_PAYLOAD=new byte[0];
    private static final int SMALL_FRAME=256, CACHED_FRAMES=16, POOL_BYTES=SMALL_FRAME*CACHED_FRAMES;
    // The cache is charged even when empty; in-flight and retained byte arrays stay below 8 MiB.
    private final Semaphore bytes = new Semaphore(FileWire.IN_FLIGHT_BYTES-POOL_BYTES);
    private final ArrayBlockingQueue<Frame> frames = new ArrayBlockingQueue<>(CACHED_FRAMES);
    private static final int TRANSFER_CACHE_BYTES=2*(FileWire.CHUNK+64);
    // Retained arrays remain charged to bytes. A new reservation can evict them, so
    // reuse does not reduce the number of live requests the 8 MiB budget admits.
    private final Object transferCache=new Object();
    private final java.util.ArrayDeque<Frame> transferFrames=new java.util.ArrayDeque<>();
    private final java.util.ArrayDeque<byte[]> transferReplies=new java.util.ArrayDeque<>();
    private int cachedTransferBytes;
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), r -> daemon(r, "hukori-file-send"));
    private final ByteArrayOutputStream errors = new ByteArrayOutputStream();
    private final Thread reader, errorReader;
    private volatile Thread retirement;
    private final CountDownLatch retired = new CountDownLatch(1), errorsEnded = new CountDownLatch(1);

    private final class Pending {
        final CompletableFuture<FileReply> result = new CompletableFuture<>();
        final Semaphore slots;
        final int charge, replyLimit;
        final AtomicInteger users = new AtomicInteger(2); // writer and reply consumer
        final AtomicBoolean sent = new AtomicBoolean(), received = new AtomicBoolean();
        Pending(Semaphore slots, int charge, int replyLimit) { this.slots=slots; this.charge=charge; this.replyLimit=replyLimit; }
        void sent() { if (sent.compareAndSet(false,true)) release(); }
        void received() { if (received.compareAndSet(false,true)) { slots.release(); release(); } }
        private void release() { if (users.decrementAndGet()==0 && charge!=0) bytes.release(charge); }
    }
    /** One allocation, including the length prefix; no toByteArray copy and no unbounded growth. */
    private static final class Frame extends ByteArrayOutputStream {
        private int limit;
        Frame(int capacity) { super(capacity > FileWire.DEFAULT_REQUEST+4 ? capacity : SMALL_FRAME);limit=capacity; }
        void prepare(int capacity) { reset();limit=capacity; }
        boolean small() { return buf.length==SMALL_FRAME; }
        int capacity() { return buf.length; }
        private void room(int n) {
            if(n<0 || n>limit-count)throw new IllegalArgumentException("File request exceeds reserved bytes");
            if(count+n>buf.length)buf=java.util.Arrays.copyOf(buf,Math.min(limit,Math.max(buf.length*2,count+n)));
        }
        @Override public synchronized void write(int b) { room(1);buf[count++]=(byte)b; }
        @Override public synchronized void write(byte[] b,int off,int len) {
            if(off<0 || len<0 || off>b.length-len)throw new IndexOutOfBoundsException();
            room(len);System.arraycopy(b,off,buf,count,len);count+=len;
        }
        void prefix() { int n=count-4;for(int i=0;i<4;i++)buf[i]=(byte)(n >>> (24-i*8)); }
    }
    private final class Write implements Runnable {
        private Frame frame;
        private final Pending call;
        Write(Frame frame,Pending call) { this.frame=frame;this.call=call; }
        public void run() {
            try { if(!closed.get()) { frame.writeTo(output);output.flush(); } }
            catch(IOException e) { fail(e); }
            finally { discard(); }
        }
        void discard() { Frame owned=frame;frame=null;if(owned!=null)recycle(owned);call.sent(); }
    }
    private Frame frame(int capacity) {
        Frame result=null;
        // Path/control requests usually fit the small frame. Do not scan the
        // transfer cache before a ready small frame; exact-size writes still reuse it.
        if(capacity==FileWire.DEFAULT_REQUEST+4) {
            result=frames.poll();
            if(result!=null){result.prepare(capacity);return result;}
        }
        if(capacity>SMALL_FRAME)synchronized(transferCache) {
            java.util.Iterator<Frame> values=transferFrames.iterator();
            while(values.hasNext()) { Frame value=values.next();if(value.capacity()==capacity) {
                values.remove();cachedTransferBytes-=capacity;bytes.release(capacity);result=value;break;
            }}
        }
        if(result==null && capacity<=FileWire.DEFAULT_REQUEST+4)result=frames.poll();
        if(result==null)return new Frame(capacity);
        result.prepare(capacity);return result;
    }
    private void recycle(Frame value) {
        if(value.small()&&!closed.get()) {
            value.reset();frames.offer(value);
            // close may clear the cache between the first check and offer.
            if(closed.get())frames.clear();
        } else if(value.capacity()>SMALL_FRAME)synchronized(transferCache) {
            if(retain(value.capacity())) { value.reset();transferFrames.add(value); }
        }
    }
    private boolean retain(int size) {
        if(closed.get() || size>TRANSFER_CACHE_BYTES)return false;
        while(size>TRANSFER_CACHE_BYTES-cachedTransferBytes || transferFrames.size()+transferReplies.size()>=16) {
            int released=!transferFrames.isEmpty()?transferFrames.removeFirst().capacity():transferReplies.removeFirst().length;
            cachedTransferBytes-=released;bytes.release(released);
        }
        if(!bytes.tryAcquire(size))return false;
        cachedTransferBytes+=size;return true;
    }
    private byte[] payload(int size) {
        if(size==0)return EMPTY_PAYLOAD;
        if(size>=4096)synchronized(transferCache) {
            java.util.Iterator<byte[]> values=transferReplies.iterator();
            while(values.hasNext()) { byte[] value=values.next();if(value.length==size) {
                values.remove();cachedTransferBytes-=size;bytes.release(size);return value;
            }}
        }
        return new byte[size];
    }
    private void recycle(byte[] value) {
        if(value.length>=4096)synchronized(transferCache) { if(retain(value.length))transferReplies.add(value); }
    }
    private void trimTransfers() {
        synchronized(transferCache) {
            transferFrames.clear();transferReplies.clear();bytes.release(cachedTransferBytes);cachedTransferBytes=0;
        }
    }
    private boolean reserve(int charge) {
        if(bytes.tryAcquire(charge))return true;
        trimTransfers();return bytes.tryAcquire(charge);
    }
    static Thread daemon(Runnable action, String name) {
        Thread t = new Thread(action, name); t.setDaemon(true); return t;
    }
    FileWorker(Process process) {
        this.process = process;
        input = new DataInputStream(new BufferedInputStream(process.getInputStream()));
        output = new BufferedOutputStream(process.getOutputStream());
        reader = daemon(this::read, "hukori-file-replies");
        errorReader = daemon(this::readErrors, "hukori-file-errors");
        reader.start(); errorReader.start();
    }
    boolean alive() { return !closed.get(); }
    boolean terminated() { return retired.getCount() == 0 && !process.isAlive() && !reader.isAlive()
            && !errorReader.isAlive() && writer.isTerminated() && (retirement == null || !retirement.isAlive()); }
    int reservedBytes() { return FileWire.IN_FLIGHT_BYTES-POOL_BYTES-bytes.availablePermits(); }

    CompletableFuture<FileReply> send(long owner, int op, FileWire.Encoder body) {
        return send(owner,op,body,op==FileWire.CANCEL ? 20 : FileWire.DEFAULT_REQUEST,FileWire.replyLimit(op));
    }
    private CompletableFuture<FileReply> send(long owner,int op,FileWire.Encoder body,int requestSize,int replySize) {
        try { return submit(owner,op,body,requestSize,replySize); }
        catch(Exception error) { CompletableFuture<FileReply> failed=new CompletableFuture<>();failed.completeExceptionally(error);return failed; }
    }
    /** Enqueue only: owner admission/retirement can serialize submission without waiting for I/O. */
    CompletableFuture<FileReply> submit(long owner,int op,FileWire.Encoder body,int requestSize,int replySize) throws IOException {
        boolean cleanup = op==FileWire.CANCEL;
        Semaphore slots = cleanup ? retirements : requests;
        replySize=Math.max(4104,replySize); // bounded errno text can replace any successful reply
        // Small encodings can grow once; reserve both old and new arrays during that copy.
        int requestCharge=requestSize<=FileWire.DEFAULT_REQUEST ? Math.max(SMALL_FRAME,2*(requestSize+4)) : requestSize+4;
        int charge=cleanup ? 0 : requestCharge+replySize+12;
        if(closed.get() || !slots.tryAcquire())
            throw new IOException("Native file worker disconnected or request budget exceeded");
        if(charge>FileWire.IN_FLIGHT_BYTES-POOL_BYTES || !reserve(charge)) {
            slots.release();throw new IOException("Native file transfer exceeds the 8 MiB in-flight budget");
        }
        Pending call=new Pending(slots,charge,replySize);
        long id=sequence.incrementAndGet();boolean published=false;Frame frame=null;
        try {
            frame=frame(requestSize+4);DataOutputStream encoder=new DataOutputStream(frame);
            encoder.writeInt(0);encoder.writeLong(id);encoder.writeLong(owner);encoder.writeInt(op);body.write(encoder);frame.prefix();
            pending.put(id,call);published=true;
            if(closed.get())throw new IOException("Native file worker disconnected");
            writer.execute(new Write(frame,call));
        } catch(Exception error) {
            if(!published || pending.remove(id,call))call.received();
            if(frame!=null)recycle(frame);
            call.sent();
            if(error instanceof IOException)throw (IOException)error;
            if(error instanceof RuntimeException)throw (RuntimeException)error;
            throw new IOException(error);
        }
        return call.result;
    }
    FileReply request(long owner,int op,FileWire.Encoder body,FileCancellation cancellation) throws IOException {
        return request(owner,op,body,cancellation,FileWire.DEFAULT_REQUEST,FileWire.replyLimit(op));
    }
    FileReply request(long owner,int op,FileWire.Encoder body,FileCancellation cancellation,int requestSize,int replySize) throws IOException {
        cancellation.check();
        return await(submit(owner,op,body,requestSize,replySize),cancellation);
    }
    FileReply await(CompletableFuture<FileReply> future,FileCancellation cancellation) throws IOException {
        AutoCloseable listener=cancellation.onCancel(() -> future.completeExceptionally(
                new CancellationException("File operation cancelled; submitted writes may have completed")));
        FileReply result=null;boolean delivered=false;
        try {
            long remaining=cancellation.deadlineNanos()==Long.MAX_VALUE ? TimeUnit.SECONDS.toNanos(30)
                    : Math.min(TimeUnit.SECONDS.toNanos(30),cancellation.deadlineNanos()-System.nanoTime());
            if(remaining<=0) { cancellation.check();throw new InterruptedIOException("File operation deadline expired"); }
            result=future.get(remaining,TimeUnit.NANOSECONDS);
            cancellation.check();delivered=true;return result;
        } catch(InterruptedException e) {
            Thread.currentThread().interrupt();throw new InterruptedIOException("File request interrupted; result unknown");
        } catch(TimeoutException e) {
            throw new InterruptedIOException("File operation timed out; result unknown, not retried");
        } catch(ExecutionException e) {
            Throwable cause=e.getCause();
            if(cause instanceof IOException)throw (IOException)cause;
            if(cause instanceof RuntimeException)throw (RuntimeException)cause;
            throw new IOException(cause);
        } finally {
            // On timeout/interruption a late reply must still be consumed and release its reservation.
            if(!delivered)future.whenComplete((reply,error)->{if(reply!=null)reply.close();});
            try { listener.close(); } catch(Exception ignored) { }
        }
    }
    private void read() {
        try {
            while(true) {
                int n=input.readInt();if(n<12 || n>FileWire.MAX_FRAME)throw new IOException("Invalid file reply size");
                long id=input.readLong();int errno=input.readInt();
                Pending call=pending.get(id);
                if(call==null)throw new IOException("Unexpected native file reply");
                if(n-12>call.replyLimit)throw new IOException("Native file reply exceeds reserved bytes");
                byte[] payload=payload(n-12);input.readFully(payload);
                if(!pending.remove(id,call)){recycle(payload);continue;}
                FileReply reply=new FileReply(payload,()->{recycle(payload);call.received();});
                if(errno==0) { if(!call.result.complete(reply))reply.close(); }
                else try(reply) { call.result.completeExceptionally(new FileWire.FileError(errno,
                        reply.available()==0 ? "Native file operation failed" : FileWire.string(reply))); }
                catch(IOException malformed) { call.result.completeExceptionally(malformed);throw malformed; }
            }
        } catch(IOException e) { fail(new IOException("Native file worker unavailable; submitted results are not replayed",e)); }
    }
    private void readErrors() {
        try(InputStream in=process.getErrorStream()) {
            byte[] b=new byte[512];int n;
            while((n=in.read(b))!=-1)synchronized(errors) { if(errors.size()<4096)errors.write(b,0,Math.min(n,4096-errors.size())); }
        } catch(IOException ignored) { }
        finally { errorsEnded.countDown(); }
    }
    FileStartupException startupFailure(FileStartupException.Stage stage,Throwable cause,String identity) {
        String exit="running";
        try {
            // Wait on actual exit/EOF, never poll; a late su diagnostic must not lose to EPIPE.
            if(process.waitFor(750,TimeUnit.MILLISECONDS)) { exit=Integer.toString(process.exitValue());errorsEnded.await(250,TimeUnit.MILLISECONDS); }
        } catch(InterruptedException e) { Thread.currentThread().interrupt(); }
        return startupDiagnostic(stage,cause,identity,exit);
    }
    FileStartupException startupDiagnostic(FileStartupException.Stage stage,Throwable cause,String identity,String exit) {
        String stderr;synchronized(errors) { stderr=new String(errors.toByteArray(),java.nio.charset.StandardCharsets.UTF_8).trim(); }
        return new FileStartupException(stage,identity+", exit="+exit+", cause="+cause
                +(stderr.isEmpty()?"":", stderr="+stderr),cause);
    }
    private void fail(IOException error) { finishPending(error);close(); }
    private void finishPending(IOException error) {
        pending.forEach((id,call)->{if(pending.remove(id,call)){call.received();call.result.completeExceptionally(error);}});
    }
    @Override public void close() {
        if(!closed.compareAndSet(false,true))return;
        finishPending(new IOException("Native file connection closed; submitted writes may have completed"));
        for(Runnable task:writer.shutdownNow())((Write)task).discard();
        frames.clear();trimTransfers();
        retirement=daemon(()->{
            try {
                if(!writer.awaitTermination(2,TimeUnit.SECONDS))process.destroy();
                try { process.getOutputStream().close(); } catch(IOException ignored) { }
                if(!process.waitFor(5,TimeUnit.SECONDS)) { process.destroy();process.waitFor(2,TimeUnit.SECONDS); }
                if(!process.isAlive()) {
                    reader.join(1000);errorReader.join(1000);input.close();process.getErrorStream().close();
                }
            } catch(IOException ignored) { process.destroy(); }
            catch(InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { retired.countDown(); }
        },"hukori-file-retire");retirement.start();
    }
    boolean awaitClosed(long timeoutMillis) throws InterruptedException {
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.max(0,timeoutMillis));
        if(!retired.await(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS))return false;
        Thread t=retirement;
        if(t!=null && t!=Thread.currentThread())TimeUnit.NANOSECONDS.timedJoin(t,Math.max(0,deadline-System.nanoTime()));
        return terminated();
    }
}
