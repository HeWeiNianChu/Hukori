package com.hewei.hukori.sql;

/**
 * Fixed, reviewed root-worker entry. Keys and SQL are only read from the
 * framed pipe.
 */
public final class SqlWorkerMain {
  public static void main(String[] args) {
    Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
      System.err.println("hukori-sql worker failed: " +
                         error.getClass().getSimpleName());
      System.exit(1);
    });
    try {
      if (args.length != 1)
        throw new IllegalArgumentException("Native directory required");
      SqlNative.load(args[0]);
      new SqlWorker(System.in, System.out).run();
    } catch (Throwable error) {
      System.err.println("hukori-sql startup failed: " +
                         error.getClass().getSimpleName());
      System.exit(1);
    }
  }
}
