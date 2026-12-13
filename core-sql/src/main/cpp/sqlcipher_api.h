#pragma once
#include <cstdint>
// Public, stable SQLite/SQLCipher ABI; opaque handles, no private engine
// structs.
extern "C" {
struct sqlite3;
struct sqlite3_stmt;
struct sqlite3_backup;
struct sqlite3_blob;
using sqlite3_int64 = int64_t;
using sqlite3_uint64 = uint64_t;
int sqlite3_open_v2(const char *, sqlite3 **, int, const char *);
int sqlite3_close_v2(sqlite3 *);
int sqlite3_key(sqlite3 *, const void *, int);
int sqlite3_rekey(sqlite3 *, const void *, int);
int sqlite3_prepare_v3(sqlite3 *, const char *, int, unsigned, sqlite3_stmt **,
                       const char **);
int sqlite3_step(sqlite3_stmt *);
int sqlite3_finalize(sqlite3_stmt *);
int sqlite3_reset(sqlite3_stmt *);
int sqlite3_clear_bindings(sqlite3_stmt *);
int sqlite3_bind_parameter_count(sqlite3_stmt *);
const char *sqlite3_bind_parameter_name(sqlite3_stmt *, int);
int sqlite3_bind_null(sqlite3_stmt *, int);
int sqlite3_bind_int64(sqlite3_stmt *, int, sqlite3_int64);
int sqlite3_bind_double(sqlite3_stmt *, int, double);
int sqlite3_bind_text(sqlite3_stmt *, int, const char *, int, void (*)(void *));
int sqlite3_bind_blob(sqlite3_stmt *, int, const void *, int, void (*)(void *));
int sqlite3_column_count(sqlite3_stmt *);
const char *sqlite3_column_name(sqlite3_stmt *, int);
int sqlite3_column_type(sqlite3_stmt *, int);
sqlite3_int64 sqlite3_column_int64(sqlite3_stmt *, int);
double sqlite3_column_double(sqlite3_stmt *, int);
const unsigned char *sqlite3_column_text(sqlite3_stmt *, int);
const void *sqlite3_column_blob(sqlite3_stmt *, int);
int sqlite3_column_bytes(sqlite3_stmt *, int);
const char *sqlite3_errmsg(sqlite3 *);
int sqlite3_extended_errcode(sqlite3 *);
int sqlite3_extended_result_codes(sqlite3 *, int);
int sqlite3_exec(sqlite3 *, const char *,
                 int (*)(void *, int, char **, char **), void *, char **);
void sqlite3_free(void *);
sqlite3_int64 sqlite3_changes64(sqlite3 *);
sqlite3_int64 sqlite3_total_changes64(sqlite3 *);
sqlite3_int64 sqlite3_last_insert_rowid(sqlite3 *);
void sqlite3_interrupt(sqlite3 *);
void sqlite3_progress_handler(sqlite3 *, int, int (*)(void *), void *);
int sqlite3_db_readonly(sqlite3 *, const char *);
int sqlite3_bind_value(sqlite3_stmt *, int, const struct sqlite3_value *);
struct sqlite3_value *sqlite3_column_value(sqlite3_stmt *, int);
int sqlite3_get_autocommit(sqlite3 *);
int sqlite3_stmt_readonly(sqlite3_stmt *);
int sqlite3_limit(sqlite3 *, int, int);
int sqlite3_set_authorizer(sqlite3 *,
                           int (*)(void *, int, const char *, const char *,
                                   const char *, const char *),
                           void *);
sqlite3_backup *sqlite3_backup_init(sqlite3 *, const char *, sqlite3 *,
                                    const char *);
int sqlite3_backup_step(sqlite3_backup *, int);
int sqlite3_backup_finish(sqlite3_backup *);
const char *sqlite3_libversion();
int sqlite3_complete(const char *);
}
constexpr int OK = 0, ERROR = 1, BUSY = 5, LOCKED = 6, INTERRUPT = 9, NOMEM = 7,
              ROW = 100, DONE = 101;
constexpr int INTEGER = 1, FLOAT = 2, TEXT = 3, BLOB = 4, NIL = 5;
constexpr int READONLY = 1, READWRITE = 2, CREATE = 4, FULLMUTEX = 0x10000;
constexpr int DENY = 1, AUTH_PRAGMA = 19, AUTH_ATTACH = 24, AUTH_DETACH = 25,
              AUTH_FUNCTION = 31;
inline auto transientDestructor() {
  return reinterpret_cast<void (*)(void *)>(-1);
}
