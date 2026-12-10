#!/usr/bin/env bash
# End-to-end với model Qwen3 GGUF thật qua mistral.rs engine.
#
# Yêu cầu:
#   1. libqwen_rs_core.so đã build với --features mistralrs
#   2. Model GGUF (khuyến nghị lần lượt):
#        Qwen3-0.6B GGUF Q4_K_M  (~430MB) — edge baseline
#        Qwen3-1.7B GGUF Q4_K_M  (~1.1GB) — once 0.6B đạt target
#   3. (Tuỳ chọn) tokenizer_dir nếu GGUF không nhúng tokenizer
#
# Ví dụ:
#   ./scripts/e2e_mistralrs.sh /models/Qwen3-0.6B-Q4_K_M.gguf 8
set -euo pipefail

MODEL="${1:-}"
THREADS="${2:-8}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIB="$ROOT/rust-core/target/release/libqwen_rs_core.so"
JDK="${JAVA_HOME:?Cần JAVA_HOME}"

[[ -f "$MODEL" ]] || { echo "Dùng: $0 <đường-dẫn-gguf> [n_threads]" >&2; exit 1; }
[[ -f "$LIB" ]] || { echo "Chưa có $LIB — build với: (cd rust-core && cargo build --release --features mistralrs)" >&2; exit 1; }

CP="$ROOT/java/devhubai-examples/target/classes:$ROOT/java/devhubai-core/target/classes"

echo "== E2E mistralrs: $MODEL, threads=$THREADS =="
"$JDK/bin/java" --enable-native-access=ALL-UNNAMED -Xss8m -cp "$CP" \
  vn.io.devhub.qwen.examples.QwenCli \
  --lib "$LIB" \
  --model "$MODEL" \
  --engine mistralrs \
  --stream --max-tokens 64 \
  --prompt "Giới thiệu về kiến trúc Java FFM kết hợp Rust core trong 3 câu."

echo
echo "== Benchmark ngắn =="
"$JDK/bin/java" --enable-native-access=ALL-UNNAMED -Xss8m -cp "$CP" \
  vn.io.devhub.qwen.examples.QwenBench \
  --lib "$LIB" \
  --model "$MODEL" \
  --engine mistralrs \
  --prompts "$ROOT/bench/prompts.txt" \
  --runs 3 --max-tokens 128 \
  --csv "$ROOT/bench/results/bench_mistralrs_$(date +%Y%m%d_%H%M%S).csv"
