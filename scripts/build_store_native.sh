#!/usr/bin/env bash
set -euo pipefail
root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
exec python3 "$root/scripts/build_native.py" --kind lmdb --output "$root/core-store/build/native/jni" "$@"
