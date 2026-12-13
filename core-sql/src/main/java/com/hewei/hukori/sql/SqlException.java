package com.hewei.hukori.sql;

public final class SqlException extends RuntimeException {
  public final int code;
  public final boolean outcomeUnknown;
  public SqlException(int code, String message) { this(code, message, false); }
  public SqlException(int code, String message, boolean outcomeUnknown) {
    super(message);
    this.code = code;
    this.outcomeUnknown = outcomeUnknown;
  }
}
