# Đặc tả ABI `qrs_*` (ABI version = 1)

> Hợp đồng ổn định giữa Java FFM và Rust core. Nguyên tắc: **thêm** hàm/field
> JSON mới không phá ABI; **đổi** chữ ký hàm hiện có phải tăng `qrs_abi_version`.

## 1. Quy ước bộ nhớ (ownership matrix)

| Dữ liệu | Ai cấp phát | Ai giải phóng | Thời hạn |
|---|---|---|---|
| `cfg_json`, `params_json`, `path` (chuỗi C vào) | Java (`Arena`) | Java (Arena close) | suốt lời gọi |
| `prompt (ptr, len)` | Java (`Arena`) | Java | suốt lời gọi |
| `out_buf`/`out_cap`/`out_len` (buffer-fill ra) | Java (`Arena`) | Java | suốt lời gọi |
| Token trong callback | Rust (đọc tạm) | — | **chỉ trong callback** — Java phải copy |
| `qrs_version()` | Rust (static CString) | không ai | suốt tiến trình |
| Lỗi TLS (`qrs_last_error`) | Rust (thread_local) | — | tới lần gọi đặt lỗi tiếp theo trên thread đó |
| Engine handle `i64` | Rust Registry | `qrs_engine_free` | từ new tới free |

Rust **không bao giờ** trả con trỏ heap cần free tay → không có đường rò rỉ
qua FFI. Buffer-fill hai lượt: nếu `ERR_BUFFER_TOO_SMALL`, `*out_len` = số byte
cần thiết; Java cấp lại và gọi lại trong cùng Arena.

## 2. Kiểu dữ liệu qua FFM

| Rust | Java (JEP 454) | Ghi chú |
|---|---|---|
| `i32` | `ValueLayout.JAVA_INT` | mã lỗi, callback kind |
| `i64` | `ValueLayout.JAVA_LONG` | handle, `usize` trên Linux x86-64 |
| `u32` | `JAVA_INT` (đọc bit) | bitmask ISA |
| `*const c_char` | `ADDRESS` + `allocateFrom(String)` | NUL-terminated UTF-8 |
| `*const u8 + len` | `ADDRESS` + `JAVA_LONG` | prompt bytes |
| callback fn ptr | `ADDRESS` + `upcallStub` | `QrsTokenCb` |

## 3. Danh sách hàm

### Thông tin môi trường
```c
uint32_t qrs_abi_version(void);              // luôn = 1 cho ABI này
const char* qrs_version(void);               // "qwen-rust-core 0.1.0 (engine=reference+mistralrs) abi=1" — tĩnh
uint32_t qrs_detect_isa(void);               // bitmask ISA (xem isa.rs)
uint32_t qrs_active_engines(void);           // số engine đang sống (test leak)
int32_t  qrs_noop(int32_t);                  // đo FFI overhead
```

### Vòng đời engine
```c
int64_t qrs_engine_new(const char* cfg_json);      // >0 handle; <0 mã lỗi
int32_t qrs_engine_free(int64_t handle);           // idempotent; sai handle → ERR_STALE_HANDLE
int32_t qrs_engine_cancel(int64_t handle);         // đặt cờ huỷ run đang chạy
```

Config JSON (tất cả field có default; field lạ được bỏ qua — forward compatible):
```json
{
  "engine": "auto|reference|mistralrs",
  "n_threads": 0,                // 0 = auto
  "context_len": 4096,
  "prefill_batch": 512,          // openset-llm: batch lớn giảm TTFT
  "scheduler": "paged|vanilla",
  "warmup_tokens": 4,
  "speculative": {"enabled": false, "draft_path": "", "top_k": 4, "max_seq": 8},
  "isq": {"kind": "|q4k|q6k|q8_0"},
  "isa_override": 0,
  "tokenizer_dir": "",
  "enable_thinking": false,
  "sim": {"ttft_ms": 20, "token_delay_ms": 2, "tokens_per_run": 24}  // reference only
}
```

### Model + inference
```c
int32_t qrs_load_model(int64_t handle, const char* path, const char* load_cfg /*NULL*/);
int32_t qrs_generate(int64_t handle, const uint8_t* prompt, size_t prompt_len,
                     const char* params_json, uint8_t* out_buf, size_t out_cap, size_t* out_len);
int32_t qrs_generate_stream(int64_t handle, const uint8_t* prompt, size_t prompt_len,
                            const char* params_json, QrsTokenCb cb, void* user_data);
int32_t qrs_stats_json(int64_t handle, uint8_t* buf, size_t cap, size_t* out_len);
```

`qrs_generate` trả JSON: `{"text","prompt_tokens","output_tokens","ttft_us","total_us","cancelled"}`.
`params_json`: `{"max_tokens","temperature","top_p","top_k","seed","echo_prompt","stop":[...]}`.

### Callback stream
```c
typedef int32_t (*QrsTokenCb)(void* user_data, const uint8_t* payload, size_t len, uint32_t kind);
// kind: 0 = TOKEN (delta text), 1 = STATS (JSON tổng kết), 2 = DONE (payload NULL)
// trả 1 = tiếp tục; 0 = huỷ hợp tác (qrs_generate_stream trả ERR_CANCELLED)
```
Thứ tự sự kiện: `TOKEN…, STATS, DONE` (khi thành công); khi huỷ: `TOKEN…, DONE` + mã lỗi.

### Lỗi TLS
```c
int32_t qrs_last_error(uint8_t* buf, size_t cap);   // trả len copy; ERR_BUFFER_TOO_SMALL nếu thiếu
int32_t qrs_last_error_code(void);                  // mã lỗi cuối của thread hiện tại
```

## 4. Bảng mã lỗi

| Mã | Tên | Ý nghĩa |
|---|---|---|
| 0 | OK | thành công |
| -1 | ERR_NULL_ARG | con trỏ NULL |
| -2 | ERR_BAD_UTF8 | chuỗi/prompt không UTF-8 |
| -3 | ERR_BAD_JSON | config/params JSON sai |
| -4 | ERR_CONFIG_INVALID | giá trị ngoài ràng buộc |
| -5 | ERR_STALE_HANDLE | handle đã free/garbage — an toàn, không crash |
| -6 | ERR_MODEL_NOT_LOADED | chưa load model |
| -7 | ERR_MODEL_LOAD_FAILED | file sai header GGUF / không mở được / engine load lỗi |
| -8 | ERR_GENERATION_FAILED | engine inference lỗi |
| -9 | ERR_BUFFER_TOO_SMALL | out_buf thiếu — *out_len chứa size cần |
| -10 | ERR_BUSY | engine đang chạy run khác |
| -11 | ERR_CANCELLED | run bị huỷ (callback 0 hoặc qrs_engine_cancel) |
| -12 | ERR_ENGINE_INTERNAL | panic được chặn / lỗi nội bộ |

Dải dưới đây KHÔNG thuộc ABI (không bao giờ trả từ Rust) — do gate bộ nhớ phía
Java (`vn.io.devhub.qwen.gate`) sinh ra, giữ cùng quy ước exception cho nghiệp vụ:

| Mã | Tên | Ý nghĩa |
|---|---|---|
| -1001 | ERR_MEM_GATE | gate: RAM khả dụng không đủ để nạp model / chạy run |
| -1002 | ERR_GATE_TIMEOUT | gate: quá hạn chờ slot model / lượt run |
