package com.hewei.hukori.files;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** One generation's independent, bounded inotify stream. Never shares file request lanes. */
public final class FileWatchSession implements AutoCloseable {
    public static final int VERSION = 1;
    public static final class Watch {
        public final String path;
        public final boolean directory, recursive;
        public Watch(String path, boolean directory, boolean recursive) {
            if(path == null || !path.startsWith("/") || path.equals("/") || path.indexOf('\0') >= 0)
                throw new IllegalArgumentException("Invalid watch path");
            this.path=path;this.directory=directory;this.recursive=directory && recursive;
        }
    }
    public static final class Event {
        public final int index, kind, proof;
        public final long cookie;
        public final boolean directory;
        public final String path, oldPath, newPath;
        private Event(DataInputStream in, int count) throws IOException {
            index=in.readInt();kind=in.readInt();int dir=in.readInt();proof=in.readInt();cookie=Integer.toUnsignedLong(in.readInt());
            path=FileWire.string(in);oldPath=FileWire.string(in);newPath=FileWire.string(in);directory=dir==1;
            if(index<0 || index>=count || kind<1 || kind>5 || dir<0 || dir>1 || proof<0 || proof>3 || !path.startsWith("/"))
                throw new IOException("Invalid file watch event");
        }
    }
    /** The caller must retain and retire this owner if cleanup could not finish. */
    public static final class StartupException extends IOException {
        private final FileWatchSession retained;
        StartupException(Throwable cause, FileWatchSession retained) {
            super("File watch startup failed: " + cause.getMessage(), cause);
            this.retained = retained;
        }
        public FileWatchSession retainedSession() { return retained; }
    }
    private final FileManager.Launcher launcher;
    private final Process process;
    private final Thread reader, errors;
    private final AtomicBoolean closed=new AtomicBoolean();
    private final CompletableFuture<Void> ready=new CompletableFuture<>();
    private final CountDownLatch activated=new CountDownLatch(1);
    private final StringBuilder stderr=new StringBuilder();
    private volatile Consumer<Event> events;
    private volatile Consumer<String> problem;
    private boolean launcherClosed;

    public static FileWatchSession open(FileManager.Launcher launcher, List<Watch> watches, boolean requireRoot,
            Consumer<Event> events, Consumer<String> problem) throws IOException {
        if(watches.isEmpty() || watches.size()>128)throw new IOException("Watch subscription budget exceeded");
        Process process=null;FileWatchSession session=null;
        try {
            process=launcher.start();session=new FileWatchSession(launcher,process,watches.size(),requireRoot,events,problem);
            session.errors.start();session.reader.start();
            final FileWatchSession owned=session;
            ScheduledExecutorService deadline=Executors.newSingleThreadScheduledExecutor(r -> FileWorker.daemon(r,"hukori-watch-startup-deadline"));
            AtomicBoolean startupResolved=new AtomicBoolean();
            ScheduledFuture<?> timeout=deadline.schedule(() -> {
                if(startupResolved.compareAndSet(false,true)) {
                    owned.ready.completeExceptionally(new IOException("File watch startup timed out"));
                    owned.process.destroy();
                }
            },15,TimeUnit.SECONDS);
            try {
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();DataOutputStream body=new DataOutputStream(bytes);
                body.writeInt(0x48574653);body.writeInt(VERSION);body.writeInt(watches.size());
                for(Watch watch:watches){FileWire.string(body,watch.path);body.writeInt((watch.directory?1:0)|(watch.recursive?2:0));}
                DataOutputStream output=new DataOutputStream(process.getOutputStream());
                output.writeInt(bytes.size());bytes.writeTo(output);output.flush();
                session.ready.get(16,TimeUnit.SECONDS);
                launcher.releaseBootstrap(process);
                // Readiness is provisional: the deadline also covers bootstrap handoff.
                // Only one of timeout and successful publication may own this decision.
                if(!startupResolved.compareAndSet(false,true))throw new IOException("File watch startup timed out");
                session.activated.countDown();
                return session;
            } finally {startupResolved.set(true);timeout.cancel(false);deadline.shutdown();}
        } catch(Throwable error) {
            boolean interrupted = Thread.interrupted() || error instanceof InterruptedException;
            FileWatchSession retained = null;
            if(session!=null) {
                try { session.close(); } catch(Throwable cleanup) { error.addSuppressed(cleanup); retained=session; }
            } else {
                // Before construction the launcher owns bootstrap cleanup; start() must not return
                // an unowned process on failure. Construction itself performs no blocking I/O.
                if(process!=null) {
                    process.destroy();
                    try { if(!process.waitFor(3,TimeUnit.SECONDS))process.destroyForcibly(); }
                    catch(InterruptedException cleanup) { interrupted=true;error.addSuppressed(cleanup); }
                }
                try { launcher.close(); } catch(Throwable cleanup) { error.addSuppressed(cleanup); }
            }
            if(interrupted)Thread.currentThread().interrupt();
            throw new StartupException(error,retained);
        }
    }

