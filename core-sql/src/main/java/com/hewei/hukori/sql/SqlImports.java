package com.hewei.hukori.sql;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

final class SqlImports {
  private static final int FIELD_LIMIT = 4 * 1024 * 1024;
  static long run(long db, JSONObject req, Runnable check) throws Exception {
    String format = req.optString("format", "jsonl");
    try (BufferedReader reader = new BufferedReader(
             new InputStreamReader(new FileInputStream(req.getString("path")),
                                   StandardCharsets.UTF_8),
             64 * 1024)) {
      if (format.equals("sql"))
        return sql(db, reader, check);
      if (!format.equals("csv") && !format.equals("jsonl"))
        throw new IllegalArgumentException("Invalid import format");
      String table = req.getString("table");
      List<String> columns = new ArrayList<>();
      List<Object[]> batch = new ArrayList<>();
      long count = 0;
      int batchBytes = 0;
      List<String> names = new ArrayList<>(), types = new ArrayList<>();
      long schema =
          SqlNative.prepare(db, "PRAGMA table_xinfo(" + quote(table) + ")");
      try {
        for (Object[] row : SqlNative.fetch(db, schema, 4096, 1024 * 1024)) {
          if (((Number)row[6]).longValue() == 0) {
            names.add(row[1].toString());
            types.add(row[2].toString());
          }
        }
      } finally {
        SqlNative.finish(db, schema);
      }
      if (names.isEmpty())
        throw new IllegalArgumentException(
            "Import table has no writable columns");
      List<Field> header = format.equals("csv") ? csv(reader) : null;
      if (format.equals("csv")) {
        if (header == null)
          return 0;
        for (Field f : header)
          columns.add(f.value);
      }
      String line = null;
      if (format.equals("jsonl")) {
        line = line(reader);
        if (line == null)
          return 0;
        JSONObject first = new JSONObject(line);
        Iterator<String> keys = first.keys();
        while (keys.hasNext())
          columns.add(keys.next());
      }
      if (columns.isEmpty() ||
          new HashSet<>(columns).size() != columns.size() ||
          !names.containsAll(columns))
        throw new IllegalArgumentException("Import columns do not match table");
      StringBuilder insert =
          new StringBuilder("INSERT INTO ").append(quote(table)).append('(');
      for (int i = 0; i < columns.size(); i++) {
        if (i > 0)
          insert.append(',');
        insert.append(quote(columns.get(i)));
      }
      insert.append(") VALUES(");
      for (int i = 0; i < columns.size(); i++) {
        if (i > 0)
          insert.append(',');
        insert.append('?');
      }
      insert.append(')');
      SqlNative.script(db, "SAVEPOINT hukori_import");
      try {
        while (true) {
          check.run();
          Object[] row = new Object[columns.size()];
          if (format.equals("csv")) {
            List<Field> fields = csv(reader);
            if (fields == null)
              break;
            if (fields.size() != columns.size())
              throw new IllegalArgumentException("CSV column count mismatch");
            for (int i = 0; i < fields.size(); i++) {
              Field f = fields.get(i);
              if (!f.quoted && f.value.equals("\\N"))
                row[i] = null;
              else if (types.get(names.indexOf(columns.get(i)))
                           .toUpperCase(Locale.ROOT)
                           .contains("BLOB") &&
                       f.value.startsWith("base64:"))
                row[i] = Base64.getDecoder().decode(f.value.substring(7));
              else
                row[i] = f.value;
            }
          } else {
            if (line == null)
              line = line(reader);
            if (line == null)
              break;
            JSONObject object = new JSONObject(line);
            if (object.length() != columns.size())
              throw new IllegalArgumentException("JSONL columns changed");
            for (int i = 0; i < columns.size(); i++)
              row[i] = SqlWire.decode(object.get(columns.get(i)));
            line = null;
          }
          int rowBytes = row.length * 32;
          for (Object value : row) {
            if (value instanceof String)
              rowBytes += ((String)value).length() * 2;
            else if (value instanceof byte[])
              rowBytes += ((byte[])value).length;
          }
          if (!batch.isEmpty() && batchBytes + rowBytes > 1024 * 1024) {
            SqlNative.batch(db, insert.toString(),
                            batch.toArray(new Object[0][]));
            batch.clear();
            batchBytes = 0;
          }
          batch.add(row);
          batchBytes += rowBytes;
          count++;
          if (batch.size() == 256) {
            SqlNative.batch(db, insert.toString(),
                            batch.toArray(new Object[0][]));
            batch.clear();
            batchBytes = 0;
          }
        }
        if (!batch.isEmpty())
          SqlNative.batch(db, insert.toString(),
                          batch.toArray(new Object[0][]));
        check.run();
        SqlNative.script(db, "RELEASE hukori_import");
        return count;
      } catch (Throwable e) {
        try {
          SqlNative.start(db);
          SqlNative.script(db,
                           "ROLLBACK TO hukori_import; RELEASE hukori_import");
        } catch (Throwable cleanup) {
          e.addSuppressed(cleanup);
        }
        throw e;
      }
    }
  }
  private static long sql(long db, Reader input, Runnable check)
      throws Exception {
    StringBuilder statement = new StringBuilder();
    long count = 0;
    int c;
    try {
      while ((c = input.read()) >= 0) {
        if ((statement.length() & 4095) == 0)
          check.run();
        statement.append((char)c);
        if (statement.length() > FIELD_LIMIT)
          throw new IllegalArgumentException(
              "SQL statement exceeds import budget");
        if (c == ';' && SqlNative.complete(statement.toString())) {
          count += SqlNative.script(db, statement.toString());
          statement.setLength(0);
        }
      }
      if (!statement.toString().trim().isEmpty())
        count += SqlNative.script(db, statement.toString());
      return count;
    } catch (Throwable e) {
      try {
        SqlNative.start(db);
        SqlNative.script(db, "ROLLBACK");
      } catch (Throwable ignored) {
      }
      throw e;
    }
  }
  private static String line(Reader r) throws IOException {
    StringBuilder b = new StringBuilder();
    int c;
    while ((c = r.read()) >= 0) {
      if (c == '\n')
        break;
      if (b.length() >= FIELD_LIMIT)
        throw new IOException("JSONL record exceeds import budget");
      b.append((char)c);
    }
    if (c < 0 && b.length() == 0)
      return null;
    return b.toString();
  }
  private static final class Field {
    final String value;
    final boolean quoted;
    Field(String v, boolean q) {
      value = v;
      quoted = q;
    }
  }
  private static List<Field> csv(BufferedReader r) throws IOException {
    List<Field> row = new ArrayList<>();
    StringBuilder field = new StringBuilder();
    boolean quoted = false, inQuote = false, afterQuote = false,
            started = false;
    int c, total = 0;
    while ((c = r.read()) >= 0) {
      started = true;
      if (++total > FIELD_LIMIT || row.size() > 2000)
        throw new IOException("CSV record exceeds import budget");
      if (field.length() > FIELD_LIMIT)
        throw new IOException("CSV field exceeds import budget");
      if (inQuote) {
        if (c == '"') {
          r.mark(1);
          int next = r.read();
          if (next == '"')
            field.append('"');
          else {
            if (next >= 0)
              r.reset();
            inQuote = false;
            afterQuote = true;
          }
        } else
          field.append((char)c);
        continue;
      }
      if (c == ',' || c == '\n' || c == '\r') {
        row.add(new Field(field.toString(), quoted));
        field.setLength(0);
        quoted = false;
        afterQuote = false;
        if (c != ',') {
          if (c == '\r') {
            r.mark(1);
            int n = r.read();
            if (n != '\n' && n >= 0)
              r.reset();
          }
          return row;
        }
        continue;
      }
      if (afterQuote)
        throw new IOException("Invalid characters after quoted CSV field");
      if (c == '"') {
        if (field.length() != 0)
          throw new IOException("Invalid CSV quote");
        quoted = true;
        inQuote = true;
      } else
        field.append((char)c);
    }
    if (inQuote)
      throw new IOException("Unterminated quoted CSV field");
    if (!started && row.isEmpty() && field.length() == 0)
      return null;
    row.add(new Field(field.toString(), quoted));
    return row;
  }
  private static String quote(String value) {
    return '"' + value.replace("\"", "\"\"") + '"';
  }
}
