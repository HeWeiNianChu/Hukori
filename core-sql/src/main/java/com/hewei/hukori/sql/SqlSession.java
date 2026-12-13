package com.hewei.hukori.sql;

import java.util.*;
import org.json.*;

public final class SqlSession implements AutoCloseable {
  final SqlApi api;
  private final SqlTransport transport;
  private final long id;
  private boolean closed;
  SqlSession(SqlApi api, SqlTransport transport, long id) {
    this.api = api;
    this.transport = transport;
    this.id = id;
  }
  Object call(String operation, Map<String, Object> fields, boolean write) {
    api.check();
    synchronized (this) {
      if (closed)
        throw new IllegalStateException("SQL session is closed");
    }
    try {
      JSONObject request = new JSONObject().put("op", operation).put("db", id);
      for (Map.Entry<String, Object> item : fields.entrySet())
        request.put(item.getKey(), item.getValue());
      return api.call(transport, request, write);
    } catch (JSONException e) {
      throw new IllegalArgumentException(e);
    }
  }
  static Map<String, Object> fields(Object... pairs) {
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2)
      map.put((String)pairs[i], pairs[i + 1]);
    return map;
  }
  public SqlStatement prepare(String sql) {
    return new SqlStatement(
        this, ((Number)call("prepare", fields("sql", sql), false)).longValue());
  }
  public SqlResult query(String sql) { return query(sql, null, null); }
  public SqlResult query(String sql, Object args) {
    return query(sql, args, null);
  }
  public SqlResult query(String sql, Object args, Object options) {
    JSONObject budget = api.options(options);
    return SqlResult.from(
        call("query",
             fields("sql", sql, "args", api.args(args), "maxRows",
                    budget.optInt("maxRows", 1000), "maxBytes",
                    budget.optInt("maxBytes", 4 * 1024 * 1024)),
             false));
  }
  public List<Object> queryOne(String sql, Object args) {
    try (SqlStatement cursor = stream(sql, args)) {
      SqlResult result = cursor.next(1, 4 * 1024 * 1024);
      return result.size() == 0 ? null : result.rows.get(0);
    }
  }
  public Object scalar(String sql, Object args) {
    List<Object> row = queryOne(sql, args);
    return row == null || row.isEmpty() ? null : row.get(0);
  }
  @SuppressWarnings("unchecked")
  public Map<String, Object> execute(String sql, Object args) {
    return (Map<String, Object>)call(
        "execute", fields("sql", sql, "args", api.args(args)), true);
  }
  public Map<String, Object> execute(String sql) { return execute(sql, null); }
  @SuppressWarnings("unchecked")
  public Map<String, Object> batch(String sql, Object rows) {
    return (Map<String, Object>)call(
        "batch", fields("sql", sql, "rows", api.args(rows)), true);
  }
  public long script(String sql) {
    return ((Number)call("script", fields("sql", sql), true)).longValue();
  }
  public SqlStatement stream(String sql, Object args) {
    SqlStatement cursor = prepare(sql);
    try {
      cursor.bind(args);
      return cursor;
    } catch (Throwable e) {
      cursor.close();
      throw e;
    }
  }
  public void begin() { execute("BEGIN IMMEDIATE"); }
  public void commit() { execute("COMMIT"); }
  public void rollback() { execute("ROLLBACK"); }
  public void savepoint(String name) { execute("SAVEPOINT " + quote(name)); }
  public void release(String name) { execute("RELEASE " + quote(name)); }
  public void rollbackTo(String name) { execute("ROLLBACK TO " + quote(name)); }
  public Object validate(String sql) {
    return call("validate", fields("sql", sql), false);
  }
  public SqlResult explain(String sql, Object args) {
    return query("EXPLAIN QUERY PLAN " + sql, args);
  }
  public SqlResult schema() {
    return query(
        "SELECT type,name,tbl_name,sql FROM sqlite_schema ORDER BY type,name");
  }
  public SqlResult columns(String table) {
    return query("PRAGMA table_xinfo(" + quote(table) + ")");
  }
  public SqlResult indexes(String table) {
    return query("PRAGMA index_list(" + quote(table) + ")");
  }
  public SqlResult check() { return check(false); }
  public SqlResult check(boolean cipher) {
    return SqlResult.from(call("check", fields("cipher", cipher), false));
  }
  public long export(String sql, Object args, String path, String format) {
    return ((Number)call("export",
                         fields("sql", sql, "args", api.args(args), "path",
                                path, "format", format),
                         true))
        .longValue();
  }
  public long exportQuery(String sql, Object args, String path, String format) {
    return export(sql, args, path, format);
  }
  public long importFile(String path, String format, String table) {
    return ((Number)call("import",
                         fields("path", path, "format", format, "table", table),
                         true))
        .longValue();
  }
  public String backup(String path, Object options) {
    return (String)call(
        "backup", fields("path", path, "options", api.options(options)), true);
  }
  public String convert(String path, Object options) {
    return (String)call(
        "convert", fields("path", path, "options", api.options(options)), true);
  }
  public String restoreTo(String path, Object options) {
    return backup(path, options);
  }
  public void rekey(Object key) {
    try {
      call("rekey", fields("key", SqlWire.encode(api.normalized(key))), true);
    } catch (JSONException e) {
      throw new IllegalArgumentException(e);
    }
  }
  static String quote(String value) {
    if (value.indexOf('\0') >= 0)
      throw new IllegalArgumentException("Identifier contains NUL");
    return '"' + value.replace("\"", "\"\"") + '"';
  }
  @Override
  public synchronized void close() {
    if (closed)
      return;
    try {
      call("close", Collections.emptyMap(), false);
    } finally {
      closed = true;
      api.released(this);
    }
  }
}