    private FileWatchSession(FileManager.Launcher launcher, Process process, int count, boolean root,
            Consumer<Event> events, Consumer<String> problem) {
        this.launcher=launcher;this.process=process;this.events=events;this.problem=problem;
        errors=FileWorker.daemon(() -> {
            try(InputStream input=process.getErrorStream()){
                byte[] b=new byte[512];int n;while((n=input.read(b))>=0) synchronized(stderr){if(stderr.length()<4096)stderr.append(new String(b,0,Math.min(n,4096-stderr.length()),java.nio.charset.StandardCharsets.UTF_8));}
            }catch(IOException ignored){}
        },"hukori-watch-errors");
        reader=FileWorker.daemon(() -> read(count,root),"hukori-watch-events");
        Thread.UncaughtExceptionHandler local=(thread,error)->{
            ready.completeExceptionally(error);this.events=null;this.problem=null;process.destroy();
        };
        reader.setUncaughtExceptionHandler(local);errors.setUncaughtExceptionHandler(local);
    }
    private void read(int count,boolean root) {
        boolean hello=false, started=false;
        try(DataInputStream input=new DataInputStream(new BufferedInputStream(process.getInputStream()))) {
            while(!closed.get()) {
                int size=input.readInt();if(size<4 || size>16440)throw new IOException("File watch frame budget exceeded");
                byte[] bytes=new byte[size];input.readFully(bytes);DataInputStream frame=new DataInputStream(new ByteArrayInputStream(bytes));
                int type=frame.readInt();Event pending=null;boolean becameReady=false;
                if(type==1) {
                    if(hello || frame.readInt()!=VERSION || frame.readInt()<=0 || root && frame.readInt()!=0)throw new IOException("File watch identity mismatch");
                    if(!root)frame.readInt();hello=true;
                } else if(type==2) {
                    if(!hello || started || !FileWire.string(frame).isEmpty())throw new IOException("File watch readiness mismatch");
                    started=true;becameReady=true;
                } else if(type==3) {
                    if(!started)throw new IOException("Event before subscription readiness");
                    pending=new Event(frame,count);
                } else throw new IOException("Unknown file watch frame");
                if(frame.available()!=0)throw new IOException("Trailing file watch frame data");
                if(becameReady){
                    ready.complete(null);
                    // Native readiness is provisional until bootstrap ownership is released.
                    // Buffer in the bounded native pipe while the caller finishes startup.
                    activated.await();
                }
                Consumer<Event> target=events;
                if(pending!=null && !closed.get() && target!=null)target.accept(pending);
            }
        } catch(Throwable error) {
            ready.completeExceptionally(error);
            if(!closed.get()) {
                Consumer<String> target=problem;
                String detail; synchronized(stderr){detail=stderr.toString();}
                if(target!=null)try { target.accept("文件监听中断："+error.getMessage()+(detail.isEmpty()?"":" / "+detail)); } catch(Throwable ignored) { /* observers cannot escape owned reader */ }
            }
        } finally { process.destroy();events=null;problem=null; }
    }
    public boolean isAlive(){return !closed.get() && process.isAlive() && reader.isAlive();}
    public boolean isTerminated(){return !process.isAlive() && !reader.isAlive() && !errors.isAlive();}
    @Override public synchronized void close() throws IOException {
        closed.set(true);events=null;problem=null;ready.completeExceptionally(new IOException("File watch closed"));activated.countDown();
        try { process.getOutputStream().close(); } catch(IOException ignored) { }
        try {
            if(!process.waitFor(3,TimeUnit.SECONDS)){
                process.destroy();
                if(!process.waitFor(2,TimeUnit.SECONDS)){
                    process.destroyForcibly();if(!process.waitFor(2,TimeUnit.SECONDS))throw new IOException("File watch process has not exited");
                }
            }
            if(Thread.currentThread()!=reader)reader.join(2000);
            if(Thread.currentThread()!=errors)errors.join(2000);
            if(!isTerminated())throw new IOException("File watch threads have not exited");
        } catch(InterruptedException error){Thread.currentThread().interrupt();throw new InterruptedIOException("File watch retirement interrupted");}
        launcher.releaseBootstrap(process);
        if(!launcherClosed){launcher.close();launcherClosed=true;}
    }
}
