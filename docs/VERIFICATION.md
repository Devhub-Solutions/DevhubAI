# VERIFICATION — Bằng chứng đã chạy thật trong sandbox

> Sandbox: Debian, 2 vCPU, 3GB RAM, CPU có AVX-512+VNNI+BF16.
> Toolchain cài trong phiên: Rust 1.100.1, JDK Temurin 25.0.5.1 (LTS), Maven 3.9.16.
> Ngày chạy: 2026-12-09.

## 1. Rust

```
$ cargo test
running 41 tests
test result: ok. 41 passed; 0 failed; 0 ignored; 0 measured
```

Các nhóm test:
- ABI: version/abi/noop, registry lifecycle + stale handle, config invalid (JSON/giá trị),
  generate không model, GGUF fast-fail (sai magic/thư mục thiếu), determinism + JSON đầy đủ,
  empty prompt, UTF-8 lỗi → mã sạch, buffer too small → resize, stream TOKEN/STATS/DONE,
  callback stop → CANCELLED, cancel từ thread khác, ERR_BUSY + tự hồi phục,
  stats merge (handle/abi/isa/registry_active), last_error sống qua buffer nhỏ, NULL args.
- Reference engine: deterministic cùng seed khác seed, GGUF reject, stream + stats,
  callback stop, cancel flag.
- Registry: lifecycle, BusyGuard tự hồi phục khi panic.
- ISA/GGUF: mask không zero, mô tả ISA, header GGUF ok/sai/version lạ/file thiếu.

Build release: `target/release/libqwen_rs_core.so` (~0.68 MB, engine=reference).

Feature `mistralrs`: `cargo tree --features mistralrs` resolve OK (mistralrs 0.8.1,
candle-core 0.10.2, tokio 1.54.1). Engine `mistralrs.rs` viết theo đúng API đã đọc từ
source crate thực tế (GgufModelBuilder, BlockingModel, RequestBuilder.set_sampling,
PagedAttentionConfig, IsqType, SpeculativeConfig{gamma}, BlockingStream Response::Chunk/Done).
Việc compile feature được CI job `rust-mistralrs` xác thực (RAM sandbox 3GB không đủ
build candle — documented).

## 2. Java (mvn test, QRS_LIB_PATH trỏ tới cdylib thật)

```
RustCoreLifecycleTest  : Tests run: 8,  Failures: 0, Errors: 0
RustCoreInferenceTest  : Tests run: 10, Failures: 0, Errors: 0
JsonUtilTest           : Tests run: 6,  Failures: 0, Errors: 0
EngineStatsTest        : Tests run: 2,  Failures: 0, Errors: 0
ConfigJsonTest         : Tests run: 5,  Failures: 0, Errors: 0
SpiDiscoveryTest       : Tests run: 2,  Failures: 0, Errors: 0
devhubai-core total    : Tests run: 33, Failures: 0, Errors: 0
StarterAutoConfigTest  : Tests run: 3,  Failures: 0, Errors: 0   (Spring context chạy với lib thật)
BUILD SUCCESS
```

Conformance cross-language (byte-for-byte):
```
prompt "hello world", seed=42, max_tokens=8
Rust GOLDEN : tok core thread safe stream core ffm thread
Java assert : PASS (generateMatchesRustGoldenByteForByte)
```

## 3. Demo chạy thật

```
$ QwenCli --lib libqwen_rs_core.so --model stub:cli --engine reference --stream --max-tokens 12
library : .../libqwen_rs_core.so
version : qwen-rust-core 0.1.0 (engine=reference) abi=1
isa     : AVX-512+VNNI+BF16 (mask=95)
tok core thread safe stream core ffm thread llm llm core batch
[stream] TTFT=25.8ms | 171.6 tok/s | cancelled=false
stats   : engine=reference model=loaded runs=1 out=12 tok TTFT=25.8ms tok/s=171.6
```

## 4. Microbench FFI (sandbox 2 vCPU)

```
qrs_noop            : 10.6 ns/call   (2,000,000 calls)
generate round-trip : 48.5 µs/call   (FFM + JSON envelope + engine reference, 2 token, 0 delay)
```

