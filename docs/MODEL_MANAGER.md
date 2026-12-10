# Quản lý vòng đời model (ModelManager + QwenRuntime)

> Đợt 3 — cơ chế "model ngoài package" cho SDK Maven: **import thư viện không
> bao giờ tải model**, tải đúng một lần khi cần, nạp từ đường dẫn cục bộ từ
> lần thứ hai, kèm bộ dọn dẹp/xác minh/chuyển model — tất cả đi qua gate bộ
> nhớ đã dựng ở đợt 2.

## 1. Bài toán

Khi đóng gói SDK lên Maven cho dự án dùng ở nhiều nơi:

| Vấn đề | Hậu quả nếu không xử lý |
| --- | --- |
| Model nặng (GGUF 0.48–1.28 GB) nằm trong package | JAR hàng trăm MB, repo Maven đầy, mọi module kéo theo |
| Thư viện tự tải phụ thuộc lúc import | `mvn test`/khởi động chậm, treo khi không có mạng, tải lặp lại |
| Nhiều call site gọi engine rải rác trong dự án | Không kiểm soát model nào đang nạp → tràn RAM trên máy 4 GB |
| Tải dở giữa chừng | File hỏng vẫn được nạp, kết quả sai khó truy vết |

Chiến lược áp dụng (giống SpaCy / Hugging Face `local_files_only=True` /
Docling `DOCLING_SERVE_ARTIFACTS_PATH`): **tách model khỏi package —
pre-download + load từ đường dẫn cục bộ + lazy loading**.

## 2. Kiến trúc

```
vn.io.devhub.qwen.model
├── ModelSpec        Khai báo 1 model: id, fileName, URL, sizeBytes, SHA-256 (bất biến, không I/O)
├── ModelCatalog     Danh mục built-in (qwen3-0.6b-q4km, qwen3-1.7b-q4km) + register() model riêng
├── ModelRepository  Bố cục đĩa cache: <modelDir>/<id>/<file>.gguf (+ .part), trạng thái đĩa
├── ModelDownloader  HTTP tải (JDK HttpClient): resume Range, retry, xác minh SHA-256, move atomically
├── ModelManager     Facade vòng đời: ensureDownloaded / download / reDownload / delete / deleteAll / verify
├── DownloadProgress Callback tiến trình (phase + % + retry) cho UI/log
├── ModelStatus      NOT_DOWNLOADED / PARTIAL / READY (đọc từ đĩa — không có trạng thái RAM)
└── QwenRuntime      "Một cửa": model manager + gated engine (switch/generate/lazy-load)
```

Điểm then chốt:

- **Catalog chỉ là data** — khởi tạo không có mạng, không I/O. Weights chỉ
  xuống đĩa khi gọi tường minh `ensureDownloaded`/`download`/`switchModel`.
- **ModelDownloader dùng `java.net.http.HttpClient` của JDK** — SDK không kéo
  thêm dependency runtime nào khi publish lên Maven.
- **`QwenRuntime` bọc engine bằng `GatedEngine`** (đợt 2): mọi call site —
  dù ở service, controller, CLI, batch — đều chịu luật "chỉ xử lý khi đủ RAM,
  tối đa 1 model + 1 run trên máy edge" tập trung ở một điểm.

## 3. Bố cục cache trên đĩa

```
<modelDir>/                              ← cấu hình được, không bó cứng
  qwen3-1.7b-q4km/
    Qwen3-1.7B-Q4_K_M.gguf               ← file cuối (READY, move atomically)
    Qwen3-1.7B-Q4_K_M.gguf.part          ← file tạm khi đang tải (resume)
  qwen3-0.6b-q4km/
    Qwen3-0.6B-Q4_K_M.gguf
```

Thứ tự ưu tiên chọn `<modelDir>` (dùng cho CLI, runtime, Spring):

