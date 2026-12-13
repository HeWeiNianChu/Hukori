package com.hewei.hukori.sql;

import java.util.*;

/**
 * Materialized, bounded SQL result. Duplicate column names remain addressable
 * by index.
 */
public final class SqlResult {
  public final List<String> columns;
  public final List<List<Object>> rows;
  public SqlResult(List<String> columns, List<List<Object>> rows) {
    this.columns = Collections.unmodifiableList(new ArrayList<>(columns));
    List<List<Object>> copy = new ArrayList<>();
    for (List<Object> row : rows)
      copy.add(Collections.unmodifiableList(new ArrayList<>(row)));
    this.rows = Collections.unmodifiableList(copy);
  }
  private SqlResult(List<String> columns, List<List<Object>> rows, boolean owned) {
    this.columns = Collections.unmodifiableList(columns);
    this.rows = Collections.unmodifiableList(rows);
  }
  // Only freshly decoded, execution-owned containers may use this constructor.
  static SqlResult owned(List<String> columns, List<List<Object>> rows) {
    return new SqlResult(columns, rows, true);
  }
  @SuppressWarnings("unchecked")
  static SqlResult from(Object value) {
    Map<String, Object> map = (Map<String, Object>)value;
    return owned((List<String>)map.get("columns"),
                         (List<List<Object>>)map.get("rows"));
  }
  public int size() { return rows.size(); }
  public Object get(int row, int column) { return rows.get(row).get(column); }
  public Object get(int row, String column) {
    int i = columns.indexOf(column);
    if (i < 0)
      throw new IllegalArgumentException("Unknown SQL column");
    if (columns.lastIndexOf(column) != i)
      throw new IllegalArgumentException(
          "Duplicate SQL column; use column index");
    return get(row, i);
  }
  public String getLongText(int row, String column) {
    Object v = get(row, column);
    if (!(v instanceof Long))
      throw new IllegalArgumentException("Column is not an integer");
    return v.toString();
  }
  public Map<String, Object> asMap() {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("columns", columns);
    out.put("rows", rows);
    return out;
  }
  public String toJson() {
    try {
      return SqlWire.encode(asMap()).toString();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
  @Override
  public String toString() {
    return toJson();
  }
}
