package com.hewei.hukori.files;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/** Runtime-generation owner. Launch, IO and retirement waits run outside its management lock. */
public final class FileManager implements AutoCloseable {
    public interface Launcher extends AutoCloseable {
        Process start() throws IOException;
        /** Called once bootstrap handshake has finished (including failure); release owned extraction. */
        default void releaseBootstrap(Process process) throws IOException {}
        default String description() { return "launcher=" + getClass().getName(); }
        @Override default void close() {}
    }
    private final Launcher launcher;
    private final Predicate<String> paths;
    private final long idleMillis;
    private final boolean requireRoot;
    private final AtomicLong ids = new AtomicLong();
    private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1,
            r -> FileWorker.daemon(r, "hukori-file-deadline"));
    private final Set<FileWorker> workers = new HashSet<>();
    private final Set<Thread> launches = new HashSet<>();
    private CompletableFuture<FileWorker> starting;
    private int leases;
    private boolean closed, launcherClosed;
    private final long startupMillis;
    private ScheduledFuture<?> idle;

    public FileManager(Launcher launcher, Predicate<String> paths, boolean requireRoot) { this(launcher, paths, requireRoot, 30000); }
    public FileManager(Launcher launcher, Predicate<String> paths, boolean requireRoot, long idleMillis) {
        this(launcher, paths, requireRoot, idleMillis, 15000);
    }
    FileManager(Launcher launcher, Predicate<String> paths, boolean requireRoot, long idleMillis, long startupMillis) {
        this.launcher = launcher; this.paths = paths; this.requireRoot = requireRoot; this.idleMillis = idleMillis;
        this.startupMillis = startupMillis;
        timers.setRemoveOnCancelPolicy(true);
        timers.setKeepAliveTime(1, TimeUnit.SECONDS); timers.allowCoreThreadTimeOut(true);
    }
    public static boolean managedPath(String path) {
        String p = new File(path).getAbsolutePath();
        return under(p,"/storage") || under(p,"/sdcard") || under(p,"/mnt/sdcard") || under(p,"/mnt/user")
                || under(p,"/mnt/runtime") || under(p,"/mnt/pass_through") || under(p,"/data/media")
                || under(p,"/data/user") || under(p,"/data/user_de") || under(p,"/data/data");
    }
    private static boolean under(String path, String base) { return path.equals(base) || path.startsWith(base + "/"); }
    public boolean manages(File file) { return paths.test(file.getAbsolutePath()); }

    public FileSession open(FileCancellation cancellation) throws IOException { return open(cancellation,false); }
    FileSession openLazy(FileCancellation cancellation) throws IOException { return open(cancellation,true); }
    private FileSession open(FileCancellation cancellation,boolean lazy) throws IOException {
        cancellation.check();
        CompletableFuture<FileWorker> ready;
        synchronized (this) {
            if (closed) throw new IOException("File runtime is closed");
            if (idle != null) { idle.cancel(false); idle = null; }
            if (starting != null && starting.isDone() && !starting.isCompletedExceptionally() && !starting.getNow(null).alive()) starting = null;
            if (starting == null) {
                workers.removeIf(FileWorker::terminated); launches.removeIf(t -> !t.isAlive());
                if (workers.size() + launches.size() >= 4) throw new IOException("Previous native file workers are still retiring");
                starting = new CompletableFuture<>();
                CompletableFuture<FileWorker> target = starting;
                Thread thread = FileWorker.daemon(() -> launch(target), "hukori-file-launch");
                launches.add(thread); thread.start();
            }
            ready = starting; leases++;
        }
        // A cancelled waiter must not cancel startup shared by another script.
        CompletableFuture<FileWorker> wait = new CompletableFuture<>();
        ready.whenComplete((value, error) -> { if (error == null) wait.complete(value); else wait.completeExceptionally(error); });
        AutoCloseable listener = cancellation.onCancel(() -> wait.completeExceptionally(new CancellationException("File startup cancelled")));
        FileWorker worker = null;
        long owner = 0;
        try {
            long remaining = cancellation.deadlineNanos() == Long.MAX_VALUE ? TimeUnit.SECONDS.toNanos(16)
                    : Math.min(TimeUnit.SECONDS.toNanos(16), Math.max(1, cancellation.deadlineNanos() - System.nanoTime()));
            worker = wait.get(remaining, TimeUnit.NANOSECONDS); cancellation.check();
            owner = ids.incrementAndGet();
            if(!lazy)try (FileReply ignored = worker.request(owner, FileWire.BEGIN, out -> {}, cancellation)) {}
            cancellation.check();
            return new FileSession(this, worker, owner, cancellation,!lazy);
        } catch (InterruptedException e) {
            abandon(worker, owner); Thread.currentThread().interrupt(); throw new InterruptedIOException("File startup interrupted");
        } catch (ExecutionException e) {
            abandon(worker, owner);
            Throwable cause = e.getCause();
            if (cause instanceof CancellationException) throw (CancellationException) cause;
            if (cause instanceof IOException) throw (IOException) cause;
            throw new FileStartupException(FileStartupException.Stage.ROOT_LAUNCH, launcher.description() + ": " + cause, cause);
        } catch (TimeoutException e) {
            abandon(worker, owner); cancellation.check();
            throw new FileStartupException(FileStartupException.Stage.STARTUP_TIMEOUT, launcher.description(), e);
        } catch (IOException | RuntimeException e) { abandon(worker, owner); throw e; }
        finally { try { listener.close(); } catch (Exception ignored) {} }
    }
    private void launch(CompletableFuture<FileWorker> target) {
        FileWorker value = null;
        Process process = null;
        Throwable failure = null;
        ScheduledFuture<?> timeout = null;
        java.util.concurrent.atomic.AtomicReference<FileWorker> launched = new java.util.concurrent.atomic.AtomicReference<>();
        FileStartupException.Stage stage = FileStartupException.Stage.ROOT_LAUNCH;
        try {
            final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupMillis);
            timeout = timers.schedule(() -> {
                FileWorker active=launched.get();
                FileStartupException error=active==null
                        ? new FileStartupException(FileStartupException.Stage.STARTUP_TIMEOUT,launcher.description()+": startup deadline expired",null)
                        : active.startupDiagnostic(FileStartupException.Stage.STARTUP_TIMEOUT,
                            new IOException("startup deadline expired"),launcher.description(),"not awaited at deadline");
                if(target.completeExceptionally(error))synchronized (this) { if (starting == target) starting = null; }
            }, startupMillis, TimeUnit.MILLISECONDS);
            process = launcher.start();
            value = new FileWorker(process);
            launched.set(value);
            FileWorker owned = value;
            synchronized (this) { workers.add(value); }
            target.whenComplete((ready, error) -> { if (error != null) owned.close(); });
            synchronized (this) {
                if (closed || starting != target || target.isCompletedExceptionally())
                    throw new FileStartupException(FileStartupException.Stage.RETIRED, "Generation retired during startup", null);
            }
            stage = FileStartupException.Stage.HANDSHAKE;
            try (FileReply hello = value.request(0, FileWire.HELLO, out -> out.writeInt(FileWire.VERSION), new FileCancellation() {
                public void check() {}
                public long deadlineNanos() { return deadline; }
                public AutoCloseable onCancel(Runnable action) { return () -> {}; }
            })) {
                int version = hello.readInt();
                if (version != FileWire.VERSION) throw new IOException("Native file protocol mismatch: " + version);
                int uid = hello.readInt(); long pid = hello.readLong();
                stage = FileStartupException.Stage.ROOT_IDENTITY;
                if (requireRoot && uid != 0) throw new IOException("Worker has uid=" + uid + ", pid=" + pid + "; Root permission was not granted");
            }
        } catch (Throwable error) {
            failure = error instanceof FileStartupException
                    ? new FileStartupException(((FileStartupException)error).stage, launcher.description() + ": " + error.getMessage(), error) : value == null
                    ? new FileStartupException(stage, launcher.description() + ": " + error, error)
                    : value.startupFailure(stage, error, launcher.description());
        } finally {
            if (process != null) try { launcher.releaseBootstrap(process); }
            catch (Exception cleanup) {
                if (failure != null) failure.addSuppressed(cleanup);
                else failure = new FileStartupException(FileStartupException.Stage.IMAGE_PREPARE,
                        launcher.description() + ": bootstrap cleanup failed", cleanup);
            }
            if (timeout != null) timeout.cancel(false);
        }
        if (failure == null) {
            synchronized (this) {
                if (closed || starting != target) failure = new FileStartupException(FileStartupException.Stage.RETIRED,
                        launcher.description() + ": generation retired before startup publication", null);
            }
        }
        if (failure == null && target.complete(value)) return;
        if (value != null) value.close(); else if (process != null) process.destroy();
        if (failure != null) target.completeExceptionally(failure);
        synchronized (this) { if (starting == target) starting = null; }
    }
    private void abandon(FileWorker worker, long owner) {
        // BEGIN may have succeeded even when its acknowledgement was cancelled. FIFO CANCEL cleans it.
        if (worker != null && owner != 0) retireOwner(worker, owner); else release();
    }
    void retireOwner(FileWorker worker, long owner) {
        CompletableFuture<FileReply> cleanup = worker.send(owner, FileWire.CANCEL, out -> {});
        ScheduledFuture<?> timeout;
        try { timeout = timers.schedule(worker::close, 5, TimeUnit.SECONDS); }
        catch (RejectedExecutionException e) { timeout = null; worker.close(); }
        ScheduledFuture<?> scheduled = timeout;
        cleanup.whenComplete((reply, error) -> {
            if (reply != null) reply.close();
            if (scheduled != null) scheduled.cancel(false);
            if (error != null && !(error instanceof FileWire.FileError && ((FileWire.FileError) error).errno == 9)) worker.close();
            release();
        });
    }
    void release() {
        synchronized (this) {
            if (leases > 0) leases--;
            if (leases != 0 || closed) return;
            if (idle != null) idle.cancel(false);
            idle = timers.schedule(this::retireIdle, idleMillis, TimeUnit.MILLISECONDS);
        }
    }
    private void retireIdle() {
        CompletableFuture<FileWorker> old;
        synchronized (this) { if (leases != 0 || closed) return; old = starting; starting = null; idle = null; }
        if (old != null) old.thenAccept(FileWorker::close);
    }
    @Override public void close() {
        List<FileWorker> owned; CompletableFuture<FileWorker> old;
        synchronized (this) {
            if (closed) return;
            closed = true; old = starting; starting = null; owned = new ArrayList<>(workers);
            if (idle != null) idle.cancel(false);
        }
        timers.shutdownNow(); owned.forEach(FileWorker::close);
        if (old != null) {
            old.thenAccept(FileWorker::close);
            old.completeExceptionally(new FileStartupException(FileStartupException.Stage.RETIRED, launcher.description(), null));
        }
    }
    public boolean awaitClosed(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, timeoutMillis));
        List<Thread> threads;
        synchronized (this) { if (!closed) return false; threads = new ArrayList<>(launches); }
        for (Thread t : threads) {
            if (t == Thread.currentThread()) return false;
            TimeUnit.NANOSECONDS.timedJoin(t, Math.max(0, deadline - System.nanoTime()));
            if (t.isAlive()) return false;
        }
        List<FileWorker> owned;
        synchronized (this) { owned = new ArrayList<>(workers); }
        for (FileWorker worker : owned) if (!worker.awaitClosed(TimeUnit.NANOSECONDS.toMillis(Math.max(0, deadline - System.nanoTime())))) return false;
        boolean done = timers.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        if(done) {
            synchronized(this){workers.clear();launches.clear();if(launcherClosed)return true;}
            launcher.close();
            synchronized(this){launcherClosed=true;}
        }
        return done;
    }
}
