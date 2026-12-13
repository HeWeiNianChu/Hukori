package com.hewei.hukori.sql;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.util.*;

/** Internal row protocol 2. All integers are big endian; no Java serialization. */
final class SqlRows {
  static final int MAGIC = 0x48535132;
  final String[] columns; // null for stream pages
  final byte[] body;
  SqlRows(String[] columns, byte[] body) { this.columns = columns; this.body = body; }

  void write(DataOutputStream output, long id) throws IOException {
    try {
      byte[][] names = columns == null ? null : new byte[columns.length][];
      long size = 13L + body.length + (names == null ? 0 : 4);
      if (names != null) for (int i = 0; i < names.length; i++) {
        names[i] = columns[i].getBytes(StandardCharsets.UTF_8);
        size += 4L + names[i].length;
      }
      if (size > SqlWire.MAX_FRAME) throw new IOException("SQL row frame exceeds budget");
      synchronized (output) {
        output.writeInt(-(int)size);
        output.writeInt(MAGIC);
        output.writeLong(id);
        output.writeByte(names == null ? 0 : 1);
        if (names != null) {
          output.writeInt(names.length);
          for (byte[] name : names) { output.writeInt(name.length); output.write(name); }
        }
        output.write(body);
        output.flush();
      }
    } finally { Arrays.fill(body, (byte)0); }
  }

  static final class Reply {
    final long id;
    final Object value;
    Reply(long id, Object value) { this.id = id; this.value = value; }
  }
  private static final class Budget {
    long used;
    void add(long n) throws IOException {
      if (n < 0 || n > SqlWire.MAX_FRAME - used)
        throw new IOException("SQL decoded rows exceed memory budget");
      used += n;
    }
  }
  static Reply read(DataInputStream source, int length) throws IOException {
    if (length < 21 || length > SqlWire.MAX_FRAME)
      throw new IOException("Invalid SQL row frame length");
    byte[] frame = new byte[length];
    try {
      source.readFully(frame);
      DataInputStream input = new DataInputStream(new ByteArrayInputStream(frame));
      if (input.readInt() != MAGIC) throw new IOException("Unknown SQL row protocol");
      long id = input.readLong();
      int kind = input.readUnsignedByte();
      if (kind > 1) throw new IOException("Invalid SQL row result kind");
      Budget budget = new Budget();
      List<String> columns = null;
      if (kind == 1) {
        int n = input.readInt();
        checkCount(n, 2000, input.available());
        budget.add(32L * n);
        columns = new ArrayList<>(n);
        for (int i = 0; i < n; i++) columns.add(string(input, budget));
      }
      int width = input.readInt(), count = input.readInt();
      checkCount(width, 2000, Integer.MAX_VALUE);
      checkCount(count, 1000000, input.available() + 1);
      if (columns != null && columns.size() != width)
        throw new IOException("SQL column count mismatch");
      if ((long)width * count > input.available())
        throw new IOException("Truncated SQL cells");
      budget.add((long)count * (32L + width * 32L));
      List<List<Object>> rows = new ArrayList<>(count);
      for (int row = 0; row < count; row++) {
        List<Object> values = new ArrayList<>(width);
        for (int col = 0; col < width; col++) {
          switch (input.readUnsignedByte()) {
          case 0: values.add(null); break;
          case 1: values.add(input.readLong()); break;
          case 2:
            double value = Double.longBitsToDouble(input.readLong());
            if (!Double.isFinite(value)) throw new IOException("Non-finite SQL REAL");
            values.add(value); break;
          case 3: values.add(string(input, budget)); break;
          case 4: values.add(bytes(input, budget, false)); break;
          default: throw new IOException("Invalid SQL cell tag");
          }
        }
        rows.add(Collections.unmodifiableList(values));
      }
      if (input.available() != 0) throw new IOException("Trailing SQL row bytes");
      Object result = Collections.unmodifiableList(rows);
      if (columns != null) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("columns", Collections.unmodifiableList(columns));
        map.put("rows", result);
        result = map;
      }
      return new Reply(id, result);
    } finally { Arrays.fill(frame, (byte)0); }
  }
  private static void checkCount(int n, int max, int available) throws IOException {
    if (n < 0 || n > max || n > available) throw new IOException("Invalid SQL dimension");
  }
  private static byte[] bytes(DataInputStream in, Budget budget, boolean text) throws IOException {
    int n = in.readInt();
    checkCount(n, SqlWire.MAX_FRAME, in.available());
    budget.add(n * (text ? 2L : 1L));
    byte[] b = new byte[n];
    in.readFully(b);
    return b;
  }
  private static String string(DataInputStream in, Budget budget) throws IOException {
    byte[] b = bytes(in, budget, true);
    try { return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString(); }
    finally { Arrays.fill(b, (byte)0); }
  }
}
