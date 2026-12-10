# devhubai — Rust core SPI cho Java FFM chạy Qwen3

> Quyết định kiến trúc đã chốt: **Java FFM (JEP 454, JDK 25 LTS) → Rust core (C ABI `qrs_*`) → mistral.rs**.
> Rust core là "vùng đệm an toàn bộ nhớ" giữa Java và engine inference; mọi kỹ thuật
> tăng tốc đã được xác minh ở openset-llm (speculative decoding, AVX-512/ISA aware,
> prefill batch lớn, paged KV, ISQ, warmup) được tích hợp tại lớp Rust.

## 1. Kiến trúc

```text
┌──────────────────────────── Java (JDK 25 LTS, FFM final) ────────────────────────────┐
│  devhubai — MỘT artifact (api/rust/gate/model + spring auto-config)  examples (CLI/Bench) │
│  QwenChatModel │ HealthIndicator │ QwenEngineSpi (ServiceLoader SPI)                 │
│                     ▼                                                                 │
│  vn.io.devhub.qwen.rust.QwenRustCore (downcall) — Arena buffer-fill, upcall Arena.ofShared│
└───────────────────────────────────────┬───────────────────────────────────────────────┘
                                        │ C ABI ổn định qrs_* (JSON config, buffer-fill)
┌───────────────────────────────────────▼───────────────────────────────────────────────┐
│                     Rust core — libqwen_rs_core.so (cdylib)                           │
│  Registry handle tuần tự (không raw pointer qua FFI) • TLS error • catch_unwind       │
│  GGUF fast-fail • ISA detect (AVX-512/VNNI/BF16/AVX2/NEON) • BusyGuard                │
│       Engine trait ──┬── MistralRsEngine (feature "mistralrs") — thực chiến            │
│                      └── ReferenceEngine (deterministic) — CI/test nhanh               │
│   Kỹ thuật openset-llm: speculative decoding • prefill batch → max_num_seqs           │
│   paged KV (mistral.rs) • ISQ • warmup-on-load • ISA-aware kernels (candle/gemm)      │
└───────────────────────────────────────┬───────────────────────────────────────────────┘
                                        │
                          mistral.rs 0.8.x → candle (Rust) → AVX-512/NEON kernels
```

**Vì sao bộ nhớ an toàn hơn FFM → C++ trực tiếp?** Xem `docs/MEMORY_SAFETY.md` —
tóm tắt: Java không bao giờ giữ raw pointer của Rust (registry handle), Rust không
cấp phát chuỗi phải free tay (buffer-fill do Java sở hữu), panic không qua FFI,
engine mistral.rs/candle là Rust an toàn bộ nhớ thay vì C++ quản lý bộ nhớ thủ công.

