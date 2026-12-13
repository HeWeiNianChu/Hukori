package com.hewei.hukori.sql;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/**
 * One authenticated execution owner. The reader accepts cancellation while
 * native work runs.
 */
public final class SqlWorker implements Runnable, AutoCloseable {
  private final DataInputStream input;
  private final DataOutputStream output;
  private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
      1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32), r -> {
        Thread t = new Thread(r, "hukori-sql-execute");
        t.setDaemon(true);
        return t;
      });
  private final Map<Long, JSONObject> databases = new HashMap<>();
  private final Map<Long, Long> statements = new HashMap<>();
  private final ConcurrentHashMap<Long, Task> tasks = new ConcurrentHashMap<>();
  private volatile boolean closing;
  private static final class Task {
    boolean cancelled;
    long database;
    synchronized void cancel() {
      cancelled = true;
      if (database != 0)
        try {
          SqlNative.interrupt(database);
        } catch (Throwable ignored) {
        }
    }
    synchronized void begin(long db) {
      if (cancelled)
        throw new SqlException(9, "SQL execution cancelled");
      database = db;
      if (db != 0)
        SqlNative.start(db);
    }
    synchronized void check() {
      if (cancelled)
        throw new SqlException(9, "SQL execution cancelled");
    }
  }
  public SqlWorker(InputStream in, OutputStream out) {
    input = new DataInputStream(new BufferedInputStream(in));
    output = new DataOutputStream(new BufferedOutputStream(out));
  }
  @Override
  public void run() {
    try {
      while (!closing) {
        JSONObject request = SqlWire.read(input);
        long id = request.getLong("id");
        if (request.optString("op").equals("cancel")) {
          Task task = tasks.get(id);
          if (task != null)
            task.cancel();
          continue;
        }
        Task task = new Task();
        if (tasks.putIfAbsent(id, task) != null)
          throw new IOException("Duplicate SQL request");
        try {
          executor.execute(() -> {
            try {
              task.check();
              Object result = dispatch(request, task);
              reply(id, result, null);
            } catch (Throwable e) {
              reply(id, null, e);
            } finally {
              tasks.remove(id);
            }
          });
        } catch (RejectedExecutionException e) {
          tasks.remove(id);
          reply(id, null, new SqlException(5, "SQL worker queue is full"));
        }
      }
    } catch (EOFException ignored) {
    } catch (Throwable e) { /* EOF/transport loss is reported by the caller,
                               never system-provider crash reporting. */
    } finally {
      close();
    }
  }
  private void reply(long id, Object result, Throwable error) {
    try {
      if (error == null && result instanceof SqlRows) {
        ((SqlRows)result).write(output, id);
        return;
      }
      JSONObject out = new JSONObject().put("id", id);
      if (error == null)
        out.put("result", SqlWire.encode(result));
      else
        out.put("error", error.getMessage() == null
                             ? error.getClass().getSimpleName()
                             : error.getMessage())
            .put("code", error instanceof SqlException
                             ? ((SqlException)error).code
                             : 1);
      SqlWire.write(output, out);
    } catch (Exception e) {
      close();
    }
  }
  private long database(JSONObject req) throws Exception {
    long id = req.getLong("db");
    if (!databases.containsKey(id))
      throw new SqlException(
          1, "SQL session belongs to another execution or is closed");
    return id;
  }
  private long ownedStatement(JSONObject req) throws Exception {
    long id = req.getLong("statement");
    if (!Objects.equals(statements.get(id), req.getLong("db")))
      throw new SqlException(1, "SQL statement is closed");
    return id;
  }
  private Object dispatch(JSONObject req, Task task) throws Exception {
    String op = req.getString("op");
    if (op.equals("hello")) return Collections.singletonMap("rows", 2L);
    if (op.equals("version"))
      return SqlNative.version();
    if (op.equals("stats")) {
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("sessions", databases.size());
      out.put("statements", statements.size());
      out.put("tasks", Math.max(0, tasks.size() - 1));
      out.put("fds",
              Objects.requireNonNull(new File("/proc/self/fd").list()).length);
      out.put(
          "threads",
          Objects.requireNonNull(new File("/proc/self/task").list()).length);
      out.put("nativeHeapBytes", android.os.Debug.getNativeHeapAllocatedSize());
      out.put("javaHeapBytes", Runtime.getRuntime().totalMemory() -
                                   Runtime.getRuntime().freeMemory());
      out.put("cpuMs", android.os.Process.getElapsedCpuTime());
      return out;
    }
    if (op.equals("open")) {
      if (databases.size() >= 16)
        throw new SqlException(1, "Too many open database sessions");
      JSONObject opts = req.getJSONObject("options");
      String access = opts.optString("access", "readOnly");
      if (!access.equals("readOnly") && !access.equals("readWrite"))
        throw new IllegalArgumentException("Invalid SQL access mode");
      byte[] key = SqlWire.key(opts);
      long db = 0;
      try {
        db = SqlNative.open(
            req.getString("path"), key, SqlWire.profile(opts),
            access.equals("readWrite"), opts.optBoolean("create", false),
            opts.optBoolean("live", false), SqlWire.settings(opts));
        task.check();
        JSONObject retained = new JSONObject(opts.toString());
        retained.remove("key");
        databases.put(db, retained);
        return db;
      } catch (Throwable e) {
        if (db != 0)
          SqlNative.close(db);
        throw e;
      } finally {
        Arrays.fill(key, (byte)0);
        opts.remove("key");
      }
    }
    long db = database(req);
    task.begin(db);
    switch (op) {
    case "close":
      SqlNative.close(db);
      databases.remove(db);
      statements.entrySet().removeIf(entry -> entry.getValue() == db);
      return true;
    case "prepare": {
      long st = SqlNative.prepare(db, req.getString("sql"));
      statements.put(st, db);
      return st;
    }
    case "finish": {
      long st = ownedStatement(req);
      SqlNative.finish(db, st);
      statements.remove(st);
      return true;
    }
    case "columns":
      return SqlNative.columns(db, ownedStatement(req));
    case "bind":
      SqlNative.bind(db, ownedStatement(req),
                     SqlWire.arguments(req.optJSONArray("args")));
      return true;
    case "fetch":
      if (!SqlNative.readOnly(db, ownedStatement(req)))
        throw new SqlException(1, "Streaming requires a read-only statement");
      if (req.optInt("wire", 1) == 2)
        return new SqlRows(null, SqlNative.fetchPacked(db, ownedStatement(req),
            req.optInt("maxRows", 512), req.optInt("maxBytes", 1024 * 1024), false));
      return SqlNative.fetch(db, ownedStatement(req),
                             req.optInt("maxRows", 512),
                             req.optInt("maxBytes", 1024 * 1024));
    case "executePrepared":
      return result(SqlNative.execute(db, ownedStatement(req)));
    case "execute": {
      long st = SqlNative.prepare(db, req.getString("sql"));
      try {
        SqlNative.bind(db, st, SqlWire.arguments(req.optJSONArray("args")));
        return result(SqlNative.execute(db, st));
      } finally {
        SqlNative.finish(db, st);
      }
    }
    case "query":
      if (req.optInt("wire", 1) == 2) return packedQuery(db, req, task);
      return query(db, req.getString("sql"),
                   SqlWire.arguments(req.optJSONArray("args")),
                   req.optInt("maxRows", 1000),
                   req.optInt("maxBytes", 4 * 1024 * 1024), task);
    case "batch": {
      JSONArray rows = req.getJSONArray("rows");
      if (rows.length() > 100000)
        throw new IllegalArgumentException("Split batch into bounded chunks");
      Object[][] values = new Object[rows.length()][];
      for (int i = 0; i < values.length; i++)
        values[i] = SqlWire.arguments(rows.getJSONArray(i));
      return result(SqlNative.batch(db, req.getString("sql"), values));
    }
    case "script":
      return SqlNative.script(db, req.getString("sql"));
    case "validate": {
      long st = SqlNative.prepare(db, req.getString("sql"));
      try {
        return Arrays.asList(SqlNative.columns(db, st));
      } finally {
        SqlNative.finish(db, st);
      }
    }
    case "export":
      return SqlNative.export(db, req.optString("sql", ""),
                              SqlWire.arguments(req.optJSONArray("args")),
                              req.getString("path"),
                              req.optString("format", "jsonl"));
    case "backup":
    case "convert": {
      JSONObject opts = req.getJSONObject("options");
      if (op.equals("backup")) {
        JSONObject source = databases.get(db);
        if (SqlWire.profile(source) != SqlWire.profile(opts) ||
            !new TreeSet<>(Arrays.asList(SqlWire.settings(source)))
                 .equals(new TreeSet<>(Arrays.asList(SqlWire.settings(opts)))))
          throw new SqlException(1, "Backup requires matching cipher " +
                                    "settings; use convert for format changes");
      }
      byte[] key = SqlWire.key(opts);
      try {
        SqlNative.backup(db, req.getString("path"), key, SqlWire.profile(opts),
                         op.equals("convert"), SqlWire.settings(opts));
        return req.getString("path");
      } finally {
        Arrays.fill(key, (byte)0);
        opts.remove("key");
      }
    }
    case "rekey": {
      if (SqlWire.profile(databases.get(db)) == 0)
        throw new SqlException(1,
                               "Use convert to encrypt a plaintext database");
      byte[] key = SqlWire.key(req);
      try {
        SqlNative.rekey(db, key);
        return true;
      } finally {
        Arrays.fill(key, (byte)0);
        req.remove("key");
      }
    }
    case "check": {
      if (req.optBoolean("cipher", false)) {
        JSONObject opts = databases.get(db);
        if (SqlWire.profile(opts) == 0 || SqlWire.profile(opts) == 1 ||
            opts.optJSONObject("cipher") != null &&
                opts.optJSONObject("cipher").optInt("cipher_use_hmac", 1) == 0)
          throw new SqlException(1, "Cipher integrity check requires an " +
                                    "encrypted database with HMAC enabled");
      }
      return query(db,
                   req.optBoolean("cipher", false)
                       ? "PRAGMA cipher_integrity_check"
                       : "PRAGMA integrity_check",
                   new Object[0], 1000, 4 * 1024 * 1024, task);
    }
    case "wechatExport":
      return WechatExports.run(db, req, task::check);
    case "import":
      return SqlImports.run(db, req, task::check);
    default:
      throw new IllegalArgumentException("Unknown SQL operation");
    }
  }
  private static SqlRows packedQuery(long db, JSONObject req, Task task) throws Exception {
    int rows = req.optInt("maxRows", 1000), bytes = req.optInt("maxBytes", 4 * 1024 * 1024);
    if (rows < 1 || rows > 1000000 || bytes < 1 || bytes > 32 * 1024 * 1024)
      throw new IllegalArgumentException("Invalid query budget");
    long st = SqlNative.prepare(db, req.getString("sql"));
    try {
      if (!SqlNative.readOnly(db, st)) throw new SqlException(1, "Query requires a read-only statement");
      SqlNative.bind(db, st, SqlWire.arguments(req.optJSONArray("args")));
      String[] columns = SqlNative.columns(db, st);
      task.check();
      return new SqlRows(columns, SqlNative.fetchPacked(db, st, rows, bytes, true));
    } finally { SqlNative.finish(db, st); }
  }
  private static Object result(long[] result) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("changes", result[0]);
    out.put("lastInsertId", result[1]);
    return out;
  }
  private static Map<String, Object> query(long db, String sql, Object[] args,
                                           int maxRows, int maxBytes,
                                           Task task) {
    if (maxRows < 1 || maxRows > 1000000 || maxBytes < 1 ||
        maxBytes > 32 * 1024 * 1024)
      throw new IllegalArgumentException("Invalid query budget");
    long st = SqlNative.prepare(db, sql);
    try {
      if (!SqlNative.readOnly(db, st))
        throw new SqlException(
            1, "Query requires a read-only statement; use execute instead");
      SqlNative.bind(db, st, args);
      List<Object[]> rows = new ArrayList<>();
      String[] columns = SqlNative.columns(db, st);
      int used = 0;
      while (true) {
        task.check();
        Object[][] chunk =
            SqlNative.fetch(db, st, Math.min(512, maxRows - rows.size() + 1),
                            Math.max(1, maxBytes - used));
        if (chunk.length == 0)
          break;
        for (Object[] row : chunk) {
          used += row.length * 32;
          for (Object v : row)
            if (v instanceof String)
              used += ((String)v).length() * 2;
            else if (v instanceof byte[])
              used += ((byte[])v).length * 2;
          rows.add(row);
        }
        if (rows.size() > maxRows || used > maxBytes)
          throw new SqlException(1, "Query exceeds materialization budget; " +
                                    "use stream/export or increase limits");
      }
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("columns", columns);
      out.put("rows", rows);
      return out;
    } finally {
      SqlNative.finish(db, st);
    }
  }
  @Override
  public synchronized void close() {
    if (closing)
      return;
    closing = true;
    for (Task task : tasks.values())
      task.cancel();
    executor.getQueue().clear();
    try {
      executor.execute(() -> {
        for (long db : databases.keySet())
          try {
            SqlNative.close(db);
          } catch (Throwable ignored) {
          }
        databases.clear();
        statements.clear();
        tasks.clear();
        try {
          input.close();
        } catch (Exception ignored) {
        }
        try {
          output.close();
        } catch (Exception ignored) {
        }
      });
    } catch (RejectedExecutionException ignored) {
    }
    executor.shutdown();
    try {
      input.close();
    } catch (Exception ignored) {
    }
  }
}
