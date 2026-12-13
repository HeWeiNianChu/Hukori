package com.hewei.hukori.sql;

import android.app.Service;
import android.content.Intent;
import android.os.*;
import com.hewei.hukori.ipc.IHukoriSql;
import java.io.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class SqlService extends Service {
  private final Map<IBinder, Owned> owners = new ConcurrentHashMap<>();
  private final IHukoriSql.Stub binder = new IHukoriSql.Stub() {
    @Override
    public ParcelFileDescriptor connect(IBinder owner, boolean root,
                                        String suCommand) {
      int uid = Binder.getCallingUid();
      if (uid != android.os.Process.myUid() &&
          uid != android.os.Process.SYSTEM_UID)
        throw new SecurityException("SQL caller is not Hukori");
      if (owner == null)
        throw new IllegalArgumentException("SQL owner required");
      synchronized (owners) {
        if (owners.size() >= 16)
          throw new IllegalStateException("Too many SQL execution owners");
        if (owners.containsKey(owner))
          throw new IllegalStateException("Duplicate SQL owner");
        try {
          ParcelFileDescriptor[] pair = ParcelFileDescriptor.createSocketPair();
          Owned owned = new Owned(owner, pair[1]);
          owners.put(owner, owned);
          try {
            owner.linkToDeath(owned, 0);
            owned.start(root, suCommand);
            return pair[0];
          } catch (Throwable e) {
            try { pair[0].close(); } catch (IOException cleanup) { e.addSuppressed(cleanup); }
            owned.close();
            throw e;
          }
        } catch (Exception e) {
          throw new IllegalStateException("Cannot start SQL worker", e);
        }
      }
    }
  };
  @Override
  public IBinder onBind(Intent intent) {
    return binder;
  }
  @Override
  public void onDestroy() {
    for (Owned owner : owners.values())
      owner.close();
    super.onDestroy();
  }
  private final class Owned implements IBinder.DeathRecipient, AutoCloseable {
    final IBinder owner;
    final ParcelFileDescriptor socket;
    volatile SqlWorker worker;
    volatile java.lang.Process child;
    volatile boolean closed;
    volatile OutputStream output;
    private String startupError = "";
    private volatile boolean responseStarted;
    Owned(IBinder o, ParcelFileDescriptor fd) {
      owner = o;
      socket = fd;
    }
    void start(boolean root, String su) throws Exception {
      InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(socket);
      OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(
          ParcelFileDescriptor.dup(socket.getFileDescriptor()));
      output = out;
      if (!root) {
        SqlNative.load("");
        worker = new SqlWorker(in, out);
        thread("hukori-sql-owner", () -> {
          try {
            worker.run();
          } finally {
            close();
          }
        });
        return;
      }
      if (su == null || su.length() > 1024 || su.trim().isEmpty())
        throw new IllegalArgumentException("Root command is unavailable");
      String nativeDir = getApplicationInfo().nativeLibraryDir;
      String command = "LD_LIBRARY_PATH=" + quote(nativeDir) +
                       " CLASSPATH=" + quote(getApplicationInfo().sourceDir) +
                       (" /system/bin/app_process /system/bin " +
                        "com.hewei.hukori.sql.SqlWorkerMain ") +
                       quote(nativeDir);
      // suCommand is the existing user-configured trusted root command; no
      // SQL/key/path is interpolated.
      child = new ProcessBuilder("/system/bin/sh", "-c",
                                 "exec " + su + " -c " + quote(command))
                  .start();
      java.lang.Process process = child;
      thread("hukori-sql-root-input", () -> {
        try {
          copy(in, process.getOutputStream());
          close();
        } catch (IOException ignored) { /* Output reader delivers startup/exit
                                           errors before closing. */
        }
      });
      thread("hukori-sql-root-output", () -> {
        try {
          InputStream responses = process.getInputStream();
          int first = responses.read();
          if (first < 0) {
            String error;
            synchronized (this) { error = startupError; }
            com.hewei.hukori.sql.SqlWire.write(
                new DataOutputStream(out),
                new org.json.JSONObject()
                    .put("id", 1)
                    .put("code", 14)
                    .put("error",
                         "Root database worker could not start; check the " +
                         "configured su command and Hukori root permission" +
                             (error.isEmpty() ? "" : ": " + error)));
          } else {
            responseStarted = true;
            out.write(first);
            copy(responses, out);
          }
        } catch (Exception ignored) {
        } finally {
          close();
        }
      });
      thread("hukori-sql-root-errors", () -> {
        try (InputStream err = process.getErrorStream()) {
          byte[] buffer = new byte[4096];
          int n;
          while ((n = err.read(buffer)) >= 0) {
            if (!responseStarted)
              synchronized (this) {
                if (startupError.length() < 1024) {
                  String part = new String(
                      buffer, 0, n, java.nio.charset.StandardCharsets.UTF_8);
                  startupError += part.substring(
                      0, Math.min(part.length(), 1024 - startupError.length()));
                }
              }
          }
        } catch (IOException ignored) {
        }
      });
    }
    @Override
    public void binderDied() {
      close();
    }
    @Override
    public synchronized void close() {
      if (closed)
        return;
      closed = true;
      owners.remove(owner, this);
      try { owner.unlinkToDeath(this, 0); } catch (NoSuchElementException ignored) {
        // linkToDeath may have failed during partial initialization.
      }
      if (worker != null)
        worker.close();
      else if (output != null)
        try {
          output.close();
        } catch (IOException ignored) {
        }
      try {
        socket.close();
      } catch (IOException ignored) {
      }
      java.lang.Process p = child;
      if (p != null) {
        try {
          p.getOutputStream().close();
        } catch (IOException ignored) {
        }
        p.destroy();
        try {
          p.getInputStream().close();
        } catch (IOException ignored) {
        }
        try {
          p.getErrorStream().close();
        } catch (IOException ignored) {
        }
      }
    }
  }
  private static void copy(InputStream in, OutputStream out)
      throws IOException {
    try (OutputStream sink = out) {
      byte[] buffer = new byte[65536];
      int n;
      while ((n = in.read(buffer)) >= 0) {
        sink.write(buffer, 0, n);
        sink.flush();
      }
    }
  }
  private static void thread(String name, Runnable action) {
    Thread thread = new Thread(action, name);
    thread.setDaemon(true);
    thread.start();
  }
  private static String quote(String value) {
    return "'" + value.replace("'", "'\"'\"'") + "'";
  }
}
