# Third-party components

Dependencies are pinned in the Gradle version catalog. Miuix Android/common source is pinned by commit and per-file hashes in `third_party/miuix/source-lock.json`; no ShortX implementation code is copied.

| Component | Version | Published license |
| --- | --- | --- |
| Miuix Core / UI / Preference / Icons / Nav / Blur / Glass / Glass Icons / Material / Squircle | RC01 baseline, source 7167594a3e2d25e1bee167bc35e4d675092a8d16 | Apache-2.0; unmodified source and license under third_party/miuix/upstream |
| Sora Editor / TextMate | 0.24.7 | LGPL-2.1-or-later |
| rhino-android class loader adapter | derived from 1.6.0 sources | Apache-2.0; upstream headers retained in runtime/rhino |
| Repackaged dalvik-dx | 11.0.0_r3 | Apache-2.0 |
| Rhino | 1.9.2 | MPL-2.0 |
| MVEL2 | 2.6.0.Final | Apache-2.0 |
| TinyPinyin (`io.github.biezhi:TinyPinyin`) | 2.0.3.RELEASE | Apache-2.0; text processing only, source https://github.com/biezhi/TinyPinyin |
| Aho-Corasick (`org.ahocorasick:ahocorasick`) | 0.4.0 | Apache-2.0; TinyPinyin transitive dependency, source https://github.com/robert-bor/aho-corasick |
| RE2/J | 1.8 | Go license (BSD-3-Clause); published `com.google.re2j:re2j`, bounded notification hiding filters only |
| DexKit | 2.3.0 | LGPL-3.0 and Apache-2.0 as declared in its published POM; consult upstream files for component-specific terms |
| libxposed API / service | 102.0.0 | Apache-2.0 |
| AndroidHiddenApiBypass | 6.2 | Apache-2.0; used for the app's predictive-back preference |
| XZ for Java | 1.12 | 0BSD; used only for bounded ELF mini-debug metadata decoding |
| OkHttp / OkHttp Android | 5.5.1 | Apache-2.0; `docs/licenses/square-okhttp-apache-2.0.txt` |
| Okio / Okio JVM | 3.18.1 | Apache-2.0; `docs/licenses/square-okio-apache-2.0.txt` |
| AndroidX / Kotlin / kotlinx | fixed Gradle coordinates | respective Apache-2.0 distributions |

LSPlant executes inside the user's LSPosed framework and is not bundled as an independent backend in this APK.
The Hukori mark and launch vectors are application-owned geometry. Gradle wrapper retains its upstream license header.

Upstream source locations: https://github.com/compose-miuix-ui/miuix , https://github.com/mozilla/rhino , https://github.com/mvel/mvel , https://github.com/LuckyPray/DexKit , https://github.com/libxposed/api , https://github.com/libxposed/service , https://github.com/LSPosed/LSPlant .

UI components were ported with user authorization from the local GuoJu repository at `37ee133`. Retained source files preserve their upstream notices; the earlier optical implementation was retired in beta01. The current UI overhaul retains a separate Mishka iOS renderer alongside official Miuix Glass, as listed below. Sora sources: https://github.com/Rosemoe/sora-editor ; Rhino Android adapter sources: https://github.com/F43nd1r/rhino-android .

## Icon catalogue

- Miuix RC03 plus the pinned subsequent commit `66f39e7e` supplies the UI runtime and Symbol icons. Artwork from `bc1024d7` supplies the Extended and Glass families under Apache-2.0. Glass uses the independent `miuix-glass:` identifier prefix. Source commit and archive hashes are recorded in `docs/product/miuix-095/sources.json`.
- Material Design Icons, rounded SVG data from `@material-design-icons/svg` 0.14.15 (Apache-2.0); license: `docs/licenses/material-icons.txt`.
- Tabler Icons 3.35.0 outline SVG data (MIT); license: `docs/licenses/tabler-icons.txt`.

