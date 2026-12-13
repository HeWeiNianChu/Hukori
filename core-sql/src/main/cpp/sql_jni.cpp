#include "sqlcipher_api.h"
#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <jni.h>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <unordered_map>
#include <unordered_set>
#include <vector>
#ifdef __ANDROID__
#include <sys/fsuid.h>
#include <sys/xattr.h>
#endif

namespace {
struct Failure : std::runtime_error {
  int code;
  Failure(int c, const std::string &m) : runtime_error(m), code(c) {}
};
void require(bool ok, const char *message) {
  if (!ok)
    throw Failure(ERROR, message);
}
std::string text(JNIEnv *e, jstring s) {
  if (!s)
    return {};
  const jchar *p = e->GetStringChars(s, nullptr);
  if (!p)
    throw Failure(NOMEM, "UTF allocation failed");
  const int n = e->GetStringLength(s);
  std::string out;
  out.reserve(n * 2);
  for (int i = 0; i < n; ++i) {
    uint32_t c = p[i];
    if (c >= 0xd800 && c <= 0xdbff && i + 1 < n && p[i + 1] >= 0xdc00 &&
        p[i + 1] <= 0xdfff)
      c = 0x10000 + ((c - 0xd800) << 10) + (p[++i] - 0xdc00);
    if (c < 0x80)
      out.push_back(c);
    else if (c < 0x800) {
      out.push_back(0xc0 | (c >> 6));
      out.push_back(0x80 | (c & 63));
    } else if (c < 0x10000) {
      out.push_back(0xe0 | (c >> 12));
      out.push_back(0x80 | ((c >> 6) & 63));
      out.push_back(0x80 | (c & 63));
    } else {
      out.push_back(0xf0 | (c >> 18));
      out.push_back(0x80 | ((c >> 12) & 63));
      out.push_back(0x80 | ((c >> 6) & 63));
      out.push_back(0x80 | (c & 63));
    }
  }
  e->ReleaseStringChars(s, p);
  return out;
}
jstring javaText(JNIEnv *e, const char *p, int n = -1) {
  if (!p)
    return nullptr;
  if (n < 0)
    n = std::strlen(p);
  std::vector<jchar> out;
  out.reserve(n);
  for (int i = 0; i < n;) {
    uint32_t c = static_cast<unsigned char>(p[i++]);
    int tail = 0;
    if (c >= 0xf0) {
      c &= 7;
      tail = 3;
    } else if (c >= 0xe0) {
      c &= 15;
      tail = 2;
    } else if (c >= 0xc0) {
      c &= 31;
      tail = 1;
    }
    while (tail-- && i < n)
      c = (c << 6) | (static_cast<unsigned char>(p[i++]) & 63);
    if (c > 0xffff) {
      c -= 0x10000;
      out.push_back(0xd800 | (c >> 10));
      out.push_back(0xdc00 | (c & 1023));
    } else
      out.push_back(c);
  }
  return e->NewString(out.data(), out.size());
}
std::vector<unsigned char> bytes(JNIEnv *e, jbyteArray b) {
  std::vector<unsigned char> out(b ? e->GetArrayLength(b) : 0);
  if (!out.empty())
    e->GetByteArrayRegion(b, 0, out.size(),
                          reinterpret_cast<jbyte *>(out.data()));
  return out;
}
void wipe(std::vector<unsigned char> &b) {
  volatile unsigned char *p = b.data();
  for (size_t i = 0; i < b.size(); ++i)
    p[i] = 0;
}
struct Secret {
  std::vector<unsigned char> data;
  ~Secret() { wipe(data); }
};
struct Statement {
  sqlite3_stmt *value = nullptr;
  bool done = false, pending = false;
  ~Statement() {
    if (value)
      sqlite3_finalize(value);
  }
};
struct Session {
  std::recursive_mutex operation;
  std::mutex life;
  sqlite3 *db = nullptr;
  std::atomic<bool> cancelled{false};
  bool live = false, trusted = false, scriptMode = false;
  uid_t uid = getuid();
  gid_t gid = getgid();
  std::string label;
  std::unordered_map<int64_t, std::unique_ptr<Statement>> statements;
  ~Session() {
    statements.clear();
    if (db)
      sqlite3_close_v2(db);
  }
  void check() {
    if (cancelled)
      throw Failure(INTERRUPT, "SQL execution cancelled");
  }
};
std::mutex registryMutex;
std::unordered_map<int64_t, std::shared_ptr<Session>> sessions;
std::atomic<int64_t> ids{1};
auto get(int64_t id) {
  std::lock_guard<std::mutex> l(registryMutex);
  auto i = sessions.find(id);
  if (i == sessions.end())
    throw Failure(ERROR, "SQL session is closed");
  return i->second;
}
Statement &statement(Session &s, int64_t id) {
  auto i = s.statements.find(id);
  if (i == s.statements.end())
    throw Failure(ERROR, "SQL statement is closed");
  return *i->second;
}
void checked(Session &s, int rc) {
  if (rc != OK && rc != ROW && rc != DONE)
    throw Failure(sqlite3_extended_errcode(s.db), sqlite3_errmsg(s.db));
  s.check();
}
struct Identity {
#ifdef __ANDROID__
  uid_t oldUid;
  gid_t oldGid;
  bool changed = false;
  std::string oldLabel;
  int attr = -1;
  explicit Identity(Session &s) {
    if (getuid() != 0 || !s.live)
      return;
    if (!s.label.empty()) {
      attr = ::open("/proc/thread-self/attr/fscreate", O_RDWR | O_CLOEXEC);
      if (attr < 0)
        throw Failure(ERROR, "Cannot preserve database security label");
      char b[512];
      ssize_t n = read(attr, b, sizeof(b));
      if (n > 0)
        oldLabel.assign(b, n);
      if (write(attr, s.label.data(), s.label.size()) < 0) {
        ::close(attr);
        attr = -1;
        throw Failure(ERROR, "Cannot preserve database security label");
      }
    }
    oldGid = setfsgid(s.gid);
    oldUid = setfsuid(s.uid);
    changed = true;
    if (static_cast<uid_t>(setfsuid(-1)) != s.uid) {
      restore();
      throw Failure(ERROR, "Cannot use database file owner");
    }
  }
  void restore() {
    if (changed) {
      setfsuid(oldUid);
      setfsgid(oldGid);
      changed = false;
    }
    if (attr >= 0) {
      write(attr, oldLabel.empty() ? "\0" : oldLabel.data(),
            oldLabel.empty() ? 1 : oldLabel.size());
      ::close(attr);
      attr = -1;
    }
  }
  ~Identity() { restore(); }
#else
  explicit Identity(Session &) {}
#endif
};
struct Lease {
  std::shared_ptr<Session> s;
  std::unique_lock<std::recursive_mutex> lock;
  Identity identity;
  explicit Lease(int64_t id) : s(get(id)), lock(s->operation), identity(*s) {
    require(s->db, "SQL session is closed");
    s->check();
  }
};
struct Trusted {
  Session &s;
  bool before;
  explicit Trusted(Session &x) : s(x), before(x.trusted) { s.trusted = true; }
  ~Trusted() { s.trusted = before; }
};
int progress(void *v) {
  return static_cast<Session *>(v)->cancelled.load() ? 1 : 0;
}
bool equal(const char *a, const char *b) { return a && strcasecmp(a, b) == 0; }
int authorize(void *p, int op, const char *a, const char *b, const char *,
              const char *) {
  auto &s = *static_cast<Session *>(p);
  if (s.trusted)
    return OK;
  if (op == AUTH_ATTACH || op == AUTH_DETACH)
    return DENY;
  if (op == AUTH_PRAGMA && equal(a, "writable_schema") && b)
    return DENY;
  if (op == AUTH_FUNCTION &&
      (equal(b, "load_extension") || equal(b, "sqlcipher_export")))
    return DENY;
  if (op == AUTH_PRAGMA && b) {
    if (equal(a, "key") || equal(a, "rekey") ||
        (a && strncasecmp(a, "cipher_", 7) == 0))
      return DENY;
    if (s.live && (equal(a, "journal_mode") || equal(a, "locking_mode") ||
                   equal(a, "writable_schema") || equal(a, "synchronous") ||
                   equal(a, "wal_checkpoint") || equal(a, "page_size") ||
                   equal(a, "auto_vacuum")))
      return DENY;
  }
  return OK;
}
void internal(Session &s, const std::string &sql) {
  Trusted trust(s);
  checked(s, sqlite3_exec(s.db, sql.c_str(), nullptr, nullptr, nullptr));
}
std::string quote(const std::string &v, char c = '\'') {
  std::string r(1, c);
  for (char b : v) {
    r += b;
    if (b == c)
      r += c;
  }
  return r + c;
}
std::unique_ptr<Statement> prepare(Session &s, const std::string &sql,
                                   bool single = true) {
  s.check();
  require(sql.find('\0') == std::string::npos, "SQL contains NUL");
  auto st = std::make_unique<Statement>();
  const char *tail = nullptr;
  checked(s, sqlite3_prepare_v3(s.db, sql.c_str(), sql.size(), 1, &st->value,
                                &tail));
  require(st->value, "SQL is empty");
  if (single) {
    while (tail && *tail) {
      sqlite3_stmt *extra = nullptr;
      const char *next = nullptr;
      int rc = sqlite3_prepare_v3(s.db, tail, -1, 0, &extra, &next);
      if (extra) {
        sqlite3_finalize(extra);
        throw Failure(ERROR, "Use script() for multiple statements");
      }
      checked(s, rc);
      if (next == tail)
        break;
      tail = next;
    }
  }
  return st;
}
void configure(Session &s, int profile, const std::vector<std::string> &opts,
               const std::string &schema = "") {
  const std::string prefix = schema.empty() ? "" : schema + ".";
  require(profile >= 0 && profile <= 4, "Invalid cipher profile");
  if (profile)
    internal(s, "PRAGMA " + prefix +
                    "cipher_compatibility=" + std::to_string(profile));
  for (const auto &v : opts) {
    auto p = v.find('=');
    require(p != std::string::npos, "Invalid cipher setting");
    auto key = v.substr(0, p), value = v.substr(p + 1);
    bool number = !value.empty() &&
                  value.find_first_not_of("0123456789") == std::string::npos;
    bool valid =
        ((key == "cipher_page_size" || key == "kdf_iter" ||
          key == "cipher_plaintext_header_size") &&
         number) ||
        (key == "cipher_use_hmac" && (value == "0" || value == "1")) ||
        (key == "cipher_hmac_algorithm" &&
         (value == "HMAC_SHA1" || value == "HMAC_SHA256" ||
          value == "HMAC_SHA512")) ||
        (key == "cipher_kdf_algorithm" &&
         (value == "PBKDF2_HMAC_SHA1" || value == "PBKDF2_HMAC_SHA256" ||
          value == "PBKDF2_HMAC_SHA512"));
    require(valid, "Invalid cipher setting");
    internal(s, "PRAGMA " + prefix + key + "=" + value);
  }
}
std::vector<std::string> settings(JNIEnv *e, jobjectArray values) {
  std::vector<std::string> out;
  if (values)
    for (int i = 0; i < e->GetArrayLength(values); ++i) {
      auto v = (jstring)e->GetObjectArrayElement(values, i);
      out.push_back(text(e, v));
      e->DeleteLocalRef(v);
    }
  return out;
}
std::shared_ptr<Session> openDb(const std::string &path,
                                const std::vector<unsigned char> &key,
                                int profile, bool writable, bool create,
                                bool live,
                                const std::vector<std::string> &opts) {
  require(!path.empty() && path.find('\0') == std::string::npos,
          "Invalid database path");
  require(!create || writable, "Creating a database requires write access");
  require((profile == 0) == key.empty(),
          "Encrypted databases require a nonempty key and cipher profile");
  auto s = std::make_shared<Session>();
  s->live = live;
  struct stat info {};
  if (live) {
    require(stat(path.c_str(), &info) == 0 && S_ISREG(info.st_mode),
            "Live database must already exist");
    s->uid = info.st_uid;
    s->gid = info.st_gid;
#ifdef __ANDROID__
    if (getuid() == 0) {
      char b[512];
      ssize_t n = getxattr(path.c_str(), "security.selinux", b, sizeof(b));
      if (n > 0)
        s->label.assign(b, strnlen(b, n));
      else
        throw Failure(ERROR, "Cannot read database security label");
    }
#endif
  }
  Identity identity(*s);
  int rc = sqlite3_open_v2(path.c_str(), &s->db,
                           (writable ? READWRITE : READONLY) |
                               (create ? CREATE : 0) | FULLMUTEX,
                           nullptr);
  if (rc != OK)
    throw Failure(rc, s->db ? sqlite3_errmsg(s->db) : "Cannot open database");
  sqlite3_extended_result_codes(s->db, 1);
  sqlite3_limit(s->db, 0, 64 * 1024 * 1024);
  sqlite3_limit(s->db, 1, 4 * 1024 * 1024);
  sqlite3_progress_handler(s->db, 2000, progress, s.get());
  if (!key.empty())
    checked(*s, sqlite3_key(s->db, key.data(), key.size()));
  configure(*s, profile, opts);
  internal(*s, "SELECT count(*) FROM sqlite_schema");
  sqlite3_set_authorizer(s->db, authorize, s.get());
  return s;
}
void bind(JNIEnv *e, Session &s, Statement &st, jobjectArray values) {
  int n = values ? e->GetArrayLength(values) : 0;
  require(n == sqlite3_bind_parameter_count(st.value),
          "SQL parameter count mismatch");
  sqlite3_reset(st.value);
  sqlite3_clear_bindings(st.value);
  st.done = false;
  st.pending = false;
  jclass str = e->FindClass("java/lang/String"),
         integer = e->FindClass("java/lang/Long"),
         number = e->FindClass("java/lang/Number"),
         boolType = e->FindClass("java/lang/Boolean"),
         blob = e->FindClass("[B");
  for (int i = 0; i < n; ++i) {
    jobject v = e->GetObjectArrayElement(values, i);
    int rc = OK;
    if (!v)
      rc = sqlite3_bind_null(st.value, i + 1);
    else if (e->IsInstanceOf(v, blob)) {
      auto data = bytes(e, (jbyteArray)v);
      rc = sqlite3_bind_blob(
          st.value, i + 1,
          data.empty() ? "" : reinterpret_cast<const char *>(data.data()),
          data.size(), transientDestructor());
    } else if (e->IsInstanceOf(v, str)) {
      auto t = text(e, (jstring)v);
      rc = sqlite3_bind_text(st.value, i + 1, t.data(), t.size(),
                             transientDestructor());
    } else if (e->IsInstanceOf(v, boolType)) {
      auto method = e->GetMethodID(boolType, "booleanValue", "()Z");
      rc = sqlite3_bind_int64(st.value, i + 1, e->CallBooleanMethod(v, method));
    } else if (e->IsInstanceOf(v, number)) {
      if (e->IsInstanceOf(v, integer)) {
        auto m = e->GetMethodID(number, "longValue", "()J");
        rc = sqlite3_bind_int64(st.value, i + 1, e->CallLongMethod(v, m));
      } else {
        auto m = e->GetMethodID(number, "doubleValue", "()D");
        double x = e->CallDoubleMethod(v, m);
        require(std::isfinite(x), "SQL number must be finite");
        rc = sqlite3_bind_double(st.value, i + 1, x);
      }
    } else {
      e->DeleteLocalRef(v);
      throw Failure(ERROR, "Unsupported SQL parameter type");
    }
    if (v)
      e->DeleteLocalRef(v);
    checked(s, rc);
  }
  e->DeleteLocalRef(str);
  e->DeleteLocalRef(integer);
  e->DeleteLocalRef(number);
  e->DeleteLocalRef(boolType);
  e->DeleteLocalRef(blob);
}
jobject cell(JNIEnv *e, sqlite3_stmt *st, int i) {
  int type = sqlite3_column_type(st, i);
  if (type == NIL)
    return nullptr;
  if (type == TEXT)
    return javaText(e, (const char *)sqlite3_column_text(st, i),
                    sqlite3_column_bytes(st, i));
  if (type == BLOB) {
    int size = sqlite3_column_bytes(st, i);
    auto b = e->NewByteArray(size);
    if (size)
      e->SetByteArrayRegion(b, 0, size,
                            (const jbyte *)sqlite3_column_blob(st, i));
    return b;
  }
  auto klass =
      e->FindClass(type == INTEGER ? "java/lang/Long" : "java/lang/Double");
  auto method = e->GetStaticMethodID(klass, "valueOf",
                                     type == INTEGER ? "(J)Ljava/lang/Long;"
                                                     : "(D)Ljava/lang/Double;");
  auto value = type == INTEGER
                   ? e->CallStaticObjectMethod(
                         klass, method, (jlong)sqlite3_column_int64(st, i))
                   : e->CallStaticObjectMethod(klass, method,
                                               sqlite3_column_double(st, i));
  e->DeleteLocalRef(klass);
  return value;
}
int64_t stepAll(Session &s, Statement &st) {
  s.check();
  int rc;
  do {
    rc = sqlite3_step(st.value);
    checked(s, rc);
  } while (rc == ROW);
  st.done = true;
  return sqlite3_changes64(s.db);
}
void failure(JNIEnv *e, const std::exception &err) {
  if (e->ExceptionCheck())
    return;
  auto *f = dynamic_cast<const Failure *>(&err);
  auto cls = e->FindClass("com/hewei/hukori/sql/SqlException");
  auto ctor = e->GetMethodID(cls, "<init>", "(ILjava/lang/String;)V");
  auto message = javaText(e, err.what());
  auto obj = e->NewObject(cls, ctor, f ? f->code : ERROR, message);
  e->Throw((jthrowable)obj);
}
struct Output {
  std::string path, temp;
  FILE *file = nullptr;
  bool published = false;
  explicit Output(const std::string &p) : path(p) {
    require(path.find('\0') == std::string::npos, "Invalid output path");
    temp = p + ".hukori-XXXXXX";
    std::vector<char> name(temp.begin(), temp.end());
    name.push_back(0);
    int fd = mkstemp(name.data());
    if (fd < 0)
      throw Failure(ERROR, "Cannot create output file");
    temp = name.data();
    file = fdopen(fd, "wb");
    if (!file) {
      ::close(fd);
      unlink(temp.c_str());
      throw Failure(ERROR, "Cannot open output stream");
    }
  }
  void write(const char *p, size_t size) {
    if (size && fwrite(p, 1, size, file) != size)
      throw Failure(ERROR, "Output write failed");
  }
  void write(const std::string &s) { write(s.data(), s.size()); }
  void publish() {
    if (file) {
      if (fflush(file) != 0 || fsync(fileno(file)) != 0)
        throw Failure(ERROR, "Output sync failed");
      if (fclose(file) != 0) {
        file = nullptr;
        throw Failure(ERROR, "Output close failed");
      }
      file = nullptr;
    }
#ifdef SYS_renameat2
    if (syscall(SYS_renameat2, AT_FDCWD, temp.c_str(), AT_FDCWD, path.c_str(),
                1) != 0)
      throw Failure(ERROR,
                    "Cannot publish output (destination must not exist)");
#else
    if (link(temp.c_str(), path.c_str()) != 0)
      throw Failure(ERROR,
                    "Cannot publish output (destination must not exist)");
    unlink(temp.c_str());
#endif
    published = true;
  }
  ~Output() {
    if (file)
      fclose(file);
    if (!published)
      unlink(temp.c_str());
    for (const char *suffix : {"-journal", "-wal", "-shm"})
      unlink((temp + suffix).c_str());
  }
};
void jsonString(Output &out, const char *v, int n) {
  out.write("\"", 1);
  const char *hex = "0123456789abcdef";
  int start = 0;
  for (int i = 0; i < n; ++i) {
    unsigned char c = v[i];
    if (c < 32 || c == '"' || c == '\\') {
      out.write(v + start, i - start);
      if (c < 32) {
        char b[] = {'\\', 'u', '0', '0', hex[c >> 4], hex[c & 15]};
        out.write(b, 6);
      } else {
        char b[] = {'\\', (char)c};
        out.write(b, 2);
      }
      start = i + 1;
    }
  }
  out.write(v + start, n - start);
  out.write("\"", 1);
}
std::string hexBlob(const void *data, int n) {
  static const char *digits = "0123456789abcdef";
  auto p = (const unsigned char *)data;
  std::string r;
  r.reserve(n * 2);
  for (int i = 0; i < n; ++i) {
    r += digits[p[i] >> 4];
    r += digits[p[i] & 15];
  }
  return r;
}
std::string base64(const void *data, int n) {
  const char *alpha =
      "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  auto p = (const unsigned char *)data;
  std::string out;
  out.reserve((n + 2) / 3 * 4);
  for (int i = 0; i < n; i += 3) {
    uint32_t v = (uint32_t)p[i] << 16;
    if (i + 1 < n)
      v |= (uint32_t)p[i + 1] << 8;
    if (i + 2 < n)
      v |= p[i + 2];
    out += alpha[v >> 18];
    out += alpha[(v >> 12) & 63];
    out += i + 1 < n ? alpha[(v >> 6) & 63] : '=';
    out += i + 2 < n ? alpha[v & 63] : '=';
  }
  return out;
}
std::string sqlValue(sqlite3_stmt *st, int col) {
  int t = sqlite3_column_type(st, col);
  if (t == NIL)
    return "NULL";
  if (t == BLOB)
    return "X'" +
           hexBlob(sqlite3_column_blob(st, col),
                   sqlite3_column_bytes(st, col)) +
           "'";
  if (t == INTEGER)
    return std::to_string(sqlite3_column_int64(st, col));
  if (t == FLOAT) {
    char b[64];
    double value = sqlite3_column_double(st, col);
    require(std::isfinite(value),
            "Non-finite SQL dump value; use database backup");
    snprintf(b, sizeof(b), "%.17g", value);
    std::string number = b;
    if (number.find_first_of(".eE") == std::string::npos)
      number += ".0";
    return number;
  }
  std::string v((const char *)sqlite3_column_text(st, col),
                sqlite3_column_bytes(st, col));
  if (v.find('\0') != std::string::npos)
    return "CAST(X'" + hexBlob(v.data(), v.size()) + "' AS TEXT)";
  return quote(v);
}
void jsonCell(Output &out, sqlite3_stmt *st, int c) {
  int t = sqlite3_column_type(st, c);
  if (t == NIL) {
    out.write("null");
    return;
  }
  if (t == BLOB) {
    out.write("{\"$blob\":");
    auto v = base64(sqlite3_column_blob(st, c), sqlite3_column_bytes(st, c));
    jsonString(out, v.data(), v.size());
    out.write("}");
    return;
  }
  if (t == INTEGER) {
    auto v = std::to_string(sqlite3_column_int64(st, c));
    if (sqlite3_column_int64(st, c) > 9007199254740991LL ||
        sqlite3_column_int64(st, c) < -9007199254740991LL) {
      out.write("{\"$i64\":");
      jsonString(out, v.data(), v.size());
      out.write("}");
    } else
      out.write(v);
    return;
  }
  if (t == FLOAT) {
    char b[64];
    double v = sqlite3_column_double(st, c);
    if (!std::isfinite(v))
      throw Failure(ERROR, "Non-finite number cannot be exported as JSON");
    snprintf(b, sizeof(b), "%.17g", v);
    std::string number = b;
    if (number.find_first_of(".eE") == std::string::npos)
      number += ".0";
    out.write(number);
    return;
  }
  jsonString(out, (const char *)sqlite3_column_text(st, c),
             sqlite3_column_bytes(st, c));
}
void csvString(Output &out, const std::string &v) {
  out.write("\"");
  size_t start = 0;
  for (size_t i = 0; i < v.size(); ++i)
    if (v[i] == '"') {
      out.write(v.data() + start, i - start);
      out.write("\"\"");
      start = i + 1;
    }
  out.write(v.data() + start, v.size() - start);
  out.write("\"");
}
// sqlcipher_export uses one connection. SQLite inherits the main connection's
// readonly flags for ATTACH. A readonly source therefore uses the equivalent
// native table/schema transfer between two handles, with no plaintext staging.
void logicalCopy(Session &source, Session &dest) {
  Trusted trust(dest);
  sqlite3_progress_handler(dest.db, 2000, progress, &source);
  auto pragma = [&](const char *name) {
    auto q = prepare(source, std::string("PRAGMA ") + name);
    checked(source, sqlite3_step(q->value));
    return sqlite3_column_int64(q->value, 0);
  };
  auto version = pragma("user_version"), appid = pragma("application_id"),
       vacuum = pragma("auto_vacuum");
  internal(dest, "PRAGMA auto_vacuum=" + std::to_string(vacuum));
  internal(dest, "PRAGMA foreign_keys=OFF");
  internal(dest, "PRAGMA writable_schema=ON");
  internal(dest, "BEGIN");
  struct Table {
    std::string name, sql;
  };
  std::vector<Table> tables;
  auto schema = prepare(
      source,
      "SELECT name,sql FROM sqlite_schema WHERE type='table' AND rootpage>0 "
      "AND sql IS NOT NULL AND name!='sqlite_sequence' ORDER BY rowid");
  while (true) {
    int rc = sqlite3_step(schema->value);
    checked(source, rc);
    if (rc == DONE)
      break;
    tables.push_back({(const char *)sqlite3_column_text(schema->value, 0),
                      (const char *)sqlite3_column_text(schema->value, 1)});
    require(tables.size() <= 10000,
            "Database schema exceeds conversion budget");
  }
  schema.reset();
  for (const auto &table : tables) {
    source.check();
    internal(dest, table.sql);
  }
  auto sequence = prepare(
      source,
      "SELECT count(*) FROM sqlite_schema WHERE name='sqlite_sequence'");
  checked(source, sqlite3_step(sequence->value));
  if (sqlite3_column_int64(sequence->value, 0)) {
    internal(dest, "DELETE FROM sqlite_sequence");
    tables.push_back({"sqlite_sequence", ""});
  }
  sequence.reset();
  for (const auto &table : tables) {
    source.check();
    if (table.name == "sqlite_sequence")
      internal(dest, "DELETE FROM sqlite_sequence");
    std::vector<std::string> columns;
    auto info =
        prepare(source, "PRAGMA table_xinfo(" + quote(table.name) + ")");
    while (true) {
      int rc = sqlite3_step(info->value);
      checked(source, rc);
      if (rc == DONE)
        break;
      if (sqlite3_column_int64(info->value, 6) == 0)
        columns.emplace_back((const char *)sqlite3_column_text(info->value, 1));
    }
    info.reset();
    require(!columns.empty(),
            "Cannot convert a table without writable columns");
    auto flags = prepare(
        source,
        "SELECT wr FROM pragma_table_list WHERE schema='main' AND name=" +
            quote(table.name));
    checked(source, sqlite3_step(flags->value));
    bool rowid = sqlite3_column_int64(flags->value, 0) == 0;
    flags.reset();
    if (rowid) {
      for (const char *alias : {"_rowid_", "rowid", "oid"}) {
        if (std::none_of(columns.begin(), columns.end(),
                         [&](const std::string &c) {
                           return strcasecmp(c.c_str(), alias) == 0;
                         })) {
          columns.insert(columns.begin(), alias);
          break;
        }
      }
    }
    std::string names, marks;
    for (const auto &col : columns) {
      if (!names.empty()) {
        names += ",";
        marks += ",";
      }
      names += quote(col, '"');
      marks += "?";
    }
    auto read =
        prepare(source, "SELECT " + names + " FROM " + quote(table.name, '"'));
    auto write = prepare(dest, "INSERT INTO " + quote(table.name, '"') + "(" +
                                   names + ") VALUES(" + marks + ")");
    while (true) {
      int rc = sqlite3_step(read->value);
      checked(source, rc);
      if (rc == DONE)
        break;
      sqlite3_reset(write->value);
      sqlite3_clear_bindings(write->value);
      for (size_t c = 0; c < columns.size(); ++c)
        checked(dest, sqlite3_bind_value(write->value, c + 1,
                                         sqlite3_column_value(read->value, c)));
      stepAll(dest, *write);
    }
  }
  auto indexes =
      prepare(source, "SELECT sql FROM sqlite_schema WHERE type='index' AND "
                      "sql IS NOT NULL ORDER BY rowid");
  while (true) {
    int rc = sqlite3_step(indexes->value);
    checked(source, rc);
    if (rc == DONE)
      break;
    internal(dest, (const char *)sqlite3_column_text(indexes->value, 0));
  }
  indexes.reset();
  // Preserve virtual-table definitions and their already copied shadow tables.
  // Views/triggers are installed after data so import never fires user
  // triggers.
  auto definitions =
      prepare(source, "SELECT type,name,tbl_name,rootpage,sql FROM "
                      "sqlite_schema WHERE rootpage=0 AND sql IS NOT NULL AND "
                      "type IN ('table','view','trigger') ORDER BY rowid");
  auto writeSchema = prepare(
      dest, "INSERT INTO sqlite_schema(type,name,tbl_name,rootpage,sql) "
            "VALUES(?,?,?,?,?)");
  while (true) {
    int rc = sqlite3_step(definitions->value);
    checked(source, rc);
    if (rc == DONE)
      break;
    sqlite3_reset(writeSchema->value);
    sqlite3_clear_bindings(writeSchema->value);
    for (int c = 0; c < 5; ++c)
      checked(dest,
              sqlite3_bind_value(writeSchema->value, c + 1,
                                 sqlite3_column_value(definitions->value, c)));
    stepAll(dest, *writeSchema);
  }
  writeSchema.reset();
  definitions.reset();
  internal(dest, "PRAGMA user_version=" + std::to_string(version));
  internal(dest, "PRAGMA application_id=" + std::to_string(appid));
  internal(dest, "PRAGMA writable_schema=OFF");
  source.check();
  internal(dest, "COMMIT");
}
struct ReadTransaction {
  Session &s;
  bool owned;
  explicit ReadTransaction(Session &x)
      : s(x), owned(sqlite3_get_autocommit(x.db)) {
    if (owned) {
      internal(s, "BEGIN");
      internal(s, "SELECT count(*) FROM sqlite_schema");
    }
  }
  ~ReadTransaction() {
    if (owned) {
      Trusted t(s);
      sqlite3_exec(s.db, "ROLLBACK", nullptr, nullptr, nullptr);
    }
  }
};
} // namespace
#define JNI_METHOD(type, name)                                                 \
  extern "C" JNIEXPORT type JNICALL Java_com_hewei_hukori_sql_SqlNative_##name
