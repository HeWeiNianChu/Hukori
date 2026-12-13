package com.hewei.hukori.sql;

import java.util.*;

public final class SqlStatement implements AutoCloseable {
  private final SqlSession session;
  private final long id;
  private boolean closed;
  private List<String> columns;
  SqlStatement(SqlSession session, long id) {
    this.session = session;
    this.id = id;
  }
  private Object call(String op, Map<String, Object> fields, boolean write) {
    if (closed)
      throw new IllegalStateException("SQL statement is closed");
    fields.put("statement", id);
    return session.call(op, fields, write);
  }
  public SqlStatement bind(Object values) {
    call("bind", SqlSession.fields("args", session.api.args(values)), false);
    return this;
  }
  @SuppressWarnings("unchecked")
  public SqlResult next(int maxRows, int maxBytes) {
    if (columns == null)
      columns = (List<String>)call("columns", SqlSession.fields(), false);
    Object rows = call(
        "fetch", SqlSession.fields("maxRows", maxRows, "maxBytes", maxBytes),
        false);
    return SqlResult.owned(columns, (List<List<Object>>)rows);
  }
  public SqlResult next() { return next(512, 1024 * 1024); }
  @SuppressWarnings("unchecked")
  public Map<String, Object> execute() {
    return (Map<String, Object>)call("executePrepared", SqlSession.fields(),
                                     true);
  }
  @Override
  public void close() {
    if (closed)
      return;
    try {
      call("finish", SqlSession.fields(), false);
    } finally {
      closed = true;
    }
  }
}