1. `-Dqwen.model.dir=/...`
2. env `QWEN_MODEL_DIR=/...`
3. `$XDG_CACHE_HOME/devhubai/models`
4. `~/.cache/devhubai/models`

Docker/systemd nên đặt `QWEN_MODEL_DIR` trỏ vào volume bền vững.

## 4. API — ví dụ đủ đường

### 4.1 Tải nếu cần, dùng ở nhiều nơi (kịch bản chính)

```java
// Tạo runtime: KHÔNG I/O model, KHÔNG mạng (chỉ nạp lib native vài MB)
QwenRuntime qwen = QwenRuntime.builder()
        .rust(Path.of("libqwen_rs_core.so"), RustConfig.defaults())
        .defaultModel(ModelCatalog.QWEN3_1_7B_Q4_K_M)   // chỉ GHI NHỚ, chưa tải/nạp
        .build();

// Call site A (service): generate đầu tiên → lazy tải (nếu thiếu) + lazy nạp
String out = qwen.generate("Xin chào", GenParams.defaults());

// Call site B (batch job): tái dùng engine/model đã nạp — không tải lại
String more = qwen.generate("Câu hỏi thứ hai", GenParams.defaults());
```

### 4.2 Chuyển model (an toàn máy 4 GB)

```java
qwen.switchModel(ModelCatalog.QWEN3_0_6B_Q4_K_M);
// Nội bộ: ensureDownloaded (READY → skip; thiếu → tải qua HTTP)
//         → close() model cũ (trả slot gate + giải phóng RAM native)
//         → loadModel model mới qua gate (thiếu RAM → chờ/timeout → ERR_MEM_GATE)
```

Không bao giờ có khoảnh khắc 2 model cùng nạp — đúng giới hạn đã đo
(1.7B peak ~2,92 GB trên máy 4 GB).

### 4.3 Pre-download chủ động / tải lại / dọn dẹp / xác minh

```java
ModelManager models = qwen.models();      // hoặc ModelManager.withDefaults()

models.download(ModelCatalog.QWEN3_0_6B_Q4_K_M, true, DownloadProgress.toConsole()); // pre-download
models.verify(ModelCatalog.QWEN3_1_7B_Q4_K_M);   // size + SHA-256 với nguồn công bố
models.reDownload(ModelCatalog.QWEN3_1_7B_Q4_K_M, DownloadProgress.none()); // tải lại từ đầu
models.delete(ModelCatalog.QWEN3_0_6B_Q4_K_M);   // xoá model khỏi máy (giải phóng đĩa)
models.deleteAll();                              // xoá sạch cache
```

### 4.4 Dùng file cục bộ sẵn có — không bao giờ chạm mạng

```java
// Máy không có mạng, model nằm sẵn ở NAS/USB:
qwen.switchModel(Path.of("/mnt/nas/models/Qwen3-1.7B-Q4_K_M.gguf"));

// Hoặc đặt làm mặc định khi build runtime:
QwenRuntime.builder().defaultLocal(Path.of("/models/qwen3-0.6b.gguf"))...
```

## 5. CLI (`ModelCli`)

```bash
# Không cần lib native:
java -cp ... ModelCli list                             # catalog + trạng thái cache
java -cp ... ModelCli download --id qwen3-1.7b-q4km    # tải (progress, resume, checksum)
java -cp ... ModelCli verify   --id qwen3-1.7b-q4km    # kiểm tra size + SHA-256
java -cp ... ModelCli delete   --id qwen3-0.6b-q4km    # dọn dẹp
java -cp ... ModelCli delete-all

# Cần lib native (qua gate bộ nhớ):
java --enable-native-access=ALL-UNNAMED -cp ... ModelCli run \
  --id qwen3-1.7b-q4km --lib libqwen_rs_core.so --engine mistralrs \
  --stream --max-tokens 64 --prompt "..."
java -cp ... ModelCli use-local --path /models/Qwen3-1.7B-Q4_K_M.gguf --lib ... --prompt "..."
```

## 6. Spring Boot