#define CATCH_RETURN(v)                                                        \
  catch (const std::exception &ex) {                                           \
    failure(e, ex);                                                            \
    return v;                                                                  \
  }
JNI_METHOD(jlong, open)
(JNIEnv *e, jclass, jstring path, jbyteArray key, jint profile,
 jboolean writable, jboolean create, jboolean live, jobjectArray opts) {
  try {
    Secret secret{bytes(e, key)};
    auto s = openDb(text(e, path), secret.data, profile, writable, create, live,
                    settings(e, opts));
    auto id = ids++;
    std::lock_guard<std::mutex> lock(registryMutex);
    sessions.emplace(id, s);
    return id;
  }
  CATCH_RETURN(0)
}
JNI_METHOD(void, close)(JNIEnv *e, jclass, jlong id) {
  try {
    std::shared_ptr<Session> s;
    {
      std::lock_guard<std::mutex> lock(registryMutex);
      auto i = sessions.find(id);
      if (i == sessions.end())
        return;
      s = i->second;
      sessions.erase(i);
    }
    std::lock_guard<std::recursive_mutex> lock(s->operation);
    Identity identity(*s);
    s->statements.clear();
    std::lock_guard<std::mutex> life(s->life);
    if (s->db) {
      sqlite3_close_v2(s->db);
      s->db = nullptr;
    }
  }
  CATCH_RETURN()
}
JNI_METHOD(void, interrupt)(JNIEnv *e, jclass, jlong id) {
  try {
    auto s = get(id);
    s->cancelled = true;
    std::lock_guard<std::mutex> lock(s->life);
    if (s->db)
      sqlite3_interrupt(s->db);
  }
  CATCH_RETURN()
}
JNI_METHOD(void, start)(JNIEnv *e, jclass, jlong id) {
  try {
    auto s = get(id);
    std::lock_guard<std::recursive_mutex> lock(s->operation);
    s->cancelled = false;
  }
  CATCH_RETURN()
}
JNI_METHOD(jlong, prepare)(JNIEnv *e, jclass, jlong db, jstring sql) {
  try {
    Lease l(db);
    require(l.s->statements.size() < 64, "Too many open SQL statements");
    auto st = prepare(*l.s, text(e, sql));
    auto id = ids++;
    l.s->statements.emplace(id, std::move(st));
    return id;
  }
  CATCH_RETURN(0)
}
JNI_METHOD(jobjectArray, columns)(JNIEnv *e, jclass, jlong db, jlong id) {
  try {
    Lease l(db);
    auto st = statement(*l.s, id).value;
    int n = sqlite3_column_count(st);
    auto cls = e->FindClass("java/lang/String");
    auto out = e->NewObjectArray(n, cls, nullptr);
    for (int i = 0; i < n; ++i) {
      auto v = javaText(e, sqlite3_column_name(st, i));
      e->SetObjectArrayElement(out, i, v);
      e->DeleteLocalRef(v);
    }
    return out;
  }
  CATCH_RETURN(nullptr)
}
JNI_METHOD(void, bind)
(JNIEnv *e, jclass, jlong db, jlong id, jobjectArray args) {
  try {
    Lease l(db);
    bind(e, *l.s, statement(*l.s, id), args);
  }
  CATCH_RETURN()
}
JNI_METHOD(jobjectArray, fetch)
(JNIEnv *e, jclass, jlong db, jlong id, jint maxRows, jint maxBytes) {
  try {
    require(maxRows > 0 && maxRows <= 10000 && maxBytes > 0 &&
                maxBytes <= 64 * 1024 * 1024,
            "Invalid SQL chunk budget");
    Lease l(db);
    auto &st = statement(*l.s, id);
    std::vector<jobject> rows;
    int64_t total = 0;
    int cols = sqlite3_column_count(st.value);
    auto object = e->FindClass("java/lang/Object");
    auto array = e->FindClass("[Ljava/lang/Object;");
    while (!st.done && (int)rows.size() < maxRows) {
      l.s->check();
      int rc = st.pending ? ROW : sqlite3_step(st.value);
      checked(*l.s, rc);
      st.pending = false;
      if (rc == DONE) {
        st.done = true;
        break;
      }
      int64_t size = cols * 32;
      for (int c = 0; c < cols; ++c)
        size += sqlite3_column_bytes(st.value, c) * 2LL;
      if (total + size > maxBytes) {
        st.pending = true;
        if (rows.empty())
          throw Failure(ERROR, "SQL row exceeds chunk budget; use file export "
                               "or increase maxBytes");
        break;
      }
      auto row = e->NewObjectArray(cols, object, nullptr);
      for (int c = 0; c < cols; ++c) {
        auto v = cell(e, st.value, c);
        e->SetObjectArrayElement(row, c, v);
        if (v)
          e->DeleteLocalRef(v);
      }
      rows.push_back(row);
      total += size;
    }
    auto out = e->NewObjectArray(rows.size(), array, nullptr);
    for (size_t i = 0; i < rows.size(); ++i) {
      e->SetObjectArrayElement(out, i, rows[i]);
      e->DeleteLocalRef(rows[i]);
    }
    return out;
  }
  CATCH_RETURN(nullptr)
}
// Protocol 2 row block. Encode inside native to avoid one JNI object per cell.
JNI_METHOD(jbyteArray, fetchPacked)
(JNIEnv *e, jclass, jlong db, jlong id, jint maxRows, jint maxBytes, jboolean complete) {
  try {
    require(maxRows > 0 && maxRows <= (complete ? 1000000 : 10000) &&
            maxBytes > 0 && maxBytes <= (complete ? 32 : 64) * 1024 * 1024,
            "Invalid SQL chunk budget");
    Lease l(db);
    auto &st = statement(*l.s, id);
    Secret data;
    auto &out = data.data;
    auto integer = [&](uint64_t v, int n) {
      for (int i = n - 1; i >= 0; --i) out.push_back((v >> (i * 8)) & 255);
    };
    const int cols = sqlite3_column_count(st.value);
    integer(cols, 4);
    integer(0, 4);
    int rows = 0;
    int64_t total = 0;
    while (!st.done && rows < maxRows) {
      l.s->check();
      int rc = st.pending ? ROW : sqlite3_step(st.value);
      checked(*l.s, rc);
      st.pending = false;
      if (rc == DONE) { st.done = true; break; }
      int64_t size = cols * 32LL;
      for (int c = 0; c < cols; ++c) size += sqlite3_column_bytes(st.value, c) * 2LL;
      if (total + size > maxBytes) {
        st.pending = true;
        require(!complete && rows > 0, "SQL result exceeds memory budget; use stream/export or increase limits");
        break;
      }
      for (int c = 0; c < cols; ++c) {
        int type = sqlite3_column_type(st.value, c);
        if (type == 5) out.push_back(0);
        else if (type == 1) { out.push_back(1); integer(sqlite3_column_int64(st.value, c), 8); }
        else if (type == 2) {
          double v = sqlite3_column_double(st.value, c);
          require(std::isfinite(v), "SQL number must be finite");
          uint64_t bits; memcpy(&bits, &v, sizeof(bits));
          out.push_back(2); integer(bits, 8);
        } else {
          out.push_back(type == 4 ? 4 : 3);
          const unsigned char *v = type == 4 ?
              static_cast<const unsigned char *>(sqlite3_column_blob(st.value, c)) :
              sqlite3_column_text(st.value, c);
          int n = sqlite3_column_bytes(st.value, c);
          integer(n, 4);
          if (n) out.insert(out.end(), v, v + n);
        }
      }
      total += size;
      ++rows;
    }
    if (complete && !st.done) {
      int rc = sqlite3_step(st.value);
      checked(*l.s, rc);
      require(rc == DONE, "Query exceeds row budget; use stream/export or increase limits");
      st.done = true;
    }
    l.s->check();
    for (int i = 0; i < 4; ++i) out[4 + i] = (rows >> ((3 - i) * 8)) & 255;
    require(out.size() < 64 * 1024 * 1024 - 32, "SQL encoded rows exceed frame budget");
    jbyteArray result = e->NewByteArray(out.size());
    if (!result) throw Failure(NOMEM, "SQL packed allocation failed");
    e->SetByteArrayRegion(result, 0, out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return result;
  }
  CATCH_RETURN(nullptr)
}
JNI_METHOD(jlongArray, execute)(JNIEnv *e, jclass, jlong db, jlong id) {
  try {
    Lease l(db);
    auto &st = statement(*l.s, id);
    auto changed = stepAll(*l.s, st);
    jlong v[] = {changed, sqlite3_last_insert_rowid(l.s->db)};
    auto out = e->NewLongArray(2);
    e->SetLongArrayRegion(out, 0, 2, v);
    return out;
  }
  CATCH_RETURN(nullptr)
}
JNI_METHOD(jlongArray, batch)
(JNIEnv *e, jclass, jlong db, jstring sql, jobjectArray rows) {
  try {
    Lease l(db);
    auto st = prepare(*l.s, text(e, sql));
    internal(*l.s, "SAVEPOINT hukori_batch");
    int64_t count = 0;
    try {
      int n = e->GetArrayLength(rows);
      for (int i = 0; i < n; ++i) {
        auto a = (jobjectArray)e->GetObjectArrayElement(rows, i);
        bind(e, *l.s, *st, a);
        e->DeleteLocalRef(a);
        count += stepAll(*l.s, *st);
      }
      internal(*l.s, "RELEASE hukori_batch");
    } catch (...) {
      Trusted t(*l.s);
      sqlite3_exec(l.s->db, "ROLLBACK TO hukori_batch; RELEASE hukori_batch",
                   nullptr, nullptr, nullptr);
      throw;
    }
    jlong v[] = {count, sqlite3_last_insert_rowid(l.s->db)};
    auto out = e->NewLongArray(2);
    e->SetLongArrayRegion(out, 0, 2, v);
    return out;
  }
  CATCH_RETURN(nullptr)
}
JNI_METHOD(jlong, script)(JNIEnv *e, jclass, jlong db, jstring sql) {
  try {
    Lease l(db);
    auto source = text(e, sql);
    require(source.find('\0') == std::string::npos, "SQL contains NUL");
    const char *p = source.c_str();
    int64_t count = 0;
    while (*p) {
      l.s->check();
      Statement st;
      const char *tail = nullptr;
      checked(*l.s, sqlite3_prepare_v3(l.s->db, p, -1, 0, &st.value, &tail));
      if (st.value) {
        require(sqlite3_bind_parameter_count(st.value) == 0,
                "Script requires bound values; use batch instead");
        stepAll(*l.s, st);
        ++count;
      }
      if (p == tail)
        break;
      p = tail;
    }
    return count;
  }
  CATCH_RETURN(0)
}
JNI_METHOD(void, finish)(JNIEnv *e, jclass, jlong db, jlong id) {
  try {
    auto s = get(db);
    std::lock_guard<std::recursive_mutex> lock(s->operation);
    Identity identity(*s);
    s->statements.erase(id);
  }
  CATCH_RETURN()
}
JNI_METHOD(jlong, export)
(JNIEnv *e, jclass, jlong db, jstring sql, jobjectArray args, jstring path,
 jstring format) {
  try {
    Lease l(db);
    std::string fmt = text(e, format);
    require(fmt == "jsonl" || fmt == "csv" || fmt == "sql",
            "Invalid export format");
    Output out(text(e, path));
    ReadTransaction tx(*l.s);
    int64_t count = 0;
    if (fmt == "sql") {
      require(text(e, sql).empty(),
              "SQL dump exports the whole database; sql must be empty");
      out.write("PRAGMA foreign_keys=OFF;\nBEGIN TRANSACTION;\n");
      auto virtuals = prepare(*l.s, "SELECT count(*) FROM pragma_table_list "
                                    "WHERE schema='main' AND type='virtual'");
      checked(*l.s, sqlite3_step(virtuals->value));
      require(sqlite3_column_int64(virtuals->value, 0) == 0,
              "Virtual tables require database backup instead of SQL dump");
      virtuals.reset();
      auto schema = prepare(
          *l.s, "SELECT name,sql FROM sqlite_schema WHERE type='table' AND "
                "(name NOT GLOB 'sqlite_*' OR name='sqlite_sequence') AND sql "
                "IS NOT NULL ORDER BY name='sqlite_sequence',name");
      while (true) {
        int rc = sqlite3_step(schema->value);
        checked(*l.s, rc);
        if (rc == DONE)
          break;
        std::string name = (const char *)sqlite3_column_text(schema->value, 0);
        if (name == "sqlite_sequence")
          out.write("DELETE FROM sqlite_sequence;\n");
        else
          out.write(
              std::string((const char *)sqlite3_column_text(schema->value, 1)) +
              ";\n");
        std::vector<std::string> columns;
        auto info = prepare(*l.s, "PRAGMA table_xinfo(" + quote(name) + ")");
        while (true) {
          rc = sqlite3_step(info->value);
          checked(*l.s, rc);
          if (rc == DONE)
            break;
          if (sqlite3_column_int64(info->value, 6) == 0)
            columns.emplace_back(
                (const char *)sqlite3_column_text(info->value, 1));
        }
        info.reset();
        auto flags = prepare(
            *l.s,
            "SELECT wr FROM pragma_table_list WHERE schema='main' AND name=" +
                quote(name));
        checked(*l.s, sqlite3_step(flags->value));
        bool rowid = sqlite3_column_int64(flags->value, 0) == 0;
        flags.reset();
        if (rowid) {
          for (const char *alias : {"_rowid_", "rowid", "oid"}) {
            if (std::none_of(columns.begin(), columns.end(),
                             [&](const std::string &c) {
                               return strcasecmp(c.c_str(), alias) == 0;
                             })) {
              columns.insert(columns.begin(), alias);
              break;
            }
          }
        }
        std::string names;
        for (const auto &col : columns) {
          if (!names.empty())
            names += ",";
          names += quote(col, '"');
        }
        auto data =
            prepare(*l.s, "SELECT " + names + " FROM " + quote(name, '"'));
        while (true) {
          rc = sqlite3_step(data->value);
          checked(*l.s, rc);
          if (rc == DONE)
            break;
          out.write("INSERT INTO " + quote(name, '"') + "(" + names +
                    ") VALUES(");
          for (int c = 0; c < sqlite3_column_count(data->value); ++c) {
            if (c)
              out.write(",");
            out.write(sqlValue(data->value, c));
          }
          out.write(");\n");
          ++count;
        }
      }
      auto extra = prepare(
          *l.s, "SELECT sql FROM sqlite_schema WHERE type IN "
                "('index','view','trigger') AND sql IS NOT NULL ORDER BY CASE "
                "type WHEN 'index' THEN 0 WHEN 'view' THEN 1 ELSE 2 END,name");
      while (true) {
        int rc = sqlite3_step(extra->value);
        checked(*l.s, rc);
        if (rc == DONE)
          break;
        out.write(
            std::string((const char *)sqlite3_column_text(extra->value, 0)) +
            ";\n");
      }
      for (const char *pragma : {"user_version", "application_id"}) {
        auto value = prepare(*l.s, std::string("PRAGMA ") + pragma);
        checked(*l.s, sqlite3_step(value->value));
        out.write(std::string("PRAGMA ") + pragma + "=" +
                  std::to_string(sqlite3_column_int64(value->value, 0)) +
                  ";\n");
      }
      out.write("COMMIT;\n");
    } else {
      auto st = prepare(*l.s, text(e, sql));
      require(sqlite3_stmt_readonly(st->value),
              "Export query must be read-only");
      bind(e, *l.s, *st, args);
      int n = sqlite3_column_count(st->value);
      if (fmt == "jsonl") {
        std::unordered_set<std::string> names;
        for (int c = 0; c < n; ++c)
          require(names.insert(sqlite3_column_name(st->value, c)).second,
                  "JSONL requires unique column names; use SQL aliases");
      }
      if (fmt == "csv") {
        for (int c = 0; c < n; ++c) {
          if (c)
            out.write(",");
          csvString(out, sqlite3_column_name(st->value, c));
        }
        out.write("\r\n");
      }
      while (true) {
        int rc = sqlite3_step(st->value);
        checked(*l.s, rc);
        if (rc == DONE)
          break;
        if (fmt == "jsonl")
          out.write("{");
        for (int c = 0; c < n; ++c) {
          if (c)
            out.write(",");
          if (fmt == "jsonl") {
            auto name = sqlite3_column_name(st->value, c);
            jsonString(out, name, strlen(name));
            out.write(":");
            jsonCell(out, st->value, c);
          } else {
            int t = sqlite3_column_type(st->value, c);
            if (t == NIL)
              out.write("\\N");
            else if (t == BLOB)
              csvString(out,
                        "base64:" + base64(sqlite3_column_blob(st->value, c),
                                           sqlite3_column_bytes(st->value, c)));
            else
              csvString(out, std::string((const char *)sqlite3_column_text(
                                             st->value, c),
                                         sqlite3_column_bytes(st->value, c)));
          }
        }
        out.write(fmt == "jsonl" ? "}\n" : "\r\n");
        ++count;
      }
    }
    l.s->check();
    out.publish();
    return count;
  }
  CATCH_RETURN(0)
}
JNI_METHOD(void, backup)
(JNIEnv *e, jclass, jlong db, jstring path, jbyteArray key, jint profile,
 jboolean convert, jobjectArray opts) {
  try {
    Lease l(db);
    Secret secret{bytes(e, key)};
    require((profile == 0) == secret.data.empty(),
            "Target profile and key do not match");
    require(sqlite3_get_autocommit(l.s->db),
            "Finish transactions before backup or conversion");
    Output out(text(e, path));
    fclose(out.file);
    out.file = nullptr;
    ReadTransaction tx(*l.s);
    if (!convert) {
      auto dest = openDb(out.temp, secret.data, profile, true, false, false,
                         settings(e, opts));
      sqlite3_backup *b =
          sqlite3_backup_init(dest->db, "main", l.s->db, "main");
      if (!b)
        throw Failure(sqlite3_extended_errcode(dest->db),
                      sqlite3_errmsg(dest->db));
      int rc = OK;
      try {
        do {
          l.s->check();
          rc = sqlite3_backup_step(b, 256);
          if (rc != OK && rc != DONE)
            throw Failure(rc, sqlite3_errmsg(dest->db));
        } while (rc != DONE);
      } catch (...) {
        sqlite3_backup_finish(b);
        throw;
      }
      int end = sqlite3_backup_finish(b);
      if (end != OK)
        throw Failure(end, "Database backup did not finish");
      dest.reset();
    } else if (sqlite3_db_readonly(l.s->db, "main") == 1) {
      auto dest = openDb(out.temp, secret.data, profile, true, false, false,
                         settings(e, opts));
      logicalCopy(*l.s, *dest);
      dest.reset();
    } else {
      Trusted trusted(*l.s);
      auto attach = prepare(*l.s, "ATTACH DATABASE ? AS hukori_export KEY ?");
      checked(*l.s, sqlite3_bind_text(attach->value, 1, out.temp.c_str(),
                                      out.temp.size(), transientDestructor()));
      checked(*l.s, sqlite3_bind_blob(
                        attach->value, 2,
                        secret.data.empty() ? ""
                                            : reinterpret_cast<const char *>(
                                                  secret.data.data()),
                        secret.data.size(), transientDestructor()));
      stepAll(*l.s, *attach);
      attach.reset();
      try {
        configure(*l.s, profile, settings(e, opts), "hukori_export");
        auto ver = prepare(*l.s, "PRAGMA user_version");
        checked(*l.s, sqlite3_step(ver->value));
        int64_t version = sqlite3_column_int64(ver->value, 0);
        ver.reset();
        auto app = prepare(*l.s, "PRAGMA application_id");
        checked(*l.s, sqlite3_step(app->value));
        int64_t appid = sqlite3_column_int64(app->value, 0);
        app.reset();
        internal(*l.s, "SELECT sqlcipher_export('hukori_export')");
        internal(*l.s, "PRAGMA hukori_export.user_version=" +
                           std::to_string(version));
        internal(*l.s, "PRAGMA hukori_export.application_id=" +
                           std::to_string(appid));
      } catch (...) {
        sqlite3_exec(l.s->db, "DETACH DATABASE hukori_export", nullptr, nullptr,
                     nullptr);
        throw;
      }
      // A transaction on main keeps the snapshot stable; finish it before
      // detaching.
      require(tx.owned,
              "Conversion requires a session without an active transaction");
      internal(*l.s, "COMMIT");
      tx.owned = false;
      internal(*l.s, "DETACH DATABASE hukori_export");
    }
    l.s->check();
    int fd = ::open(out.temp.c_str(), O_RDONLY | O_CLOEXEC);
    require(fd >= 0, "Cannot sync database output");
    int sync = fsync(fd);
    ::close(fd);
    require(sync == 0, "Cannot sync database output");
    out.publish();
  }
  CATCH_RETURN()
}
JNI_METHOD(void, rekey)(JNIEnv *e, jclass, jlong db, jbyteArray key) {
  try {
    Lease l(db);
    require(!l.s->live, "Rekey requires an offline owned database");
    require(sqlite3_get_autocommit(l.s->db) && l.s->statements.empty(),
            "Close statements and transactions before rekey");
    Secret secret{bytes(e, key)};
    require(!secret.data.empty(),
            "Rekey requires a nonempty key; use conversion for plaintext");
    checked(*l.s,
            sqlite3_rekey(l.s->db, secret.data.data(), secret.data.size()));
  }
  CATCH_RETURN()
}
JNI_METHOD(jstring, version)(JNIEnv *e, jclass) {
  return javaText(e, sqlite3_libversion());
}

JNI_METHOD(jboolean, complete)(JNIEnv *e, jclass, jstring sql) {
  try {
    return sqlite3_complete(text(e, sql).c_str()) != 0;
  }
  CATCH_RETURN(false)
}
// ART resolves JNI_OnLoad with dlsym(handle): provide our own symbol so it
// cannot resolve SQLCipher's Java-wrapper registration through DT_NEEDED
// dependencies.
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *) {
  return JNI_VERSION_1_6;
}

JNI_METHOD(jboolean, readOnly)(JNIEnv *e, jclass, jlong db, jlong id) {
  try {
    Lease l(db);
    return sqlite3_stmt_readonly(statement(*l.s, id).value) != 0;
  }
  CATCH_RETURN(false)
}

JNI_METHOD(void, publish)(JNIEnv *e, jclass, jstring temporary, jstring target) {
  try {
    auto from = text(e, temporary), to = text(e, target);
    require(from.find('\0') == std::string::npos && to.find('\0') == std::string::npos,
            "Invalid output path");
#ifdef SYS_renameat2
    require(syscall(SYS_renameat2, AT_FDCWD, from.c_str(), AT_FDCWD, to.c_str(), 1) == 0,
            "Cannot publish output (destination must not exist)");
#else
    throw Failure(ERROR, "Atomic no-overwrite publication is unsupported");
#endif
  }
  CATCH_RETURN()
}
