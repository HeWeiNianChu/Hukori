# SQLCipher 4.20.0

Official Community Edition Android AAR `net.zetetic:sqlcipher-android:4.20.0@aar`.

- https://www.zetetic.net/sqlcipher/
- https://github.com/sqlcipher/sqlcipher-android/releases/tag/v4.20.0
- https://github.com/sqlcipher/sqlcipher/tree/v4.20.0
- Android release commit: 94bdf2589942b11a53b7d9a005d5c1e66920d4e8
- AAR SHA-256: 1e57857adfd29e2f5ddb4686e1e5ec6659920220d4bf182fdb5ef085b5577100
- Published 2026-10-27; inspected 2026-11-09.

The build extracts the official native libraries and verifies the entire AAR hash. Hukori links against the public C ABI; it does not copy or use the AAR's Java wrapper. `libhukori_sql.so` defines its own JNI_OnLoad so ART cannot resolve SQLCipher's Java-wrapper JNI_OnLoad through the dependency. The official native artifact reports SQLite 3.54.1. The inspected Android artifact exports the LibTomCrypt provider entry `sqlcipher_ltc_setup`. Its public-domain license is retained as `LibTomCrypt-LICENSE`, obtained from https://github.com/sqlcipher/libtomcrypt/blob/develop/LICENSE; the SQLCipher BSD-style license is retained as `LICENSE`.

`-PhukoriSqlCipherAar=/absolute/path/sqlcipher-android-4.20.0.aar` supplies an identical, checksum-verified AAR for offline/restricted builds. The default resolves Maven Central via the project's repository configuration. No binary is checked in.


## Optional, matched provider builds

The default remains the checksum-pinned official AAR. `scripts/build_sqlcipher.py`
also builds SQLCipher 4.20.0 with either its pinned LibTomCrypt revision or
OpenSSL 3.5.9. Both use upstream Android JNI and SQLite compilation flags,
NDK 30.0.16248370, API 26, static crypto/STL and 16 KiB ELF alignment.
Select `-PhukoriSqlProvider=ltc|openssl` and set `-PhukoriSqlBuildRoot` to the
script's output directory. All requested ABI hashes are checked against build.json.
No runtime crypto-provider fallback or write replay is added.

OpenSSL source: https://github.com/openssl/openssl/tree/openssl-3.5.9
LibTomCrypt source: https://github.com/sqlcipher/libtomcrypt/tree/476a9579ae94f32b9ea9e2747bfb04b302370259
Pinned archive hashes, compiler flags and ABI output hashes are in the generated
build.json and in docs/product/sqlcipher-builds/*.json for the measured builds.
Custom builds package their build.json and exact backend licenses under
assets/sqlcipher/backend/. Android JNI attribution and Apache 2.0 license
are included for every provider. Performance and default-selection evidence:
docs/product/sql-performance-validation.md.
