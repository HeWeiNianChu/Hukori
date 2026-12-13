package com.hewei.hukori.sql;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

public final class SqlWire {
  public static final int MAX_FRAME = 64 * 1024 * 1024;
  private SqlWire() {}
  public static JSONObject read(DataInputStream input) throws Exception {
    return readJson(input, input.readInt());
  }
  static JSONObject readJson(DataInputStream input, int size) throws Exception {
    if (size < 2 || size > MAX_FRAME)
      throw new IOException("SQL frame exceeds budget");
    byte[] bytes = new byte[size];
    input.readFully(bytes);
    try {
      return new JSONObject(new String(bytes, StandardCharsets.UTF_8));
    } finally {
      Arrays.fill(bytes, (byte)0);
    }
  }
  public static void write(DataOutputStream output, JSONObject message)
      throws Exception {
    byte[] bytes = message.toString().getBytes(StandardCharsets.UTF_8);
    try {
      if (bytes.length > MAX_FRAME)
        throw new IOException("SQL frame exceeds budget");
      synchronized (output) {
        output.writeInt(bytes.length);
        output.write(bytes);
        output.flush();
      }
    } finally {
      Arrays.fill(bytes, (byte)0);
    }
  }
  public static Object encode(Object value) throws JSONException {
    if (value == null)
      return JSONObject.NULL;
    if (value instanceof SqlResult)
      return encode(((SqlResult)value).asMap());
    if (value instanceof byte[])
      return new JSONObject().put(
          "$blob", Base64.getEncoder().encodeToString((byte[])value));
    if (value instanceof Long || value instanceof java.math.BigInteger) {
      long n = new java.math.BigInteger(value.toString()).longValueExact();
      return n > 9007199254740991L || n < -9007199254740991L
          ? new JSONObject().put("$i64", value.toString())
          : n;
    }
    if (value instanceof Map) {
      JSONObject out = new JSONObject();
      for (Map.Entry<?, ?> item : ((Map<?, ?>)value).entrySet())
        out.put(item.getKey().toString(), encode(item.getValue()));
      return out;
    }
    if (value instanceof Iterable) {
      JSONArray out = new JSONArray();
      for (Object item : (Iterable<?>)value)
        out.put(encode(item));
      return out;
    }
    if (value instanceof Object[]) {
      JSONArray out = new JSONArray();
      for (Object item : (Object[])value)
        out.put(encode(item));
      return out;
    }
    if (value instanceof Double || value instanceof Float) {
      double number = ((Number)value).doubleValue();
      if (!Double.isFinite(number))
        throw new IllegalArgumentException("SQL number must be finite");
      // Android JSONObject removes .0, which would silently turn REAL into
      // INTEGER.
      return new JSONObject().put("$f64", Double.toString(number));
    }
    if (value instanceof Number || value instanceof Boolean ||
        value instanceof String || value instanceof JSONObject ||
        value instanceof JSONArray)
      return value;
    throw new IllegalArgumentException("Unsupported SQL value: " +
                                       value.getClass().getName());
  }
  public static Object decode(Object value) throws JSONException {
    if (value == null || value == JSONObject.NULL)
      return null;
    if (value instanceof JSONObject) {
      JSONObject json = (JSONObject)value;
      if (json.length() == 1 && json.has("$i64"))
        return Long.valueOf(json.getString("$i64"));
      if (json.length() == 1 && json.has("$f64")) {
        double number = Double.parseDouble(json.getString("$f64"));
        if (!Double.isFinite(number))
          throw new IllegalArgumentException("SQL number must be finite");
        return number;
      }
      if (json.length() == 1 && json.has("$blob"))
        return Base64.getDecoder().decode(json.getString("$blob"));
      Map<String, Object> out = new LinkedHashMap<>();
      Iterator<String> names = json.keys();
      while (names.hasNext()) {
        String name = names.next();
        out.put(name, decode(json.get(name)));
      }
      return out;
    }
    if (value instanceof JSONArray) {
      List<Object> out = new ArrayList<>();
      JSONArray json = (JSONArray)value;
      for (int i = 0; i < json.length(); i++)
        out.add(decode(json.get(i)));
      return Collections.unmodifiableList(out);
    }
    if (value instanceof Integer)
      return ((Integer)value).longValue();
    return value;
  }
  public static Object[] arguments(JSONArray array) throws JSONException {
    if (array == null)
      return new Object[0];
    Object[] values = new Object[array.length()];
    for (int i = 0; i < values.length; i++)
      values[i] = decode(array.get(i));
    return values;
  }
  public static byte[] key(JSONObject options) throws JSONException {
    Object value = decode(options.opt("key"));
    if (value == null)
      return new byte[0];
    if (value instanceof byte[])
      return (byte[])value;
    if (value instanceof String)
      return ((String)value).getBytes(StandardCharsets.UTF_8);
    throw new IllegalArgumentException("SQL key must be text or byte[]");
  }
  public static int profile(JSONObject options) {
    String value = options.optString("profile", "plain");
    if (value.equals("plain"))
      return 0;
    if (value.matches("sqlcipher[1-4]"))
      return value.charAt(value.length() - 1) - '0';
    throw new IllegalArgumentException(
        "profile must be plain or sqlcipher1..sqlcipher4");
  }
  public static String[] settings(JSONObject options) throws JSONException {
    JSONObject settings = options.optJSONObject("cipher");
    if (settings == null)
      return new String[0];
    List<String> values = new ArrayList<>();
    Iterator<String> names = settings.keys();
    while (names.hasNext()) {
      String name = names.next();
      values.add(name + "=" + decode(settings.get(name)));
    }
    return values.toArray(new String[0]);
  }
}