```yaml
qwen:
  rust:
    library-path: /opt/qwen/libqwen_rs_core.so
    model-id: qwen3-1.7b-q4km        # model qua catalog — nạp từ cache nếu đã có
    model-dir: /var/cache/devhubai/models
    auto-download: false             # true → tự tải lúc khởi động nếu cache thiếu
    gate:
      max-runs: 1                    # luật bộ nhớ áp dụng tập trung (đợt 2)
      max-models: 1
```

- Bean `ModelManager` được cấp sẵn để inject (REST controller cho phép
  "tải/chuyển/dọn model" qua HTTP) — tạo bean không có I/O.
- `model-id` thiếu trong cache và `auto-download=false` → **fail fast** với
  hướng dẫn 3 lựa chọn rõ ràng (tải trước bằng ModelCli / bật auto-download /
  dùng `model-path` trỏ file riêng).
- `model-path` vẫn hoạt động như cũ (file cục bộ tuỳ ý, ưu tiên khi cả hai đặt).

## 7. Tính toàn vẹn & chống tải lại

| Cơ chế | Chi tiết |
| --- | --- |
| Size công bố | File tải về phải khớp `sizeBytes` của catalog, lệch 1 byte là `ERR_MODEL_VERIFY` |
| SHA-256 | Catalog 1.7B ghim hash của bản đã chạy E2E; sau khi tải xong xác minh stream trước khi move |
| Move atomically | Chỉ ghi vào `.part`; `READY` chỉ xuất hiện khi file hoàn chỉnh — quan sát từ tiến trình khác luôn sạch |
| Resume | `.part` giữ nguyên khi mạng đứt; lần sau gửi `Range: bytes=<n>-`, server 206 → nối tiếp |
| Retry | 3 lần thử (backoff 1s/2s/4s), xoay vòng qua `mirrors` nếu cấu hình |
| Skip | `ensureDownloaded` với file READY: 0 byte qua mạng, 0 I/O ngoài kiểm tra size |
| Lazy | Constructor runtime/manager/catalog: không tải, không nạp, không mạng |

## 8. Mã lỗi mới (dải Java-side)

| Mã | Tên | Ý nghĩa |
| --- | --- | --- |
| -1003 | `ERR_MODEL_DOWNLOAD` | Tải thất bại sau các lần thử lại (mạng/HTTP/đĩa) |
| -1004 | `ERR_MODEL_VERIFY` | Size/SHA-256 lệch nguồn công bố — file đã dọn, không nạp |
| -1005 | `ERR_MODEL_NOT_FOUND` | id lạ trong catalog / file cục bộ không tồn tại |

## 9. Kết quả kiểm thử đợt 3

- `mvn test` (devhubai-core): **60/60 pass** — gồm 22 test mới của package
  `model` (HTTP server cục bộ: lazy-skip, resume, checksum lệch, retry,
  size lệch, delete/reDownload/verify, runtime switch/lazy/fail-safe).
- E2E thật (sau khi build `--features mistralrs`): `ModelCli list` nhận
  READY từ file đã tải sẵn; `verify` khớp SHA-256 catalog;
  `run --id qwen3-1.7b-q4km` qua `QwenRuntime` + gate.

## 10. Rủi ro còn lại

- Hash catalog 0.6B chưa ghim (chưa có file cục bộ để tính) — sau khi tải
  bản chính thức lần đầu nên chạy `verify` rồi ghim `sha256Hex` vào catalog.
- Tải 1.28 GB lần đầu trên băng thông yếu vẫn mất thời gian — resume + mirror
  giúp giảm thiểu; có thể pre-download khi còn mạng rồi copy qua
  `switchModel(Path)`.
- Xoá model trên đĩa khi engine đang nạp: model vẫn sống trong RAM native tới
  khi engine đóng — API chỉ xoá ĐĨA, không phải unload (dùng `switchModel`
  hoặc `close()` để giải phóng RAM).
