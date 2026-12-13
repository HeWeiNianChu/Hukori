package com.hewei.hukori.sql;

import java.util.*;
import org.json.*;

/** Legacy EnMicroMsg exports. Each call owns one readonly database snapshot. */
public final class WechatApi {
  private final SqlApi api;
  WechatApi(SqlApi api) { this.api = api; }
  public Map<String, Object> export(String dbPath, String outputDirectory, Object options) {
    return run(dbPath, outputDirectory, options, false);
  }
  public Map<String, Object> exportContacts(String dbPath, String outputPath, Object options) {
    return run(dbPath, outputPath, options, true);
  }
  @SuppressWarnings("unchecked")
  private Map<String, Object> run(String dbPath, String path, Object options, boolean contacts) {
    try {
      JSONObject opts = api.options(options);
      opts.put("access", "readOnly").put("create", false);
      if (opts.isNull("profile")) opts.put("profile", "sqlcipher1");
      // Re-normalize only once at the API boundary; secrets stay in the open request.
      try (SqlSession session = api.open(dbPath, SqlWire.decode(opts))) {
        opts.remove("key");
        return (Map<String, Object>)session.call("wechatExport",
            SqlSession.fields("path", path, "contactsOnly", contacts, "options", opts), true);
      }
    } catch (JSONException e) { throw new IllegalArgumentException(e); }
  }
}
