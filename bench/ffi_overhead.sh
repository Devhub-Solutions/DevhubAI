#!/usr/bin/env bash
# FFI overhead microbench + bench harness với reference engine (kiểm chứng harness).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIB="$ROOT/rust-core/target/release/libqwen_rs_core.so"
JDK="${JAVA_HOME:?Cần JAVA_HOME}"
CP="$ROOT/java/devhubai-examples/target/classes:$ROOT/java/devhubai-core/target/classes"

echo "== FFI overhead (qrs_noop + generate round-trip) =="
"$JDK/bin/java" --enable-native-access=ALL-UNNAMED -cp "$CP" \
  com.devhub.io.vn.qwen.examples.QwenFfiOverhead --lib "$LIB" --iterations 5000000

echo
echo "== Smoke bench reference engine (không dùng cho báo cáo hiệu năng) =="
"$JDK/bin/java" --enable-native-access=ALL-UNNAMED -cp "$CP" \
  com.devhub.io.vn.qwen.examples.QwenBench \
  --lib "$LIB" --model stub:bench --engine reference \
  --prompts "$ROOT/bench/prompts.txt" --runs 2 --max-tokens 16 \
  --csv "$ROOT/bench/results/bench_reference_smoke.csv"
