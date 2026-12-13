# Miuix Android source dependency

Release baseline: 0.9.5-rc05 (`a5e9370f`). The Android adapters consume `16612b4c5830d8d6acd2d7ebea7bdb56161b512b` (verified 2026-12-09).

`upstream/` contains unmodified upstream commonMain/androidMain source, original build files and Apache-2.0 license. `source-lock.json` records each SHA-256. Hukori's composite-build adapters select Android/JDK21/SDK37.2/minSdk26 and omit publishing, examples, desktop/web/native targets. All nine runtime modules resolve from this snapshot, including `miuix-icons-symbol`.

Update the task-owned upstream Git checkout, review its diff, then run `python3 scripts/sync_miuix_source.py --source <checkout> --commit <full SHA>`. The importer refuses to overwrite modified source. Update adapter versions/dependencies and both substitution/version declarations together. Run `python3 scripts/sync_miuix_source.py --check` and the scheduled build with dependency lock/verification updates. Preserve the upstream license and source provenance in notices.

Unpublished upstream source requires Hukori regression and device acceptance on each newly locked snapshot.

The squircle module requires its upstream `bakeSquircleSdf` output. `squircle-sdf.gradle.kts` is generated verbatim from the locked build task (including its parameters), and the Android adapter wires the task output into commonMain. The importer verifies both its SHA-256 and its exact relationship to the imported build script; generated Kotlin remains a build output.

Import/provenance regressions run with `python3 -m unittest discover -s scripts -p test_miuix_source_sync.py`. They use an owned temporary Git repository and do not compile or execute the generated SDF task.

## Saved icon artwork

`legacy-artwork/` contains the Basic, Extended and Glass artwork from `bc1024d78a154f5167efff262ae5ed66264c481e` under the upstream Apache-2.0 license in `upstream/LICENSE`. The two artwork adapters compile it in the `com.hewei.hukori.artwork.legacy` package. Existing icon IDs and original searchable names resolve to their selected artwork at every weight. Miuix controls use the Symbol module from the current snapshot. `python3 scripts/check_miuix_artwork.py` reverses the namespace substitution and verifies every original source hash.
