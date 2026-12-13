package com.hewei.hukori.sql;

public interface SqlCancellation {
  void check();
  long deadlineNanos();
  AutoCloseable onCancel(Runnable callback);
}