**Lưu ý trung thực về openset-llm:** dự án bạn trích dẫn
(<https://github.com/opensetlabs/openset-llm>) sau khi kiểm tra là **Python/C++**,
không phải Rust; phần "cách xử lý" của nó (19.67 tok/s nhờ AVX-512 + speculative
decoding trên CPU) là *kỹ thuật*, đã được port nguyên tắc sang lớp Rust core ở đây.
Engine thực chiến là **mistral.rs** theo yêu cầu.

## 2. Cấu trúc repo

```text
rust-core/                       # Rust workspace (cdylib + rlib cho test)
├── crates/qwen-rust-core/src/
│   ├── abi.rs                   # C ABI qrs_* + 20 unit test tự gọi ABI
│   ├── engine.rs                # Engine trait + Registry handle an toàn
│   ├── config.rs                # EngineConfig/GenParams (JSON, forward-compatible)
│   ├── engines/reference.rs     # engine deterministic cho CI
│   ├── engines/mistralrs.rs     # engine mistral.rs 0.8.1 (feature mistralrs)
│   ├── isa.rs, gguf.rs, error.rs
examples/                        # CLI + bench (module demo NGOÀI reactor — build như người dùng cuối)
java/
├── devhubai/                    # MỘT artifact duy nhất vn.io.devhub:devhubai (jar ~100 KB, KHÔNG chứa native)
│   └── vn/io/devhub/qwen/       # api (FFM/SPI) • rust (loader/binding) • gate • model • spring (auto-config nhúng)
bench/                           # prompts + scripts + results CSV
scripts/                         # build-linux.sh, run_java_tests.sh, smoke_test.sh, e2e_mistralrs.sh
docs/                            # ABI-SPI.md, MEMORY_SAFETY.md, MEMORY_GATE.md, MODEL_MANAGER.md, BENCHMARK_PLAN.md, VERIFICATION.md, MAVEN_PUBLISH.md
.github/workflows/               # ci.yml (test 5 OS) + release.yml (native → GitHub Release + SHA256SUMS, SDK → Central Portal)
```

## 3. Build nhanh

Yêu cầu: Rust 1.75+ (stable), JDK 22+ (khuyến nghị JDK 25 LTS), Maven 3.9+.

```bash
./scripts/build-linux.sh                 # Rust build + test + Maven install
./scripts/build-linux.sh --with-mistralrs  # + engine mistral.rs (build nặng, RAM ≥ 8GB)
```

Sản phẩm: `rust-core/target/release/libqwen_rs_core.so` (`.dylib`/`.dll` trên macOS/Windows).

## 4. Chạy test chi tiết

```bash
./scripts/run_java_tests.sh    # cargo test + mvn test (tự đặt QRS_LIB_PATH)
./scripts/smoke_test.sh        # demo end-to-end streaming
```

Kết quả đã chạy thật (chi tiết `docs/VERIFICATION.md`):

| Bộ test | Số lượng | Kết quả |
|---|---|---|
| `cargo test` (ABI + registry + stream + cancel + busy + GGUF) | 41 | **41 pass** |
| `mvn test` devhubai (FFM lifecycle, golden conformance, stream, busy, UTF-8 VI, gate, model manager, spring auto-config, loader download/checksum) | 105 | **105 pass** |

Điểm nhấn conformance: Java và Rust cùng sinh **byte-for-byte** output cho
`("hello world", seed=42, n=8)` → `tok core thread safe stream core ffm thread`.

## 5. Demo streaming từ Java

```bash
java --enable-native-access=ALL-UNNAMED \
  -cp examples/target/classes:java/devhubai/target/classes \
  vn.io.devhub.qwen.examples.QwenCli \
  --lib rust-core/target/release/libqwen_rs_core.so \
  --model /models/Qwen3-0.6B-Q4_K_M.gguf \
  --engine mistralrs --stream --max-tokens 64 \
  --prompt "Giới thiệu Java FFM trong 3 câu"
```

Với model thật cần lib build kèm `--features mistralrs`:
`./scripts/e2e_mistralrs.sh /models/Qwen3-0.6B-Q4_K_M.gguf 8`.

## 6. Dùng trong ứng dụng Spring (Java hưởng trọn)

```java
// application.yml:
// qwen.rust.library-path=/opt/qwen/libqwen_rs_core.so
// qwen.rust.model-path=/opt/models/Qwen3-0.6B-Q4_K_M.gguf
// qwen.rust.n-threads=8
// qwen.rust.speculative.enabled=false

@RequiredArgsConstructor
@Service
public class ChatService {
    private final QwenChatModel qwen;            // bean tự sinh từ auto-config nhúng trong devhubai

    public String ask(String question) {
        return qwen.chat(question,
                GenParams.builder().maxTokens(256).temperature(0.6).build());
    }
}
```

Actuator: `GET /actuator/health/qwenEngine` trả engine, modelLoaded, ISA, tok/s — và khi engine đi qua gate còn kèm `gate*` (số lần cho/từ chối, RAM khả dụng).

Không Spring? Dùng SPI thuần — **luôn bọc gate** (một cửa duy nhất, xem mục 7):

```java
try (QwenEngineSpi raw = new QwenRustEngine(QwenRustCore.loadDefault(),
        RustConfig.builder().engine("auto").nThreads(8).build());
     QwenEngineSpi qwen = vn.io.devhub.qwen.gate.QwenEngines.gated(raw)) {
    qwen.loadModel(Path.of("Qwen3-0.6B-Q4_K_M.gguf")); // gate: slot model + kiểm tra RAM
    qwen.generateStream("Xin chào", GenParams.defaults(),
            token -> { System.out.print(token); return true; }); // gate: permit run + kiểm tra RAM
} // close(): trả slot model về gate
```

## 7. Gate bộ nhớ — một cửa cho mọi call site (mới)

Bài toán thực tế (máy edge 4 GB): model 1.7B chiếm peak ~2,92 GB nên **không thể** chạy 2
suy luận song song hay nạp 2 model; nhưng code gọi engine nằm rải rác ở nhiều nơi (CLI,
bench, service Spring, scheduled job…) — không thể trông từng lập trình viên nhớ tự
check RAM ở từng call site.

Giải pháp: **gate bộ nhớ tập trung** (package `vn.io.devhub.qwen.gate`). Mọi call site giữ
nguyên API `QwenEngineSpi` cũ; chỉ cần engine được tạo qua một trong các điểm đã bọc
gate thì mọi lời gọi `loadModel/generate/generateStream` tự động:

1. `loadModel`: lấy **slot model** (toàn JVM tối đa `max-models`) + kiểm tra
   `MemAvailable ≥ size(file) + reserve` (reserve tự suy theo mốc đo thật:
   ≥ 900 MB file → 1,6 GB; ≥ 300 MB → 1,2 GB; nhỏ → 512 MB). Slot giữ đến khi
   engine `close()` — nạp đè model to hơn chỉ kiểm RAM thêm.
2. `generate`/`generateStream`: lấy **permit run** (tối đa `max-runs`) + kiểm tra
   `MemAvailable ≥ min-free-run-mb`; thiếu thì xếp hàng chờ đến `wait-timeout-ms`,
   quá hạn → lỗi sạch `ERR_MEM_GATE` (-1001) / `ERR_GATE_TIMEOUT` (-1002) kèm số liệu
   cần/có để xử lý — không bao giờ chạm xuống native khi RAM không đủ.

Điểm tạo engine đã tự bọc gate:

| Điểm tạo | Bọc gate? | Cấu hình |
|---|---|---|
| SPI `RustCoreProvider` (ServiceLoader, `QwenEngineProvider.find`) | có, mặc định | `-Dqwen.gate.*` |
| Starter Spring (`QwenRustAutoConfiguration`) | có, mặc định | `qwen.rust.gate.*` |
| Thủ công | `QwenEngines.gated(rawEngine)` | options/preset |
| Tool đo FFI thuần (`QwenFfiOverhead`, `DebugStream`) | không (đo thuế FFI thô) | — |

Cấu hình nhanh:

```bash
-Dqwen.gate.enabled=false           # tắt gate (CI máy mạnh)
-Dqwen.gate.max-runs=1              # số run đồng thời toàn JVM (mặc định 1)
-Dqwen.gate.max-models=1            # số model nạp đồng thời (mặc định 1)
-Dqwen.gate.reserve-mb=-1           # -1 = auto theo size model (mốc đo 0.6B/1.7B)
-Dqwen.gate.min-free-run-mb=192     # RAM tối thiểu để bắt đầu run
-Dqwen.gate.wait-timeout-ms=10000   # hạn chờ hàng đợi
-Dqwen.gate.model-size-mb=0         # 0 = tự đo từ file model
```

Spring (application.yml):

```yaml
qwen:
  rust:
    gate:
      enabled: true
      max-runs: 1
      max-models: 1
      reserve-mb: -1
      min-free-run-mb: 192
      wait-timeout-ms: 10000
```

Chi tiết thiết kế + số liệu đo + giới hạn (gate là per-JVM — không thay swap, không
bảo vệ tiến trình hệ điều hành khác): `docs/MEMORY_GATE.md`.

## 8. Vòng đời model — model ngoài package, SDK publish lên Maven (mới)

SDK đưa lên Maven **KHÔNG đóng gói model**: JAR chỉ vài trăm KB metadata; import
thư viện/ khởi động/ tạo bean không có một byte tải nào. Model chỉ tải đúng MỘT
lần vào cache cục bộ khi cần, từ lần sau nạp từ đĩa — `QwenRuntime` là “một cửa”
gộp vòng đời model + gate bộ nhớ:

**Tọa độ Maven** (groupId `vn.io.devhub`, package gốc `vn.io.devhub.qwen`) —
chung mẫu với FlowSQL: **CHÍNH XÁC MỘT dependency cho mọi trường hợp**:

```xml
<dependency>
  <groupId>vn.io.devhub</groupId>
  <artifactId>devhubai</artifactId>
  <version>0.1.2</version>
</dependency>
```

Gradle: `implementation("vn.io.devhub:devhubai:0.1.2")`

> Ghi chú: `0.1.0` hiện có trên Central là bản cấu trúc cũ
> (`devhubai-core` + `devhubai-spring-boot-starter` riêng). Bản **1 dependency
> chuẩn** dưới đây phát hành từ `0.1.2` (xem `docs/MAVEN_PUBLISH.md` mục 5).

- **Thuần Java**: dùng SPI `QwenEngineProvider` / `QwenRustCore` / `QwenRuntime`
  — jar không kéo theo dependency runtime nào (Spring được đánh dấu `optional`,
  class auto-config chỉ được nạp khi Spring Boot có trên classpath).
- **Spring Boot 3**: auto-config + `QwenChatModel` + `HealthIndicator` + bean
  `ModelManager` nằm SẴN trong cùng jar — khai báo `application.yml` là dùng
  (cách FlowSQL nhúng `spring/FlowSqlAutoConfiguration` vào jar chính).
- **Native 5 platform** không cần chọn: `NativeLibLoader` tự nạp đúng bản cho
  OS/CPU (mục 8.1).

Các bước publish lên Maven Central: `docs/MAVEN_PUBLISH.md`
(profile `central` đã có sẵn trong pom cha — sources + javadoc + ký GPG).

### 8.1 Native trên GitHub Release + NativeLibLoader — "tải về dùng được"

Native Rust **không nằm trên Maven Central** (cdylib mistral.rs nặng ~90 MB/platform —
nhúng vào bundle sẽ đốt hạn mức Release Size tháng của Central Portal). Thay vào đó:
CI build 5 platform rồi **upload lên GitHub Release `v{version}`** của
`Devhub-Solutions/DevhubAI` kèm file `SHA256SUMS.txt`:

| Asset trên GitHub Release | Runner CI | Native |
|---|---|---|
| `devhubai-native-linux-x86_64.so` | ubuntu-22.04 (glibc 2.35) | libqwen_rs_core.so |
| `devhubai-native-linux-aarch64.so` | ubuntu-22.04-arm (glibc 2.35) | libqwen_rs_core.so |
| `devhubai-native-macos-x86_64.dylib` | macos-15 (cross-compile Intel) | libqwen_rs_core.dylib |
| `devhubai-native-macos-aarch64.dylib` | macos-15 (Apple Silicon) | libqwen_rs_core.dylib |
| `devhubai-native-windows-x86_64.dll` | windows-latest | qwen_rs_core.dll |
| `SHA256SUMS.txt` | ubuntu-latest | checksum chuẩn của cả 5 asset |

> Native Linux build trên runner **ubuntu-22.04 (glibc 2.35)** — chạy được từ
> Debian 12 / Ubuntu 22.04 trở lên. Native Linux 0.1.1 (build trên Ubuntu 26.04,
> glibc 2.43) không nạp được trên Ubuntu 24.04/Debian 13 — dùng ≥ 0.1.2.

`QwenRustCore.loadDefault()` (SPI, auto-config Spring, CLI) tự phân giải qua
`NativeLibLoader` theo thứ tự:

1. Đường dẫn tường minh: `-Dqwen.rust.library-path` / `QRS_LIB_PATH`;
2. **Bundled trong classpath**: resource `native/qwen-rs-core/{platform}/{lib}`
   — chỉ khi ai đó chủ ý đóng gói native offline vào jar;
3. **Cache lần tải trước**: `~/.cache/devhubai/native/{version}/{lib}`;
4. **Tự tải từ GitHub Release** lần đầu chạy (MẶC ĐỊNH — chỉ cần dep `devhubai`
   là đủ): detect OS/arch → tải asset đúng platform → **kiểm SHA-256** (checksum
   nhúng trong jar tại `META-INF/devhubai/native-checksums.properties`, fallback
   fetch `SHA256SUMS.txt` trên cùng release) → ghi cache rồi nạp. Đổi nguồn bằng
   `-Ddevhubai.natives.release-url=<template {version}>`, tắt kiểm checksum bằng
   `-Ddevhubai.natives.verify=false` (không khuyến nghị), tắt tải bằng
   `-Ddevhubai.natives.download=false`;
5. `System.loadLibrary("qwen_rs_core")` (fallback cũ).

Checksum sai / thiếu checksum chuẩn → **fail closed**: xóa file tải về, không nạp.
Máy không có mạng: tải asset đúng platform từ trang Releases về, chép vào
`~/.cache/devhubai/native/{version}/` với đúng tên lib
(`libqwen_rs_core.so` / `libqwen_rs_core.dylib` / `qwen_rs_core.dll`), hoặc đặt
`QRS_LIB_PATH` trỏ tới file đã tải. Chi tiết tải model vẫn như mục trên (model
không bao giờ nằm trong JAR).

```java
QwenRuntime qwen = QwenRuntime.builder()
        .rust(Path.of("libqwen_rs_core.so"), RustConfig.defaults())
        .defaultModel(ModelCatalog.QWEN3_1_7B_Q4_K_M)  // chỉ ghi nhớ — chưa tải/nạp
        .build();

String out = qwen.generate("Xin chào", GenParams.defaults()); // lazy: tải nếu thiếu → nạp qua gate
qwen.switchModel(ModelCatalog.QWEN3_0_6B_Q4_K_M);             // chuyển model (đóng cũ → nạp mới qua gate)
qwen.models().download(ModelCatalog.QWEN3_0_6B_Q4_K_M, true, DownloadProgress.toConsole()); // pre-download
qwen.models().verify(ModelCatalog.QWEN3_1_7B_Q4_K_M);         // size + SHA-256 với nguồn công bố
qwen.models().delete(ModelCatalog.QWEN3_0_6B_Q4_K_M);         // dọn dẹp — xoá model trên máy
qwen.models().deleteAll();
qwen.switchModel(Path.of("/mnt/nas/Qwen3-1.7B-Q4_K_M.gguf")); // dùng file cục bộ — không bao giờ tải
```

Đặc tính: resume `.part` khi mạng đứt, retry 3 lần xoay vòng mirror, xác minh
SHA-256 trước khi move atomically sang file cuối, lazy hết mức (catalog chỉ là
data). Thư mục cache: `-Dqwen.model.dir` → `QWEN_MODEL_DIR` → `~/.cache/devhubai/models`.

CLI mới (`ModelCli`, không cần lib native cho các lệnh quản lý):

```bash
java -cp ... vn.io.devhub.qwen.examples.ModelCli list      # catalog + trạng thái cache
java -cp ... vn.io.devhub.qwen.examples.ModelCli download --id qwen3-1.7b-q4km   # tải (progress + resume + checksum)
java -cp ... vn.io.devhub.qwen.examples.ModelCli verify --id qwen3-1.7b-q4km     # kiểm tra tính toàn vẹn
java -cp ... vn.io.devhub.qwen.examples.ModelCli run --id qwen3-1.7b-q4km --lib libqwen_rs_core.so --engine mistralrs --stream --prompt "..."
```

Spring: `qwen.rust.model-id=qwen3-1.7b-q4km` + `qwen.rust.model-dir` +
`qwen.rust.auto-download` (mặc định false — fail fast với hướng dẫn nếu cache thiếu);
bean `ModelManager` cấp sẵn để inject. Chi tiết đầy đủ: `docs/MODEL_MANAGER.md`.

## 9. Kỹ thuật tối ưu kế thừa openset-llm (cấu hình JSON)

| Kỹ thuật | Config key | Thực thi |
|---|---|---|
| Speculative decoding (draft model) | `speculative.{enabled,draft_path,top_k,max_seq}` | mistral.rs `TextSpeculativeBuilder` (safetensors); GGUF: SDK 0.8.1 chưa lộ → `ERR_CONFIG_INVALID` rõ ràng (đã xác minh 2026-12-09: 0.8.1 vẫn là bản mới nhất trên crates.io) |
| ISA-aware compute | `qrs_detect_isa()` bitmask | candle/gemm tự dispatch AVX-512/VNNI/BF16/AVX2/NEON |
| Prefill batch lớn | `prefill_batch` | ánh xạ `max_num_seqs` (continuous batching window) |
| Paged KV cache | `scheduler="paged"` | `with_paged_attn(PagedAttentionConfig)` |
| ISQ lượng tử hoá khi load | `isq.kind=q4k|q6k|q8_0` | `with_isq(IsqType)` (safetensors; GGUF đã quant sẵn) |
| Warmup cắt TTFT | `warmup_tokens` | run ẩn `max_len=warmup_tokens` ngay sau load |
| Stop sequences | `GenParams.stop` (JSON `"stop":["…"]`) | Rust: `StopTokens::Seqs` của SDK; reference engine: cắt đúng vị trí chuỗi dừng (chỉ áp phần sinh, không áp echo prompt) |

## 10. Benchmark (TTFT / tok/s)

```bash
bench/ffi_overhead.sh    # microbench FFI + smoke bench
./scripts/e2e_mistralrs.sh <model.gguf> <threads>   # bench thật → CSV
java ... vn.io.devhub.qwen.examples.QwenBench --model <model.gguf> --runs 2 \
  --csv bench/results/bench_<model>.csv              # tok/s theo TOKEN ENGINE + RSS/peak RAM
```

Kết quả sandbox (2 vCPU, AVX-512): FFI downcall **10.6 ns/call**, round-trip
generate (FFM+JSON+engine, 2 token, 0 delay) **48.5 µs** — "thuế" kiến trúc
không đáng kể so với thời gian inference. Kế hoạch benchmark đầy đủ
(matrix model × quant × ISA × spec on/off, ngưỡng chốt go/no-go):
`docs/BENCHMARK_PLAN.md`. Kết quả reference engine chỉ dùng kiểm chứng harness,
**không** dùng cho báo cáo hiệu năng.

Số liệu đã chạy thật trên chính sandbox này (2 vCPU, AVX-512+VNNI+BF16, 4 GB RAM):

| Model | File GGUF (GB) | TTFT trung bình | Tok/s end-to-end | Nguồn |
|---|---|---|---|---|
| Qwen3-0.6B-Q4_K_M | ~0,48 | ~5,4 s (đều 3 prompt) | ~2,4 | `bench/results/bench_mistralrs_qwen3_0.6b.csv` |
| Qwen3-1.7B-Q4_K_M | ~1,22 | ~16–17 s | ~1,1 | `bench/results/bench_mistralrs_qwen3_1.7b.csv` |

Chú ý: TTFT của 1.7B là thời gian prefill prompt tiếng Việt CPU-only trên 2 vCPU;
tok/s là số đo end-to-end gồm cả TTFT. Cột `decode_tok_per_s` trong CSV đã loại
trừ TTFT cho phân tích decode riêng. QwenBench (bản vá) lấy số token từ engine
(cột output_tokens) thay vì đếm từ, và ghi kèm RSS/peak RAM của tiến trình.

## 11. Giới hạn đã biết & roadmap

- Mistral.rs SDK 0.8.1 (bản mới nhất trên crates.io tính đến 2026-12-09) chưa
  expose speculative decoding cho GGUF: `TextSpeculativeBuilder::build_pipeline`
  cứng `NormalLoaderBuilder`, các helper (`build_pipeline_from_text_loader`,
  `resolve_device`, `scheduler_config_from_pipeline`) đều là `pub(crate)` nên
  không thể wire GGUF từ bên ngoài một cách ổn định. Dự án trả
  `ERR_CONFIG_INVALID` kèm hướng dẫn khi `speculative.enabled=true` với GGUF
  (trước đây bị bỏ qua âm thầm — đã sửa); theo dõi 0.8.2+.
- `qrs_generate` cho phép 1 run/engine (`ERR_BUSY`) — scale bằng nhiều engine
  handle; continuous batching bên trong mistral.rs vẫn chạy khi dùng scheduler paged.
  Từ vòng kiểm thử lần 3, nhiều engine handle trong MỘT JVM còn được gate bộ nhớ
  dồn về hàng đợi chung (max-runs/max-models) nên “scale bằng nhiều engine” không
  còn nguy cơ tràn RAM trên máy 4 GB — xem mục 7 và `docs/MEMORY_GATE.md`.
- Windows/macOS: build reference engine pass CI; engine mistralrs chủ đích Linux x86-64
  (theo kịch bản edge của báo cáo kiến trúc).
- `[profile.release]` đã cấu hình sẵn cho máy ít RAM (LTO off, codegen-units=16,
  opt-level=2 — chính thức hoá bản vá DEF-01); máy build ≥16 GB RAM có thể ghi đè
  bằng biến môi trường khi cần hiệu năng tối đa. Qwen3-1.7B-Q4_K_M đã chạy E2E
  trên chính sandbox 2 vCPU/4 GB RAM (xem bảng ở mục 9).

## 12. Giấy phép

Apache-2.0. mistral.rs/candle giữ nguyên giấy phép riêng của chúng.
