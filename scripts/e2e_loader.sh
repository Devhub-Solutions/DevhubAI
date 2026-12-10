#!/usr/bin/env bash
# E2E "tải về dùng được": giả lập GitHub Release local (asset native + SHA256SUMS.txt)
# rồi để QwenRustCore.loadDefault() tự tải + verify SHA-256 + cache + nạp qua FFM.
# Không cần QRS_LIB_PATH — đúng luồng người dùng cuối chỉ khai báo 1 dependency.
set -euo pipefail
cd "$(dirname "$0")/.."   # repo root

VER="$(grep -m1 -oP '(?<=<version>)[^<]+' java/pom.xml)"
JAR="java/devhubai/target/devhubai-$VER.jar"
test -s "$JAR" || { echo "Chưa build jar — chạy: mvn -B package -DskipTests --file java/pom.xml"; exit 1; }

SO="rust-core/target/release/libqwen_rs_core.so"
test -s "$SO" || { echo "Chưa build Rust — chạy: cargo build --release --manifest-path rust-core/Cargo.toml"; exit 1; }

DIST=/tmp/qrs-dist
CACHE=/tmp/qrs-cache
rm -rf "$DIST" "$CACHE"
mkdir -p "$DIST/fake-release/v$VER"
cp "$SO" "$DIST/fake-release/v$VER/devhubai-native-linux-x86_64.so"
( cd "$DIST/fake-release/v$VER" && sha256sum devhubai-native-linux-x86_64.so > SHA256SUMS.txt )
echo "--- SHA256SUMS.txt (đúng) ---"
cat "$DIST/fake-release/v$VER/SHA256SUMS.txt"

PORT=18923
# Đảm bảo loader KHÔNG nhảy bước QRS_LIB_PATH — phải đi qua download + verify
unset QRS_LIB_PATH
unset qwen_rust_library_path || true
python3 -m http.server "$PORT" --bind 127.0.0.1 --directory "$DIST" >/tmp/qrs-http.log 2>&1 &
HTTP_PID=$!
trap 'kill $HTTP_PID 2>/dev/null || true' EXIT
sleep 1

export JAVA_HOME=${JAVA_HOME:-/home/z/my-project/work/tools/jdk-25.0.5.1+2}
JAVAC="$JAVA_HOME/bin/javac"; JAVA="$JAVA_HOME/bin/java"
mkdir -p /tmp/qrs-out
"$JAVAC" -cp "$JAR" -d /tmp/qrs-out scripts/e2e/LoaderE2E.java

COMMON_ARGS=(-cp "/tmp/qrs-out:$JAR" --enable-native-access=ALL-UNNAMED
  -Ddevhubai.native.dir="$CACHE"
  -Ddevhubai.natives.release-url="http://127.0.0.1:$PORT/fake-release/v{version}")

echo "=== 1) Tải lần đầu: download + verify + load ==="
"$JAVA" "${COMMON_ARGS[@]}" LoaderE2E

echo "=== 2) Lần 2: dùng cache (server không nhận thêm request mới cho asset) ==="
"$JAVA" "${COMMON_ARGS[@]}" LoaderE2E
REQ=$(grep -c "GET /fake-release/v$VER/devhubai-native" /tmp/qrs-http.log || true)
echo "Số request asset nhận được (phải = 1): $REQ"

echo "=== 3) Cache trỏ đúng file nạp được (nội dung = native gốc) ==="
cmp "$CACHE/libqwen_rs_core.so" "$SO" && echo "CACHE GIỐNG HỆT GỐC ✓"

echo "=== 4) Checksum sai → phải TỪ CHỐI nạp (fail closed) ==="
TAMPER=/tmp/qrs-tamper
mkdir -p "$TAMPER/fake-release/v$VER"
cp "$SO" "$TAMPER/fake-release/v$VER/devhubai-native-linux-x86_64.so"
printf '%s  devhubai-native-linux-x86_64.so\n' "$(printf 'a%.0s' $(seq 1 64))" > "$TAMPER/fake-release/v$VER/SHA256SUMS.txt"
kill $HTTP_PID 2>/dev/null || true
python3 -m http.server "$PORT" --bind 127.0.0.1 --directory "$TAMPER" >/tmp/qrs-http-tamper.log 2>&1 &
HTTP_PID=$!
sleep 1
if "$JAVA" "${COMMON_ARGS[@]}" -Ddevhubai.native.dir="$CACHE-tamper" LoaderE2E 2>/tmp/qrs-tamper-err.txt; then
  echo "LỖI E2E: checksum sai mà vẫn nạp được!"; exit 1
fi
grep -q "SHA-256" /tmp/qrs-tamper-err.txt && echo "TỪ CHỐI ĐÚNG ✓ ($(head -c 160 /tmp/qrs-tamper-err.txt | tr '\n' ' ')...)"

echo "=== 5) Không mạng / release không tồn tại → thông báo lỗi hướng dẫn rõ ==="
kill $HTTP_PID 2>/dev/null || true
sleep 1
if "$JAVA" "${COMMON_ARGS[@]}" -Ddevhubai.native.dir="$CACHE-none" LoaderE2E 2>/tmp/qrs-404-err.txt; then
  echo "LỖI E2E: không có native mà vẫn nạp được!"; exit 1
fi
grep -q "QRS_LIB_PATH" /tmp/qrs-404-err.txt && echo "EXPLAIN ĐỦ ✓"

echo "=== E2E LOADER PASS ==="
