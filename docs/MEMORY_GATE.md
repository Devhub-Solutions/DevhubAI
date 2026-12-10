# Gate bộ nhớ — một cửa cho mọi call site gọi xuống Rust

> Bối cảnh: vòng kiểm thử lần 3 (2026-12-10). Rủi ro còn tồn tại sau vòng 2:
> "trên máy 4 GB, model 1.7B chiếm peak ~2,92 GB nên không thể chạy đồng thời
> hai tiến trình suy luận (kể cả hai model 0.6B song song cũng đã gây tràn ở
> đợt 1); không có swap trong sandbox — máy thực tế cần swap hoặc RAM ≥ 6 GB".
> Bài toán đặt ra: **call site gọi engine nằm rải rác khắp dự án, nhưng xử lý
> chỉ được diễn ra khi đủ bộ nhớ** — và lập trình viên chỉ muốn "gọi method,
> hệ thống tự lo phần còn lại".

## 1. Nguyên tắc thiết kế

- **Một cửa (single choke point):** luật bộ nhớ nằm ở MỘT chỗ — gate dùng chung
  JVM (`MemoryGate.shared()`), không rải `if (ram đủ)` thủ công ở từng call site.
- **API không đổi:** gate là *decorator* (`GatedEngine implements QwenEngineSpi`).
  Call site giữ nguyên chữ ký `loadModel/generate/generateStream/close`; chỉ đổi
  điểm tạo engine sang `QwenEngines.gated(...)` (hoặc để provider/starter tự bọc).
- **Fail sạch, không fail to:** thiếu RAM → xếp hàng chờ đến hạn, quá hạn →
  `QwenFfmException(ERR_MEM_GATE/-1001 | ERR_GATE_TIMEOUT/-1002)` với thông điệp
  ghi rõ số liệu cần/có và cách nới ngưỡng. Không bao giờ đụng native khi RAM
  không đủ (tránh OOM-kill tiến trình).
- **Fail-open khi không đo được:** `/proc/meminfo` và MXBean đều lỗi → gate cho
  đi qua (quy tắc "không đo được thì không khoá vô cớ"), vẫn giữ chặn song song.

## 2. Kiến trúc

```text
call site A (CLI)      call site B (Spring service)      call site C (job)
      │                          │                               │
      └─────────── QwenEngineSpi (API cũ, không đổi) ────────────┘
                                 │
                        GatedEngine (decorator)
                                 │
                     MemoryGate.shared()  ← slot model (max-models)
                                 │         ← permit run  (max-runs)
                                 │         ← check MemAvailable (MemoryProbe)
                                 │
                    QwenRustEngine (FFM) → libqwen_rs_core.so → mistral.rs
```

Thành phần (package `vn.io.devhub.qwen.gate`):

| Lớp | Vai trò |
|---|---|
| `MemoryProbe` | interface đọc RAM khả dụng — inject được cho test |
| `SystemMemory` | đọc `/proc/meminfo` (`MemAvailable`, cache 400 ms) → fallback `OperatingSystemMXBean` |
| `MemoryGateOptions` | ngưỡng cấu hình + preset `forQwen3_17B/forQwen3_06B/lenient` + đọc `-Dqwen.gate.*` |
| `MemoryGate` | slot/permit + vòng chờ + thống kê; `shared()` dùng chung JVM |
| `GatePermit` | phép AutoCloseable, idempotent |
| `GateStats` | snapshot đếm granted/denied/wait — đưa vào log/health |
| `GatedEngine` | decorator `QwenEngineSpi` — điểm áp dụng gate |
| `QwenEngines` | nhà máy `gated(...)` cho call site thủ công |

## 3. Luật áp dụng

| Lời gọi | Điều kiện qua gate | Khi thiếu |
|---|---|---|
| `loadModel(path)` | slot model rảnh (`max-models`) **và** `MemAvailable ≥ size(file) + reserve` | chờ → `ERR_MEM_GATE`/`ERR_GATE_TIMEOUT`; slot giữ đến `close()`; load lỗi → trả slot ngay |
| nạp đè model (đã giữ slot) | chỉ kiểm RAM cho model mới (to hơn thì phải đủ) | `ERR_MEM_GATE` ngay |
| `generate` / `generateStream` | permit run rảnh (`max-runs`) **và** `MemAvailable ≥ min-free-run-mb` | xếp hàng → quá hạn `ERR_MEM_GATE`/`ERR_GATE_TIMEOUT` |
| `stats`/`cancel`/`isLoaded`/`version`… | đi thẳng (không tốn chi phí gate) | — |

Reserve tự suy theo kích thước file (hai mốc đo thật trên sandbox 4 GB):

| Model | File GGUF | Peak RSS đo được | Dư địa (reserve auto) |
|---|---|---|---|
| Qwen3-1.7B-Q4_K_M | 1,28 GB | 2,92 GB | **1,6 GB** (≥ 900 MB file) |
| Qwen3-0.6B-Q4_K_M | ~0,48 GB | ~1,67 GB | **1,2 GB** (≥ 300 MB file) |
| stub/model nhỏ | — | — | 512 MB |

