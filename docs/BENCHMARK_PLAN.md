# Kế hoạch benchmark chi tiết (TTFT / tok/s trên edge CPU)

> Thiết kế theo yêu cầu "không có benchmark sẵn → tự thiết kế" của báo cáo
> kiến trúc. Chạy trên máy đã chốt: **8 vCPU / 8GB RAM / Linux x86-64 / AVX-512**.

## 1. Số liệu cần đo

- **TTFT** (ms): thời gian từ gửi prompt tới token đầu tiên — số chính cho edge.
- **tok/s giải mã** (sau token đầu): throughput thực tế.
- **tok/s trung bình cả run** (stats JSON `avg_tok_per_s`).
- **FFI overhead** (ns/call noop; µs round-trip) — "thuế" kiến trúc cố định.
- RSS bộ nhớ tiến trình Java khi chạy (đo ngoài bằng `/usr/bin/time -v`).

## 2. Ma trận chạy

| Trục | Giá trị |
|---|---|
| Model | Qwen3-0.6B, Qwen3-1.7B (GGUF chính thức của Qwen) |
| Quant | Q4_K_M, Q6_K |
| ISA build | build mặc định (auto-dispatch AVX-512) |
| Speculative | off; on (chỉ khi dùng safetensors 0.6B draft — GGUF chờ SDK) |
| Threads | 4, 6, 8 |
| Warmup | 1 run/prompt trước đo |
| Runs | 3/prompt × 10 prompt (bench/prompts.txt — VI + EN) |
| context_len | 4096 |

Mỗi tổ hợp = một file CSV `bench/results/bench_mistralrs_<model>_<quant>_<threads>.csv`.

## 3. Cách chạy

```bash
# 0. Build engine thật (một lần, RAM >= 8GB):
(cd rust-core && cargo build --release --features mistralrs)

# 1. FFI overhead (không phụ thuộc model):
bench/ffi_overhead.sh

# 2. End-to-end CLI + bench:
./scripts/e2e_mistralrs.sh /models/Qwen3-0.6B-Q4_K_M.gguf 8

# 3. Đo bộ nhớ kèm:
/usr/bin/time -v java --enable-native-access=ALL-UNNAMED \
  -cp java/devhubai-examples/target/classes:java/devhubai-core/target/classes \
  vn.io.devhub.qwen.examples.QwenBench --lib rust-core/target/release/libqwen_rs_core.so \
  --model /models/Qwen3-0.6B-Q4_K_M.gguf --engine mistralrs \
  --prompts bench/prompts.txt --runs 3 --max-tokens 128 \
  --csv bench/results/bench_06b_q4k_t8.csv
```

## 4. Ngưỡng chốt go/no-go (ngày thứ 15 theo báo cáo kiến trúc)

| Chỉ số | Ngưỡng chốt (mục tiêu thiết kế, CHƯA phải kết quả đo) |
|---|---|
| TTFT Qwen3-0.6B Q4_K_M, prompt ≤ 512 token, 8 thread | ≤ 300 ms |
| tok/s giải mã 0.6B | ≥ 15 |
| tok/s giải mã 1.7B | ≥ 6 |
| FFI overhead thêm vào mỗi token | ≤ 1% thời gian/token |
| RSS tiến trình (0.6B, ctx 4096) | ≤ 1.6 GB |

> Lưu ý trung thực: các con số trong bảng trên là **ngưỡng mục tiêu** để chốt
> go/no-go, không phải kết quả đã đo. Kết quả thật điền vào
> `bench/results/` + cập nhật bảng này sau đợt chạy đầu.

## 5. Schema CSV

`engine,model,prompt_id,prompt_tokens,output_tokens,ttft_ms,total_ms,tok_per_s,cancelled,note`

- `ttft_ms` lấy từ stats native (thời gian prefill thật của engine).
- `total_ms` là wall-time đo phía Java (gồm FFM + JSON — đúng góc nhìn ứng dụng).
- `tok_per_s` = output_tokens / (total_ms - ttft_ms).

## 6. Quy tắc chống kết quả "đẹp giả"

1. Reference engine chỉ dùng để kiểm chứng harness (label `engine=reference`) —
   tuyệt đối không đưa vào báo cáo hiệu năng.
2. Luôn ghi kèm `qrs_version()` và `qrs_detect_isa()` vào đầu log chạy.
3. Không đổi config giữa các run trong cùng file CSV.
4. Báo cáo so sánh "FFM→Rust core" vs "FFM→llama.cpp trực tiếp" (Phương án D cũ)
   phải dùng cùng model, cùng quant, cùng máy, cùng prompts.
