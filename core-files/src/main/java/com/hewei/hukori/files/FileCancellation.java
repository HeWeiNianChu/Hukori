package com.hewei.hukori.files;

public interface FileCancellation {
    void check();
    long deadlineNanos();
    AutoCloseable onCancel(Runnable action);
    FileCancellation NONE = new FileCancellation() {
        public void check() { if(Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException(); }
        public long deadlineNanos() { return Long.MAX_VALUE; }
        public AutoCloseable onCancel(Runnable action) { return () -> {}; }
    };
}
