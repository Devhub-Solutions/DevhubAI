#!/usr/bin/env bash
# Chạy toàn bộ test: Rust (cargo test) + Java (mvn test, đặt QRS_LIB_PATH tự động).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIB="$ROOT/rust-core/target/release/libqwen_rs_core.so"

if [[ ! -f "$LIB" ]]; then
  echo "libqwen_rs_core.so chưa có — build trước:" >&2
  echo "  (cd rust-core && cargo build --release)" >&2
  exit 1
fi

echo "== Rust tests =="
( cd "$ROOT/rust-core" && cargo test )

echo "== Java tests (QRS_LIB_PATH=$LIB) =="
export QRS_LIB_PATH="$LIB"
( cd "$ROOT/java" && mvn test )

echo
echo "OK — toàn bộ test pass."
