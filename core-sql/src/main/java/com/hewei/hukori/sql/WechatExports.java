package com.hewei.hukori.sql;

import android.util.JsonWriter;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.json.*;

/** Executes only inside the SQL worker. No filesystem scan or script callbacks. */
final class WechatExports {
  private final long db;
  private final JSONObject opts;
  private final Runnable check;
  private final Map<String, Set<String>> schemas = new HashMap<>();
  private final List<String> talkers = new ArrayList<>();
  private final Map<String, Long> statuses = new LinkedHashMap<>();
  private final List<Path> ownedFiles = new ArrayList<>();
  private long from = Long.MIN_VALUE, to = Long.MAX_VALUE;
  private boolean filterFrom, filterTo;
  private WechatExports(long db, JSONObject opts, Runnable check) throws Exception {
    this.db = db; this.opts = opts; this.check = check;
    for (String key : Arrays.asList("talkers", "datasets"))
      if (!opts.isNull(key) && !(opts.get(key) instanceof JSONArray))
        throw new IllegalArgumentException(key + " must be an array");
    if (!opts.isNull("mediaRoots") && !(opts.get("mediaRoots") instanceof JSONObject))
      throw new IllegalArgumentException("mediaRoots must be an object");
    JSONArray names = opts.optJSONArray("talkers");
    if (names != null) {
      if (names.length() > 4096) throw new IllegalArgumentException("Too many selected conversations");
      for (int i = 0; i < names.length(); i++) {
        if (!(names.get(i) instanceof String)) throw new IllegalArgumentException("Conversation IDs must be strings");
        String name = names.getString(i);
        if (name.isEmpty() || name.length() > 1024) throw new IllegalArgumentException("Invalid conversation ID");
        talkers.add(name);
      }
    }
    filterFrom = !opts.isNull("fromTime"); filterTo = !opts.isNull("toTime");
    if (filterFrom) from = exactLong(opts.get("fromTime"));
    if (filterTo) to = exactLong(opts.get("toTime"));
    if (from >= to) throw new IllegalArgumentException("fromTime must be less than toTime");
  }
  private static long exactLong(Object value) {
    try { return new java.math.BigDecimal(SqlWire.decode(value).toString()).longValueExact(); }
    catch (JSONException e) { throw new IllegalArgumentException("Invalid timestamp", e); }
  }
  static Map<String, Object> run(long db, JSONObject request, Runnable check) throws Exception {
    WechatExports job = new WechatExports(db, request.getJSONObject("options"), check);
    return job.export(Paths.get(request.getString("path")).toAbsolutePath(), request.optBoolean("contactsOnly"));
  }
  private Map<String, Object> export(Path destination, boolean contactsOnly) throws Exception {
    if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Output already exists");
    Path parent = destination.getParent();
    if (parent == null || !Files.isDirectory(parent)) throw new IOException("Output parent is unavailable");
    List<String> datasets = new ArrayList<>();
    if (contactsOnly) datasets.add("contacts");
    else {
      JSONArray selected = opts.optJSONArray("datasets");
      if (selected == null) datasets.addAll(Arrays.asList("contacts", "conversations", "messages", "media"));
      else for (int i = 0; i < selected.length(); i++) {
        String item = selected.getString(i);
        if (!Arrays.asList("contacts", "conversations", "messages", "media").contains(item) || datasets.contains(item))
          throw new IllegalArgumentException("Unknown or duplicate export dataset");
        datasets.add(item);
      }
      if (datasets.isEmpty()) throw new IllegalArgumentException("No export dataset selected");
    }
    Path stage = contactsOnly ? Files.createTempFile(parent, ".hukori-contacts-", ".jsonl") :
        Files.createTempDirectory(parent, ".hukori-wechat-");
    boolean published = false, transaction = false;
    Throwable failure = null;
    Map<String, Object> result = new LinkedHashMap<>(), counts = new LinkedHashMap<>();
    long started = System.currentTimeMillis();
    try {
      exec("BEGIN"); transaction = true;
      // Fix one snapshot before selecting schemas and reading multiple datasets.
      rows("SELECT name FROM sqlite_schema LIMIT 1", new Object[0], (names, row) -> {});
      if (datasets.contains("contacts")) require("rcontact", "username");
      if (datasets.contains("conversations")) require("rconversation", "username");
      if (datasets.contains("messages") || datasets.contains("media")) require("message", "msgId", "talker", "createTime");
      for (String dataset : datasets) {
        check.run();
        Path file = contactsOnly ? stage : stage.resolve(dataset + ".jsonl");
        if (!contactsOnly) ownedFiles.add(file);
        long count;
        if (dataset.equals("contacts")) count = contacts(file);
        else if (dataset.equals("conversations")) count = raw(file, "rconversation", "username", false);
        else if (dataset.equals("messages")) count = raw(file, "message", "talker", true);
        else count = media(file);
        counts.put(dataset, count);
      }
      exec("COMMIT"); transaction = false;
      result.put("path", destination.toString());
      result.put("adapter", "enmicromsg-legacy-v1");
      result.put("counts", counts);
      result.put("mediaStatuses", statuses);
      result.put("snapshotStartedAt", started);
      result.put("finishedAt", System.currentTimeMillis());
      result.put("mediaConsistency", "File status observed during export, outside SQLite snapshot");
      if (contactsOnly) result.put("rows", counts.get("contacts"));
      else {
        Path manifest = stage.resolve("manifest.json"); ownedFiles.add(manifest);
        try (Sink sink = new Sink(manifest)) { value(sink.json, result); sink.sync(); }
      }
      check.run();
      SqlNative.publish(stage.toString(), destination.toString()); published = true;
      return result;
    } catch (Exception | Error e) { failure = e; throw e; }
    finally {
      if (transaction) try {
        SqlNative.start(db); exec("ROLLBACK");
      } catch (Throwable cleanup) { if (failure != null) failure.addSuppressed(cleanup); }
      if (!published) {
        for (Path file : ownedFiles) try { Files.deleteIfExists(file); }
        catch (IOException cleanup) { if (failure != null) failure.addSuppressed(cleanup); }
        try { Files.deleteIfExists(stage); }
        catch (IOException cleanup) { if (failure != null) failure.addSuppressed(cleanup); }
      }
    }
  }
  private void exec(String sql) { SqlNative.script(db, sql); }
  private Set<String> schema(String table) throws Exception {
    Set<String> known = schemas.get(table);
    if (known != null) return known;
    Set<String> names = new LinkedHashSet<>();
    rows("PRAGMA table_xinfo(" + SqlSession.quote(table) + ")", new Object[0], (columns, row) -> {
      for (int i = 0; i < columns.length; i++) if (columns[i].equals("name")) names.add((String)row[i]);
    });
    schemas.put(table, names);
    return names;
  }
  private void require(String table, String... fields) throws Exception {
    if (!schema(table).containsAll(Arrays.asList(fields)))
      throw new IllegalArgumentException("Unsupported WeChat schema: " + table + " requires " + Arrays.toString(fields));
  }
  private interface Row { void accept(String[] columns, Object[] values) throws Exception; }
  private long rows(String sql, Object[] args, Row consumer) throws Exception {
    long statement = SqlNative.prepare(db, sql), count = 0;
    try {
      SqlNative.bind(db, statement, args);
      String[] names = SqlNative.columns(db, statement);
      while (true) {
        check.run();
        Object[][] page = SqlNative.fetch(db, statement, 512, 1024 * 1024);
        if (page.length == 0) return count;
        for (Object[] row : page) { check.run(); consumer.accept(names, row); count++; }
      }
    } finally { SqlNative.finish(db, statement); }
  }
  private String filter(String field, boolean time, List<Object> args) {
    StringBuilder where = new StringBuilder("1");
    if (!talkers.isEmpty()) {
      where.append(" AND ").append(field).append(" IN (");
      for (int i = 0; i < talkers.size(); i++) { if (i != 0) where.append(','); where.append('?'); args.add(talkers.get(i)); }
      where.append(')');
    }
    if (time && filterFrom) { where.append(" AND m.createTime>=?"); args.add(from); }
    if (time && filterTo) { where.append(" AND m.createTime<?"); args.add(to); }
    return where.toString();
  }
  private long raw(Path file, String table, String owner, boolean time) throws Exception {
    List<Object> args = new ArrayList<>();
    String sql = "SELECT m.* FROM " + SqlSession.quote(table) + " m WHERE " + filter("m." + owner, time, args) +
        " ORDER BY m.rowid";
    return SqlNative.export(db, sql, args.toArray(), file.toString(), "jsonl");
  }
  private long contacts(Path file) throws Exception {
    Set<String> fields = schema("rcontact");
    String[] source = {"username","alias","conRemark","nickname","type","verifyFlag","chatroomFlag","deleteFlag","encryptUsername","contactLabelIds","pyInitial","quanPin","conRemarkPYFull","conRemarkPYShort","smallHeadImgUrl","bigHeadImgUrl"};
    String[] target = {"username","alias","remark","nickname","type","verifyFlag","chatroomFlag","deleteFlag","encryptUsername","contactLabelIds","pyInitial","quanPin","remarkPyFull","remarkPyShort","smallHeadImgUrl","bigHeadImgUrl"};
    List<String> select = new ArrayList<>();
    for (int i = 0; i < source.length; i++) if (fields.contains(source[i])) select.add("c." + SqlSession.quote(source[i]) + " AS " + SqlSession.quote(target[i]));
    boolean gender = opts.optBoolean("includeGender", true), lvbuff = opts.optBoolean("includeLvbuff", false);
    if ((gender || lvbuff) && fields.contains("lvbuff")) select.add("c.lvbuff AS _lvbuff");
    String join = "";
    if (opts.optBoolean("includeAvatar", true)) {
      Set<String> avatars = schema("img_flag"); String key = null;
      for (String candidate : Arrays.asList("username", "userName", "usrName")) if (avatars.contains(candidate)) { key = candidate; break; }
      if (key != null) {
        String quoted = SqlSession.quote(key);
        join = " LEFT JOIN (SELECT " + quoted + " AS owner,MIN(rowid) AS firstId FROM img_flag GROUP BY " + quoted + ") ak ON ak.owner=c.username LEFT JOIN img_flag a ON a.rowid=ak.firstId";
        for (String field : avatars) if (!field.equals(key)) select.add("a." + SqlSession.quote(field) + " AS " + SqlSession.quote("_avatar_" + field));
      }
    }
    List<Object> args = new ArrayList<>();
    String where = filter("c.username", false, args) + " AND c.username IS NOT NULL AND c.username<>''";
    // Preserve the shipped contacts sample's filters and aliases.
    where += " AND c.username NOT GLOB 'fake_*' AND c.username NOT GLOB 'gh_*' AND c.username NOT GLOB 'ww_*' AND c.username NOT GLOB 'wxwork_*' AND c.username NOT GLOB '*@chatroom' AND c.username NOT GLOB '*@broadcast' AND c.username NOT GLOB '*@openim' AND c.username NOT IN ('floatbottle','weixin','qmessage','fmessage','qqmail','medianote','filehelper','newsapp','blogapp','helper_entry')";
    if (opts.optBoolean("friendsOnly", true)) {
      if (fields.contains("type")) where += " AND (c.type IS NULL OR (c.type & 1)<>0)";
      if (fields.contains("verifyFlag")) where += " AND (c.verifyFlag IS NULL OR c.verifyFlag=0)";
    }
    try (Sink sink = new Sink(file)) {
      long count = rows("SELECT " + String.join(",", select) + " FROM rcontact c" + join + " WHERE " + where + " ORDER BY c.rowid", args.toArray(), (names, row) -> {
        Map<String, Object> contact = new LinkedHashMap<>(), avatar = new LinkedHashMap<>();
        for (int i = 0; i < names.length; i++) {
          Object item = row[i]; String name = names[i];
          if (name.equals("_lvbuff")) {
            if (item instanceof byte[]) {
              Integer sex = gender ? gender((byte[])item) : null;
              if (sex != null) { contact.put("genderCode", sex); contact.put("gender", sex == 1 ? "male" : sex == 2 ? "female" : "unknown"); }
              if (lvbuff && ((byte[])item).length > 0) contact.put("lvbuffBase64", Base64.getEncoder().encodeToString((byte[])item));
            }
          } else if (name.startsWith("_avatar_")) {
            if (item != null && !item.equals("")) avatar.put(name.substring(8), item instanceof byte[] ? Base64.getEncoder().encodeToString((byte[])item) : item);
          } else if (item != null && (!item.equals("") || Arrays.asList("type","verifyFlag","chatroomFlag","deleteFlag").contains(name))) contact.put(name, item);
        }
        if (!avatar.isEmpty()) contact.put("avatar", avatar);
        sink.line(contact);
      });
      sink.sync(); return count;
    }
  }
  static Integer gender(byte[] data) {
    if (data.length < 2 || data[0] != 123 || data[data.length - 1] != 125) return null;
    int[] types = {1,1,0,3,1,0,0,1,1,0,0,1,1,0,0,0,0,1,1,0,1,0,0,1,1,0,0,0,0,0,0,0,0,1,0,1,0,1,3,3};
    Integer result = null;
    try {
      ByteBuffer b = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN); b.position(1);
      for (int i = 0; i < types.length; i++) {
        if (b.remaining() <= 1) return result;
        if (types[i] == 1) { int n = b.getInt(); if (i == 1) result = n; }
        else if (types[i] == 3) b.getLong();
        else { int n = b.getShort(); if (n < 0 || n > 3072 || b.remaining() < n) return result; b.position(b.position() + n); }
      }
    } catch (BufferUnderflowException | IllegalArgumentException ignored) { return null; }
    return result;
  }
  private long media(Path file) throws Exception {
    Set<String> message = schema("message"), images = schema("ImgInfo2");
    boolean imageJoin = message.contains("msgSvrId") && images.containsAll(Arrays.asList("msgSvrId", "bigImgPath"));
    String optional = message.contains("imgPath") ? "m.imgPath" : "NULL";
    String sql = "SELECT m.rowid,m.msgId,m.talker,m.createTime," + (message.contains("type") ? "m.type" : "NULL") + "," + optional + "," +
        (imageJoin ? "i.bigImgPath" : "NULL") + " FROM message m";
    if (imageJoin) sql += " LEFT JOIN ImgInfo2 i ON i.msgSvrId=m.msgSvrId";
    List<Object> args = new ArrayList<>();
    sql += " WHERE " + filter("m.talker", true, args) + " ORDER BY m.rowid";
    long[] count = {0};
    Object[] owner = {null};
    Set<String> emitted = new HashSet<>();
    try (Sink sink = new Sink(file)) {
      rows(sql, args.toArray(), (names, row) -> {
        if (!Objects.equals(owner[0], row[0])) { owner[0] = row[0]; emitted.clear(); }
        int kind = row[4] instanceof Number ? ((Number)row[4]).intValue() & 65535 : -1;
        String type = kind == 3 ? "image" : kind == 34 ? "voice" : kind == 43 || kind == 62 ? "video" : kind == 49 ? "attachment" : "unknown";
        if (kind == 1 || kind == 10000 || kind == 10002) return;
        if (row[5] == null && row[6] == null && type.equals("unknown")) return;
        Set<String> refs = new LinkedHashSet<>();
        if (row[5] instanceof String && !((String)row[5]).isEmpty()) refs.add((String)row[5]);
        if (row[6] instanceof String && !((String)row[6]).isEmpty()) refs.add((String)row[6]);
        if (refs.isEmpty()) refs.add("");
        for (String ref : refs) {
          if (!emitted.add(ref)) continue;
          if (emitted.size() > 1024) throw new IOException("Media references for one message exceed budget");
          Map<String, Object> item = new LinkedHashMap<>();
          item.put("msgId", row[1] == null ? null : row[1].toString()); item.put("talker", row[2]); item.put("createTime", row[3]);
          item.put("kind", type); item.put("reference", ref);
          item.put("source", Objects.equals(ref, row[6]) ? "ImgInfo2.bigImgPath" : "message.imgPath");
          locate(item, type, ref); sink.line(item); count[0]++;
        }
      });
      sink.sync(); return count[0];
    }
  }
  private void locate(Map<String, Object> item, String kind, String reference) throws Exception {
    String relative = reference;
    String status = "unresolved", basis = "raw-reference";
    if (kind.equals("image") && !reference.contains("/") && !reference.startsWith("THUMBNAIL") && reference.length() >= 4 && !reference.contains(":")) {
      String hash = reference.startsWith("th_") ? reference.substring(3) : reference;
      if (hash.length() >= 4) { relative = hash.substring(0,2) + "/" + hash.substring(2,4) + "/" + reference; basis = "legacy-image2-shards"; }
    }
    JSONObject roots = opts.optJSONObject("mediaRoots");
    String rootValue = roots == null ? "" : roots.optString(kind, "");
    boolean resolvable = !relative.isEmpty() && !reference.startsWith("THUMBNAIL") && !reference.contains("://") && !kind.equals("unknown") && !kind.equals("attachment");
    // Voice/video opaque names require version-specific transforms; never guess extensions/hashes.
    if (!kind.equals("image") && !reference.contains("/")) resolvable = false;
    item.put("relativePath", relative); item.put("mapping", basis);
    if (resolvable && rootValue.isEmpty()) status = "notChecked";
    else if (resolvable) {
      Path root = Paths.get(rootValue).toAbsolutePath().normalize();
      Path candidate = root.resolve(relative).normalize();
      if (candidate.startsWith(root)) {
        item.put("path", candidate.toString());
        try {
          Path realRoot = root.toRealPath(), realFile = candidate.toRealPath();
          if (realFile.startsWith(realRoot)) {
            java.nio.file.attribute.BasicFileAttributes attrs = Files.readAttributes(realFile, java.nio.file.attribute.BasicFileAttributes.class);
            status = attrs.isRegularFile() ? "present" : "unresolved";
            if (attrs.isRegularFile()) item.put("bytes", attrs.size());
          }
        } catch (NoSuchFileException e) { status = "missing"; }
        catch (AccessDeniedException | SecurityException e) { status = "permissionDenied"; }
        catch (IOException e) { status = "unresolved"; }
      }
    }
    item.put("status", status); statuses.put(status, statuses.getOrDefault(status, 0L) + 1);
  }
  private static final class Sink implements AutoCloseable {
    final FileOutputStream file;
    final BufferedWriter text;
    JsonWriter json;
    Sink(Path path) throws IOException {
      file = new FileOutputStream(path.toFile());
      text = new BufferedWriter(new OutputStreamWriter(file, StandardCharsets.UTF_8), 65536);
      json = new JsonWriter(text); json.setLenient(true);
    }
    void line(Object item) throws IOException { json = new JsonWriter(text); json.setLenient(true); value(json, item); text.write('\n'); }
    void sync() throws IOException { json.flush(); text.flush(); file.getFD().sync(); }
    // Empty datasets are valid JSONL files. JsonWriter.close rejects an empty
    // top-level document, while the shared text writer still owns/flushes the FD.
    @Override public void close() throws IOException { text.close(); }
  }
  private static void value(JsonWriter out, Object item) throws IOException {
    if (item == null) out.nullValue();
    else if (item instanceof Map) {
      out.beginObject();
      for (Map.Entry<?, ?> entry : ((Map<?, ?>)item).entrySet()) { out.name(entry.getKey().toString()); value(out, entry.getValue()); }
      out.endObject();
    } else if (item instanceof byte[]) {
      out.beginObject().name("$blob").value(Base64.getEncoder().encodeToString((byte[])item)).endObject();
    } else if (item instanceof Long && (((Long)item) > 9007199254740991L || ((Long)item) < -9007199254740991L)) {
      out.beginObject().name("$i64").value(item.toString()).endObject();
    } else if (item instanceof Number) out.value((Number)item);
    else if (item instanceof Boolean) out.value((Boolean)item);
    else out.value(item.toString());
  }
}
