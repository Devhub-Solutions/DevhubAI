#!/usr/bin/env bash
# Build toàn bộ dự án trên Linux: Rust core (2 chế độ) + Java modules.
# Dùng: ./scripts/build-linux.sh [--with-mistralrs]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUST_DIR="$ROOT/rust-core"
JAVA_DIR="$ROOT/java"

echo "== [1/3] Rust core: build mặc định (reference engine, nhanh) =="
( cd "$RUST_DIR" && cargo build --release )
echo "   -> $RUST_DIR/target/release/libqwen_rs_core.so"

echo "== [2/3] Rust tests =="
( cd "$RUST_DIR" && cargo test )

if [[ "${1:-}" == "--with-mistralrs" ]]; then
  # Profile release đã cấu hình sẵn cho máy ít RAM (LTO off, codegen-units=16,
  # opt-level=2 — xem rust-core/Cargo.toml). Không cần ghi đè bằng biến môi trường.
  echo "== [2b] Build kèm engine mistral.rs (feature mistralrs — build nặng nhưng an toàn RAM ≥ 4GB) =="
  ( cd "$RUST_DIR" && cargo build --release --features mistralrs )
  echo "   -> libqwen_rs_core.so giờ chứa MistralRsEngine"
fi

echo "== [3/3] Java modules (cần JDK 22+, khuyến nghị JDK 25 LTS) =="
( cd "$JAVA_DIR" && mvn -q install )

echo
echo "Hoàn tất. Chạy demo:"
echo "  QRS_LIB_PATH=$RUST_DIR/target/release/libqwen_rs_core.so \\"
echo "    java --enable-native-access=ALL-UNNAMED -cp \"$JAVA_DIR/devhubai-examples/target/classes:$JAVA_DIR/devhubai-core/target/classes\" \\"
echo "    vn.io.devhub.qwen.examples.QwenCli --lib $RUST_DIR/target/release/libqwen_rs_core.so --model stub:cli"
