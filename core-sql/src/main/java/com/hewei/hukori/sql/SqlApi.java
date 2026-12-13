package com.hewei.hukori.sql;

import android.content.Context;
import java.util.*;
import java.util.function.Function;
import org.json.*;

/**
 * Stable Java surface shared by JS and MVEL; all handles belong to this
 * execution.
 */
public final class SqlApi implements AutoCloseable {
  private final Context context;
  private final int user;
  private final String packageName, su;
  final SqlCancellation cancellation;
  private final Runnable guard;
  private final Function<Object, Object> normalize;
  private final Map<Boolean, SqlTransport> transports = new HashMap<>();
  private final Set<SqlSession> sessions = new HashSet<>();
  private boolean closed;
  public SqlApi(Context context, int user, String packageName, String su,
                SqlCancellation cancellation, Runnable guard,
                Function<Object, Object> normalize) {
    this.context = context;
    this.user = user;
    this.packageName = packageName;
    this.su = su;
    this.cancellation = cancellation;
    this.guard = guard;
    this.normalize = normalize;
  }
  void check() {
    guard.run();
    cancellation.check();
    synchronized (this) {
      if (closed)
        throw new IllegalStateException("SQL execution has ended");
    }
  }
  Object normalized(Object value) { return normalize.apply(value); }
  JSONObject options(Object value) {
    try {
      Object normalized = normalized(value);
      if (normalized == null)
        return new JSONObject();
      if (!(normalized instanceof Map))
        throw new IllegalArgumentException(
            "SQL options must be a JS object or MVEL Map");
      return (JSONObject)SqlWire.encode(normalized);
    } catch (JSONException e) {
      throw new IllegalArgumentException(e);
    }
  }
  JSONArray args(Object value) {
    try {
      Object normalized = normalized(value);
      if (normalized == null)
        return new JSONArray();
      Object encoded = SqlWire.encode(normalized);
      if (!(encoded instanceof JSONArray))
        throw new IllegalArgumentException(
            "SQL arguments must be an array/list");
      return (JSONArray)encoded;
    } catch (JSONException e) {
      throw new IllegalArgumentException(e);
    }
  }
  private synchronized SqlTransport transport(boolean root) {
    check();
    try {
      SqlTransport value = transports.get(root);
      if (value == null) {
        value = new SqlTransport(context, user, packageName, root, su,
                                 cancellation);
        transports.put(root, value);
      }
      return value;
    } catch (SqlException | java.util.concurrent.CancellationException e) {
      throw e;
    } catch (Exception e) {
      throw new SqlException(
          1, "Cannot connect database worker: " + e.getClass().getSimpleName() +
                 " (" + e.getMessage() + ")");
    }
  }
  Object call(SqlTransport transport, JSONObject request, boolean write) {
    check();
    return transport.request(request, cancellation, write);
  }
  public WechatApi getWechat() { check(); return new WechatApi(this); }
  public SqlSession open(String path) { return open(path, null); }
  public SqlSession open(String path, Object options) {
    check();
    try {
      JSONObject opts = options(options);
      SqlTransport transport = transport(opts.optBoolean("root", false));
      Object result = call(transport,
                           new JSONObject()
                               .put("op", "open")
                               .put("path", path)
                               .put("options", opts),
                           opts.optBoolean("create", false));
      SqlSession session =
          new SqlSession(this, transport, ((Number)result).longValue());
      synchronized (this) {
        if (closed) {
          transport.close();
          throw new IllegalStateException("SQL execution ended during open");
        }
        sessions.add(session);
      }
      return session;
    } catch (JSONException e) {
      throw new IllegalArgumentException(e);
    }
  }
  public SqlResult query(String path, String sql, Object args) {
    return query(path, sql, args, null);
  }
  public SqlResult query(String path, String sql, Object args, Object options) {
    try (SqlSession db = open(path, options)) {
      return db.query(sql, args, options);
    }
  }
  public Object scalar(String path, String sql, Object args) {
    return scalar(path, sql, args, null);
  }
  public Object scalar(String path, String sql, Object args, Object options) {
    try (SqlSession db = open(path, options)) {
      return db.scalar(sql, args);
    }
  }
  public Map<String, Object> execute(String path, String sql, Object args) {
    return execute(path, sql, args,
                   Collections.singletonMap("access", "readWrite"));
  }
  public Map<String, Object> execute(String path, String sql, Object args,
                                     Object options) {
    try (SqlSession db = open(path, options)) {
      return db.execute(sql, args);
    }
  }
  public Map<String, Object> batch(String path, String sql, Object rows, Object options) {
    try (SqlSession db = open(path, options)) {
      return db.batch(sql, rows);
    }
  }
  @SuppressWarnings("unchecked")
  public Map<String, Object> stats() {
    try {
      return (Map<String, Object>)call(
          transport(false), new JSONObject().put("op", "stats"), false);
    } catch (JSONException e) {
      throw new IllegalArgumentException(e);
    }
  }
  public Long int64(String decimal) { return Long.valueOf(decimal); }
  public byte[] bytes(String base64) {
    return Base64.getDecoder().decode(base64);
  }
  public String base64(byte[] value) {
    return Base64.getEncoder().encodeToString(value);
  }
  synchronized void released(SqlSession session) { sessions.remove(session); }
  @Override
  public synchronized void close() {
    if (closed)
      return;
    closed = true;
    for (SqlTransport transport : transports.values())
      transport.close();
    transports.clear();
    sessions.clear();
  }
}