→ "Thuế" FFI ~10ns/call, không đáng kể so với inference thật (ms/token).
Benchmark harness đã chạy đầy đủ 10 prompts × 2 runs → CSV
(`bench/results/bench_reference_smoke.csv`, label reference — không dùng cho báo cáo).

## 5. Mô hình thật (GGUF Qwen3) — hướng dẫn để chạy trên máy 8 vCPU/8GB

Sandbox không đủ RAM tải/build mistralrs feature + tải GGUF (~430MB cho 0.6B Q4_K_M),
nên bước này để lại kịch bản chuẩn:
1. `cargo build --release --features mistralrs`
2. Tải `Qwen3-0.6B-Q4_K_M.gguf` từ repo chính thức Qwen/Qwen3-0.6B-GGUF
3. `./scripts/e2e_mistralrs.sh /models/Qwen3-0.6B-Q4_K_M.gguf 8`
4. Đối chiếu ngưỡng trong `docs/BENCHMARK_PLAN.md`

---

# V2 — Vòng kiểm thử lần 2 (2026-12-09, cùng sandbox)

## V2.1. Thay đổi mã nguồn theo khuyến nghị báo cáo lần 1

| Khuyến nghị | Thay đổi | Bằng chứng |
|---|---|---|
| Rec-2: chính thức hoá profile build edge | `[profile.release]` = opt-level 2, lto off, codegen-units 16 trong `rust-core/Cargo.toml` + ghi chú cho máy build mạnh | `cargo build --release --features mistralrs` hoàn tất 10,6 s (cache không bị vô hiệu — profile khớp cấu hình đã ghi đè bằng env của vòng 1) |
| Rec-3: stop_sequences hai phía | Rust `GenParams.stop` + validate (≤8 chuỗi, mỗi chuỗi ≤256 ký tự) → `StopTokens::Seqs`; reference engine cắt đúng vị trí stop, không áp lên echo prompt; Java đã sẵn `GenParams.addStop` | 6 test Rust mới (config 2, reference 4) + 2 test Java cross-language (`stopSequenceTruncatesOutputCrossLanguage`, `stopSequenceAppliesInStreamCrossLanguage`) |
| Rec-4: đơn vị token thống nhất + đo RAM | QwenBench lấy delta `output_tokens`/`prompt_tokens` từ engine stats (bỏ đếm từ); thêm cột `decode_tok_per_s`, `rss_kb`, `peak_kb` (VmRSS/VmHWM từ /proc/self/status) và dòng MEMORY ở summary | CSV v2 cho cả 0.6B và 1.7B có đầy đủ cột mới; MEMORY peak in đúng (3.057.084 kB cho run 1.7B cuối) |
| Rec-5: speculative GGUF | Xác minh crates.io: 0.8.1 vẫn là bản mới nhất (2026-12-09); đọc source SDK: `TextSpeculativeBuilder::build_pipeline` cứng `NormalLoaderBuilder`, helpers đều `pub(crate)` → không wire được từ ngoài một cách ổn định; sửa hành vi GGUF+speculative từ *âm thầm bỏ qua* sang trả `ERR_CONFIG_INVALID` kèm hướng dẫn | Test `speculative_with_gguf_fails_clearly` pass; hành vi được ghi trong README mục 7/9 |

## V2.2. Test tự động sau khi vá

```
$ cargo test                          → 47 passed; 0 failed   (không feature)
$ cargo test --release --features mistralrs
                                      → 49 passed; 0 failed   (gồm 2 test engine mistralrs)
$ mvn test (QRS_LIB_PATH = cdylib thật)
  devhubai-core: 35 passed (gồm 2 test stop mới) | starter: 3 passed
Tổng: 49 + 38 = 87 test pass
```

Ghi chú môi trường: sandbox chỉ còn ~1,2 GB đĩa nên `cargo test --features mistralrs`
(chế độ dev profile) không đủ chỗ; dùng `cargo test --release --features mistralrs`
(deps release đã cache). Đã thêm `[profile.dev] debug = "line-tables-only"` để giảm
dung lượng target/ cho các lần sau.

