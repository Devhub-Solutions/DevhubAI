#!/usr/bin/env bash
# Smoke test end-to-end: load lib → tạo engine → load model stub → stream → đóng.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIB="$ROOT/rust-core/target/release/libqwen_rs_core.so"
JDK="${JAVA_HOME:-}"

if [[ -z "$JDK" ]]; then
  echo "Cần JAVA_HOME trỏ tới JDK 22+ (khuyến nghị JDK 25 LTS)" >&2
  exit 1
fi

CP="$ROOT/java/devhubai-examples/target/classes:$ROOT/java/devhubai-core/target/classes"
exec "$JDK/bin/java" --enable-native-access=ALL-UNNAMED -cp "$CP" \
  vn.io.devhub.qwen.examples.QwenCli \
  --lib "$LIB" \
  --model stub:smoke \
  --engine reference \
  --stream --max-tokens 12 \
  --prompt "Smoke test Java FFM -> Rust core"
