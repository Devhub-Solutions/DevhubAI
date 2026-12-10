# Ma trận an toàn bộ nhớ: FFM → C++ trực tiếp vs FFM → Rust core

> Mục tiêu của yêu cầu "Java FFM qua Rust cho bộ nhớ an toàn hơn C++" được hiện
> thực hoá bằng các biện pháp cụ thể dưới đây — mỗi mối nguy đều có biện pháp
> mapping tới mã nguồn thật và test chứng minh.

## 1. Ma trận mối nguy

| # | Mối nguy khi FFM gọi C++ trực tiếp | Biện pháp trong qwen-rust-core | Nơi kiểm chứng |
|---|---|---|---|
| 1 | Java giữ con trỏ engine đã free → use-after-free, segfault | Registry handle `i64` tuần tự; handle cũ/garbage chỉ trả `ERR_STALE_HANDLE`, **không bao giờ deref** | `stale_handle_returns_clean_error_not_crash` (Rust), `staleHandleGivesCleanErrorNotCrash` (Java) |
| 2 | C API cấp chuỗi động → Java phải free tay → double-free / leak | Buffer-fill: mọi output ghi vào buffer Java cấp trong `Arena`; Rust không trả con trỏ heap nào | pattern `(buf, cap, out_len)` trong `abi.rs` |
| 3 | Panic Rust unwind qua FFI = UB | Mọi entry point bọc `catch_unwind`, payload panic vào `ERR_ENGINE_INTERNAL` | `ffi_guard` (abi.rs:58) |
| 4 | Callback C giữ con trỏ token sau khi Rust thu hồi | Hợp đồng "payload chỉ hợp lệ trong callback"; Java copy ngay trong upcall (`reinterpret` + `toArray`) | `upcallDispatch` (QwenRustCore) |
| 5 | Errno/global state lỗi bị ghi đè giữa thread | Lỗi nằm trong TLS per-thread; đọc lại với buffer lớn hơn không mất dữ liệu | `last_error_survives_small_buffer_retry` |
| 6 | JNI-style manual ref-counting sai | Không dùng JNI; FFM quản lý; thư viện sống bằng `Arena.global()` | `QwenRustCore.load` |
| 7 | Engine dùng song song → data race | `BusyGuard` (CAS AtomicBool, Drop tự reset cả khi panic) trả `ERR_BUSY` | `busy_guard_blocks_second_run_and_self_heals_on_panic` |
| 8 | Forgetting free khi exception → leak handle | Java `try-with-resources` + `Cleaner` backstop (`State.run()` CAS) | `engineCloseIsIdempotentViaCleaner` |
| 9 | Engine C++ bản thân có UB (mmap/cache/thread) | Engine thực chiến là **mistral.rs/candle — Rust an toàn bộ nhớ**; vùng `unsafe` của dự án bị giới hạn ở 4 helper có comment SAFETY | `abi.rs` (cstr_to_string, read_bytes, write_out, emit_done) |
| 10 | ABI lệch phiên bản (symbol sai chữ ký) | `qrs_abi_version` kiểm tra fail-fast lúc load; symbol thiếu → `UnsatisfiedLinkError` rõ nghĩa | `QwenRustCore.load` |

## 2. Điểm `unsafe` của dự án (toàn bộ, có audit)

| Vị trí | Lý do | Cam kết |
|---|---|---|
| `cstr_to_string` | đọc chuỗi C từ caller | caller cam kết NUL-terminated UTF-8, sống suốt lời gọi |
| `read_bytes` | slice từ ptr+len | caller cam kết vùng nhớ đọc được suốt lời gọi |
| `write_out` | ghi buffer caller | đã kiểm chứng `needed <= cap` trước khi copy |
| `emit_done` / callback invoke | gọi fn pointer Java | cb khác NULL (đã check), đọc-only payload |

Không có `unsafe` nào ở engine/registry/error — toàn bộ safe Rust.

## 3. So sánh với thiết kế cũ trong báo cáo kiến trúc (Phương án D)

| Khía cạnh | D cũ: FFM → llama.cpp (C++) | D mới: FFM → Rust core → mistral.rs |
|---|---|---|
| Bộ nhớ native bên dưới FFI | C++ (mmap, malloc, cache thủ công) | Rust (ownership + borrow check) |
| Rủi ro handle stale | deref pointer rác → crash | registry nonce → lỗi sạch |
| Chuỗi trả về | C-string phải free (rò rỉ cao điểm) | buffer-fill Java-owned |
| Panic/quỹ lỗi | UB khi crash | chặn tại biên FFI |
| Speculative decoding | tự ghép draft trong llama.cpp | mistral.rs native (safetensors), GGUF roadmap |
| Paged KV/continuous batching | cấu hình llama.cpp thủ công | native mistral.rs |
| CI đa OS | build llama.cpp 3 OS | cargo build 3 OS + 1 job feature mistralrs |

## 4. Giới hạn trung thực

- Rust core **không** làm GC nhanh hơn; lợi ích là loại bỏ lớp lỗi bộ nhớ (7/9
  nhóm CVE thường gặp ở C/C++: UAF, double-free, buffer overflow).
- Pointer Java → Rust (config/prompt) vẫn là bộ nhớ của caller: caller vi phạm
  Arena contract (đóng Arena giữa call) sẽ nhận hành vi không xác định — đây là
  quy tắc sử dụng, không phải lỗi của core; FFM scoped value + Arena giúp dễ tuân thủ.
- Vòng đời stream: bỏ `Arena` stub trước khi downcall kết thúc là lỗi lập trình
  Java (stub nằm trong `Arena.ofShared` đóng sau downcall — đã xử lý trong code).