## 4. Cấu hình

System properties (`-Dqwen.gate.*`, đọc khi gate dùng chung khởi tạo lần đầu):

| Key | Mặc định | Ý nghĩa |
|---|---|---|
| `qwen.gate.enabled` | `true` | `false` → chế độ lenient (không chặn gì) |
| `qwen.gate.max-runs` | `1` | số run sinh văn bản đồng thời toàn JVM |
| `qwen.gate.max-models` | `1` | số model nạp đồng thời toàn JVM |
| `qwen.gate.reserve-mb` | `-1` (auto) | dư địa bắt buộc ngoài weights |
| `qwen.gate.min-free-run-mb` | `192` | RAM khả dụng tối thiểu để bắt đầu run |
| `qwen.gate.wait-timeout-ms` | `10000` | hạn chờ hàng đợi trước khi từ chối |
| `qwen.gate.model-size-mb` | `0` | kích thước model biết trước (0 = đo từ file) |

Spring: `qwen.rust.gate.*` (xem `QwenRustProperties.Gate`) — auto-config gọi
`MemoryGate.configureShared(...)` TRƯỚC khi nạp model; first-write-wins.

Máy RAM ≥ 6 GB muốn chạy rộng tay: `max-runs=2`, `max-models=2` hoặc tắt gate.

## 5. Thông điệp lỗi (mẫu thật trên sandbox)

```text
ERR_MEM_GATE (-1001): Không nạp model: cần ≥ 4.9 GB RAM khả dụng, hiện có 3.4 GB.
Máy edge 4 GB chỉ đủ 1 model 1.7B (peak ~2,92 GB) — hãy đóng model/engine khác trước.
Có thể nới ngưỡng bằng -Dqwen.gate.reserve-mb=<MB>.
```

Nghiệp vụ phân loại bằng `QwenFfmException`: `isMemoryDenied()`,
`isGateTimeout()`, `isGateError()` (dải -1001+ là mã phía Java, không thuộc ABI
Rust — đã ghi trong `ErrorCodes`).

## 6. Quan sát (observability)

- `GateStats.summary()` — một dòng log: load/run granted & denied, tổng thời
  gian chờ, RAM khả dụng hiện tại, max-runs/max-models.
- `QwenCli` in `gate:` options và `gateStats:` sau mỗi run.
- Actuator `GET /actuator/health/qwenEngine` kèm detail `gate`, `gateLoadsGranted`,
  `gateRunsDenied`, `availableBytes`… khi engine là `GatedEngine`.

## 7. Test & bằng chứng

- Pure JVM (engine giả + probe giả, không cần native):
  `java/devhubai/src/test/java/vn/io/devhub/qwen/gate/` — 17 test:
  thiếu RAM từ chối sạch (không đụng native), slot giữ đến `close()`, load lỗi
  trả slot ngay, run tuần tự theo `max-runs`, hàng đợi chờ RAM nhả, nạp đè kiểm
  RAM, lenient, passthrough, phân loại mã lỗi, mốc reserve auto, validate builder.
- Kết quả chạy thật (sandbox 4 GB, JDK 25, Maven 3.9.9):
  `cargo test` 47 pass; `mvn test` core 52 + starter 3 pass (tổng 102, 0 fail).
- E2E qua `QwenCli`: model thật Qwen3-1.7B-Q4_K_M.gguf (1.282.439.584 byte,
  sha256 72c5c3cb…) — gate auto reserve 1,6 GB → cần 2,88 GB ≤ RAM khả dụng
  3,46 GB → **cho qua** (load ok=1, run ok=1); ép `reserve-mb=3600` (cần 4,7 GB)
  → **từ chối sạch** trước khi chạm native.

## 8. Giới hạn trung thực

- Gate là **per-JVM**: hai tiến trình JVM riêng biệt vẫn có thể cùng nạp model
  (cài đặt sản xuất nên chạy MỘT service process duy nhất; nếu cần chặn chéo
  tiến trình thì phải dùng cgroups/swap/file-lock ở tầng hệ điều hành — ngoài
  phạm vi gate, đã ghi ở mục rủi ro của báo cáo vòng 2).
- Gate không tạo thêm RAM: máy 4 GB vẫn chỉ đủ 1 model 1.7B; giá trị của gate
  là biến "hai run song song gây OOM-kill" thành "lỗi sạch có hàng đợi".
- `MemAvailable` gồm cache có thể thu hồi — trên máy không swap vẫn sát thực tế
  nhất có thể; reserve auto được hiệu chỉnh theo số đo peak RSS thật, không
  phóng đại.
- Chi phí gate: một phép đọc bộ nhớ đã cache (400 ms TTL) + semaphore — nanoseconds
  so với inference hàng giây; không ảnh hưởng kết quả microbench FFI
  (`QwenFfiOverhead` đo engine thô, không qua gate, chủ đích).