## V2.3. E2E thật với Qwen3-1.7B-Q4_K_M.gguf (bartowski/Qwen_Qwen3-1.7B-GGUF)

Model: `Qwen3-1.7B-Q4_K_M.gguf`, 1.282.439.584 byte, sha256 72c5c3cb38fa32d5...
Nạp GGUF hợp lệ (fast-fail header OK), engine mistralrs, CPU-only AVX-512+VNNI+BF16,
2 vCPU, 4 GB RAM sandbox.

```
$ QwenCli --model Qwen3-1.7B-Q4_K_M.gguf --engine mistralrs --stream --max-tokens 64 \
    --prompt "Giới thiệu Java FFM trong 3 câu"
→ stream tiếng Việt mượt, không lẫn khối <think> (enable_thinking=false giữ nguyên hiệu lực):
  "Java FFM là một thư viện Java được sử dụng để xử lý các tác vụ liên quan đến
   **File, Folder và Metadata**. FFM hỗ trợ các thao tác như"
```

```
$ QwenCli ... --max-tokens 64 --prompt "Viết một hàm Rust đọc file văn bản"   (không stream)
→ 64/64 token, TTFT=16,6 s, 1,1 tok/s, wall 75,2 s
```

```
$ QwenCli ... --stream --max-tokens 96 --stop "Bước" --prompt "Viết một hàm Rust đọc file văn bản"
→ DỪNG SỚM đúng vị trí: 52/96 token (thay vì chạy hết 96); SDK 0.8.1 chuyển chuỗi
  stop nhiều-token sang stop_strings tầng detokenizer — phần chuỗi dừng có thể còn
  sót ở delta cuối tuỳ ranh giới chunk (đã ghi chú trong báo cáo).
```

Benchmark (QwenBench v2 — token từ engine, cùng cấu hình 2 model: prompt 23 token,
sinh 64 token, 2 vòng/prompt):

| Chỉ số (trung bình 6 run) | Qwen3-0.6B-Q4_K_M | Qwen3-1.7B-Q4_K_M |
|---|---|---|
| TTFT | 5,45 s | 16,80 s |
| Tổng thời gian 64 token | 26,81 s | 75,42 s |
| Tok/s end-to-end (gồm TTFT) | 2,388 | 0,849 |
| Tok/s decode (loại TTFT) | 2,995 | 1,092 |
| Peak RSS tiến trình | 1,67 GB | 2,92 GB |

Tương quan hợp lý: model lớn hơn 2,8× tham số → decode chậm ~2,7×, RSS tăng ~1,75 GB
(khớp dung lượng file GGUF tăng ~0,8 GB + KV cache/paged attention lớn hơn).

CSV: `bench/results/bench_mistralrs_qwen3_0.6b_v2.csv`,
`bench/results/bench_mistralrs_qwen3_1.7b.csv` (cùng phương pháp đo).

Smoke test reference engine sau vá: PASS (12 token, TTFT 25,8 ms, 168,8 tok/s).

---

# V3 — Gate bộ nhớ: một cửa cho mọi call site (2026-12-10)

## V3.1. Bài toán

Rủi ro còn tồn tại của vòng 2: máy 4 GB không chạy được 2 suy luận song song
(model 1.7B peak ~2,92 GB), trong khi call site gọi engine rải rác ở nhiều nơi
(CLI, bench, service Spring, job) — không thể trông từng lập trình viên tự
check RAM ở từng nơi. Yêu cầu: "method java viết nhiều nơi nhưng tiến trình xử
lý chỉ chạy khi đủ bộ nhớ".

## V3.2. Thiết kế + thay đổi mã nguồn