SVG geometry is bundled as path data in `app/src/main/resources/icons`. Only visible icon vectors are constructed; the asset vector cache is bounded. UI components remain Miuix.
Search geometry and state flow follow the user's GuoJu implementation, adapted to the Hukori page host and draft/navigation owners.

## Indexed system storage

- Protobuf Java Lite 3.25.5: BSD-3-Clause, Google protobuf distribution. Generated code comes from `core-store/src/main/proto/store.proto` using protoc 25.5.
- LMDB 0.9.33: OpenLDAP Public License 2.8; complete notice is retained in `native/lmdb/vendor/LICENSE`. `mdb.c`, `midl.c` and headers are the upstream `LMDB_0.9.33` tag, without semantic patches; `MDB_MAXKEYSIZE=0` is a build-time option.
- The LMDB Rust ownership layer and JNI bridge are Hukori code. No new ART hooking library is included.
- SQLite uses the Android framework implementation. The benchmark compares this distribution against LMDB with common indexes and codecs; it does not claim to benchmark every possible SQLite schema.

## Editor search and syntax palette (0.7.3)

- Home search adapts the local Mishka `SearchBar.kt` and `SearchStatus.kt` (GPL-3.0), including its four-phase state, SearchPager/SearchBox/TopAppBarAnim hierarchy and timing (completed in 0.8.1); the source license is retained at `docs/licenses/mishka-gpl-3.0.txt`. Hukori keeps its own query, pagination and page navigation.
- Editor and capability-picker search share the input/focus/submit/cancel flow adapted from the local c001apk `SearchScreen.kt` input/focus/cancel row by bggRGjQaUbCoE (AGPL-3.0); the source license is retained at `docs/licenses/c001apk-agpl-3.0.txt`.
- The light/dark TextMate token palettes reproduce `quietlight.json` and `darcula.json` from the user-provided ShortX 1498539 reference extraction. Theme names and editor chrome are adapted to Hukori; no ShortX script engine or executable code is imported. Exact local source paths and hashes are recorded in `artifacts/ui-polish/reference-sources.json`; the scope is documented in `docs/product/editor-ui-polish.md`.

## Command workbench (0.9.0)

The independent sorting control follows the local Mishka `ProxyScreen.kt` option/divider/reverse popup arrangement and selection logic (GPL-3.0; retained license above). Command editor sections follow ShortX screenshots captured on the user's authorized Pixel device; no ShortX implementation code is bundled. Filled menu icons use the existing Material rounded vector catalogue.

## SQLCipher Community Edition 4.20.0

Database actions use the official SQLCipher Android native distribution, with a project-owned JNI adapter. Source: https://github.com/sqlcipher/sqlcipher and https://github.com/sqlcipher/sqlcipher-android . Copyright Zetetic LLC; BSD-style license and provenance are in `third-party/sqlcipher/`. This dependency does not replace Hukori's configuration storage.

## Native screenshot selection

GestureEVO's native selection View, fluid edge gesture, bitmap ownership helper and screenshot toolbar resources are ported from the user-provided source. License: GPL-3.0-only, retained at `screenshot-ui/licenses/GestureEVO-GPL-3.0.txt`. Exact source hashes, scope and adaptations are recorded in `screenshot-ui/PROVENANCE.md` and `docs/product/screenshot-action/gestureevo-source-hashes.json`. OCR, copy, share, pin and editing are excluded from this port.

The selector uses Material Components for Android 1.13.0 (Apache-2.0) and AndroidX AppCompat 1.7.1 / ConstraintLayout 2.2.1 (Apache-2.0) to preserve the source View behavior; Hukori configuration pages use Miuix.

## Sensor ABI test fixture

`tools/sensor-native-fixture/StrongPointer.h` preserves the Android Open Source Project Apache-2.0 header from the recorded Android 16 source. It is used only in isolated contract tests, not packaged in Hukori. XZ for Java provenance and license are in `docs/licenses/xz-java-0bsd.txt`.

