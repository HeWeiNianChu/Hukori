package com.hewei.hukori.sql;

/**
 * Loaded only by the database worker. Never load this class's libraries in
 * system_server.
 */
public final class SqlNative {
  private SqlNative() {}
  public static synchronized void load(String directory) {
    if (loaded)
      return;
    if (directory == null || directory.isEmpty()) {
      System.loadLibrary("hukori_sql");
    } else {
      System.load(directory + "/libhukori_sql.so");
    }
    loaded = true;
  }
  // libsqlcipher is a DT_NEEDED dependency. Do not invoke its Java-wrapper
  // JNI_OnLoad.
  private static boolean loaded;
  public static native long open(String path, byte[] key, int profile,
                                 boolean writable, boolean create, boolean live,
                                 String[] settings);
  public static native void close(long db);
  public static native void interrupt(long db);
  public static native void start(long db);
  public static native long prepare(long db, String sql);
  public static native boolean readOnly(long db, long statement);
  public static native String[] columns(long db, long statement);
  public static native void bind(long db, long statement, Object[] values);
  public static native Object[][] fetch(long db, long statement, int maxRows,
                                        int maxBytes);
  public static native byte[] fetchPacked(long db, long statement, int maxRows,
                                         int maxBytes, boolean complete);
  public static native long[] execute(long db, long statement);
  public static native long[] batch(long db, String sql, Object[][] rows);
  public static native long script(long db, String sql);
  public static native void finish(long db, long statement);
  public static native long export(long db, String sql, Object[] args,
                                   String path, String format);
  public static native void backup(long db, String path, byte[] key,
                                   int profile, boolean convert,
                                   String[] settings);
  public static native void rekey(long db, byte[] key);
  public static native String version();
  static native void publish(String temporaryPath, String targetPath);
  public static native boolean complete(String sql);
}