| Thành phần | File mới/sửa | Vai trò |
|---|---|---|
| `vn.io.devhub.qwen.gate` (mới) | `MemoryProbe`, `SystemMemory`, `MemoryGateOptions`, `MemoryGate`, `GatePermit`, `GateStats`, `GatedEngine`, `QwenEngines` | slot model + permit run dùng chung JVM, kiểm `MemAvailable` trước mọi loadModel/generate/generateStream |
| `ErrorCodes` (sửa) | `ERR_MEM_GATE=-1001`, `ERR_GATE_TIMEOUT=-1002` | dải mã gate phía Java (không thuộc ABI Rust) |
| `QwenFfmException` (sửa) | `isMemoryDenied/isGateTimeout/isGateError` | phân loại lỗi cho nghiệp vụ |
| `RustCoreProvider` (sửa) | bọc `GatedEngine` mặc định | mọi engine qua đường SPI tự chịu gate |
| Starter Spring (sửa) | `QwenRustProperties.Gate` + auto-config bọc gate, HealthIndicator kèm `gate*` detail | cấu hình `qwen.rust.gate.*` |
| Examples (sửa) | `QwenCli` (+`--no-gate`, in gateStats), `QwenBench` | demo call site đi qua gate |
| Docs (mới/sửa) | `docs/MEMORY_GATE.md`, README mục 7 + đánh số lại, VERIFICATION V3 | thiết kế, cấu hình, giới hạn |

Ngưỡng reserve auto lấy từ số đo thật vòng 2: 1.7B (file 1,28 GB → peak 2,92 GB)
→ reserve 1,6 GB; 0.6B (file 0,48 GB → peak 1,67 GB) → reserve 1,2 GB.

## V3.3. Test sau khi vá

```
$ cargo test                          → 47 passed; 0 failed
$ mvn test (QRS_LIB_PATH = .so release vừa build)
  devhubai-core: 52 passed (thêm 17 test gate: MemoryGateTest 11 + MemoryGateOptionsTest 6)
  spring-boot-starter: 3 passed
Tổng: 47 + 55 = 102 test pass
```

Môi trường vòng này: JDK 25.0.5.1 (Temurin), Maven 3.9.9, Rust 1.100.1.
`.so` release của reference engine đã build lại từ nguồn hiện hành (11,2 s,
profile edge) — bản prebuilt cũ (09/12) thiếu stop_sequences nên 2 test
cross-language fail khi dùng nó; dùng `.so` mới là pass hết.

## V3.4. E2E qua gate trên sandbox 4 GB

```
$ QwenCli --model Qwen3-1.7B-Q4_K_M.gguf --engine reference --stream --max-tokens 8
gate    : MemoryGateOptions{maxRuns=1, maxModels=1, reserve=auto, minFreeToRun=192 MB, waitTimeout=10000 ms}
gateStats: load ok=1 deny=0/0 | run ok=1 deny=0/0 | RAM khả dụng=3461 MB
→ cần 1,28 GB (file) + 1,6 GB (reserve auto) = 2,88 GB ≤ 3,46 GB → CHO QUA

$ QwenCli ... -Dqwen.gate.reserve-mb=3600 -Dqwen.gate.wait-timeout-ms=2000
ERR_MEM_GATE (-1001): Không nạp model: cần ≥ 4.7 GB RAM khả dụng, hiện có 3.4 GB...
→ TỪ CHỐI SẠCH trước khi chạm native (không OOM-kill)
```

Kịch bản test đơn vị đã chứng minh (pure JVM): thiếu RAM → `QwenFfmException`
mà engine giả không nhận bất kỳ lời gọi nào; slot model giữ đến `close()`
(engine thứ hai nhận `ERR_GATE_TIMEOUT` cho tới khi engine thứ nhất đóng);
run song song bị dồn hàng đợi theo `max-runs=1` (không còn ERR_BUSY native
lộ ra ngoài); RAM nhả giữa chừng → hàng đợi tự đi qua.

## V3.5. Khuyến nghị còn lại (trung thực)

- Gate là per-JVM: cài sản xuất nên chạy MỘT service process; chặn chéo tiến
  trình cần cgroups/swap/file-lock ở tầng OS (máy thực RAM ≥ 6 GB hoặc có swap
  vẫn là điều kiện gốc — gate không thay thế).
- `QwenFfiOverhead`/`DebugStream` giữ engine thô (đo thuế FFI đúng nghĩa).
- theo dõi mistral.rs 0.8.2+ cho speculative GGUF (khuyến nghị kế thừa vòng 2).