## UI overhaul source adaptations (2026-11-23)

- Mishka `50dac649116493dc81f8b5c17a5f3e957e6ffef2`: `GlassSearchOverlay.kt` is adapted in `app/.../MishkaSearchBar.kt` under GPL-3.0 (license retained above). Query/selection and node state remain Hukori-owned; automatic query clearing on navigation is removed. Source: https://github.com/YuKongA/Mishka .
- Mishka's `liquid/` and `animation/` helpers are adapted in `core-ui/.../design/iosglass/`. Their original per-file Apache-2.0 / Kyant headers are retained; the containing project's GPL-3.0 notice is retained as well. Adaptations are package names, safe-inset/width/optical preferences, selected labels, and suppression of duplicate focus targets. Latest liquid-bar diff since `1bc4acc5` only reorders imports. Full source comparison is recorded in the UI overhaul source ledger.
- c001apk `18dbbb4bd8d2380638cfed3935f0aedc3f28526a` (updated from `7ccd161d0b36114b0206a9c3974d64e0094eb7d9`): `MiuixSearchField.kt` focus/clear behavior and bounded single-line placeholder are adapted in `HukoriSearchRow.kt`, with the user's requested Glass search glyph, retained state editor, and native SearchClearButton. Existing AGPL-3.0 notice applies. Source: https://github.com/KiritoXDone/c001apk .
- Compose 1.13.0 `CapturedAnimatedVisibility` is consumed as an official AndroidX API, not copied. Native lifecycle replaces the former project motion clock and analytical folding spring.
- Miuix skill upstream `9491c0d558b771e09f9d0bd34ec4d1190569a7a9` only adds its MIT license relative to the prior installed revision; both skill packages retain the beta03 API baseline. Source: https://github.com/limczhh/miuix-skill .

2026-11-25 reference refresh: Mishka `f102e4a32c4ab7604a39c32f461ffe515ef4de8d` and c001apk `2d4c8ec36bef99ae777ae021274877de8847910a`. The previously attributed search and iOS liquid source blobs are unchanged. Wide-screen rail transition policy follows the newer Mishka commit; source history remains in `docs/product/miuix-095/sources.json`.

2026-11-25 RC01 refresh: Miuix `7167594a3e2d25e1bee167bc35e4d675092a8d16` (RC01 tag at `542463a0863b393a3d6052237daae6c3da217e70`), Mishka `fde6176c215b3e22bd41578c2ac0fb87174516dc`. Mishka now uses Miuix's official search. `MishkaSearchBar.kt` follows the Apache-2.0 Miuix GlassSearchOverlay renderer with external input/draft lifetime protection; it uses public Miuix defaults, material, blur and top-bar animation. The state adapter and SearchStatus retain their earlier Mishka provenance; all original licenses remain. The upstream private deferred shadow overload is replaced by its public overload inside the material's draw-opacity layer.

## HTTP and downloads

- OkHttp 5.5.1 and Okio 3.18.1 are pinned published dependencies, not Android's built-in HTTP client or DownloadManager. MockWebServer3 / okhttp-tls 5.5.1 are test-only artifacts under the OkHttp Apache-2.0 license.
- Upstream tags, exact source commits, source/license hashes and 15 newly resolved artifact hashes checked against official Maven Central / Google Maven are recorded in `docs/product/network-actions-sources-20261123.json`.
- The static proxy exclusion selector is an independent implementation of the reviewed AOSP `Proxy` / libcore `DefaultProxySelector` behavior; no Android/OpenJDK implementation file is copied into the product.

2026-11-25 21:12 reference review: Mishka `1e74490a724db75aabf7f355d0bd17e6c71edceb` changes only its migration guide. Official Miuix Skills `7350cb86fce8baaaeaffc0b32dad75709a315bc8` now pin RC01; MIT licensing and the four reviewed local lifecycle additions are retained. Exact file hashes are recorded in `docs/product/miuix-095/skills.json`.
