//! # qwen-rust-core
//!
//! Lõi Rust với **C ABI ổn định** (`qrs_*`) đóng vai trò SPI cho Java FFM
//! (JEP 454, JDK 25 LTS). Engine mặc định là [mistral.rs](https://github.com/EricLBuehler/mistral.rs);
//! kèm engine tham chiếu (deterministic) cho CI/test nhanh.
//!
//! ## Nguyên tắc an toàn bộ nhớ xuyên FFI
//!
//! 1. **Không bao giờ trả raw pointer của Rust cho Java** — engine được quản lý bằng
//!    `Registry` (handle `i64` tuần tự). Handle cũ sau khi `free` chỉ trả về
//!    `ERR_STALE_HANDLE`, Java không thể gây use-after-free dù truyền garbage.
//! 2. **Tất cả bộ nhớ Buffer-fill nằm phía Java**: cấu hình/đầu ra là JSON ghi vào
//!    buffer Java cấp phát trong `Arena`. Rust không cấp phát chuỗi nào phải free tay.
//! 3. **Lỗi đi qua TLS** (`qrs_last_error`), không phải chuỗi động.
//! 4. **Panic không được phép unwind qua FFI**: mọi entry point bọc
//!    `catch_unwind` (tránh UB), ánh xạ sang `ERR_ENGINE_INTERNAL`.
//! 5. **Unsafe tối thiểu + có comment SAFETY** tại từng điểm.
//!
//! ## Kỹ thuật tối ưu kế thừa từ openset-llm (đã port sang Rust core)
//!
//! - Speculative decoding (draft model) — bật qua `speculative` trong config JSON.
//! - ISA detection (AVX-512/VNNI/BF16/AVX2/NEON) — `qrs_detect_isa()`.
//! - Prefill theo batch lớn (giảm TTFT cho prompt dài) — `prefill_batch`.
//! - Paged KV cache + continuous batching — `scheduler`.
//! - ISQ (in-situ quantization) khi load — `isq.kind`.
//! - Warmup sau load để cắt giảm token đầu tiên — `warmup_tokens`.

pub mod abi;
pub mod config;
pub mod engine;
pub mod engines;
pub mod error;
pub mod gguf;
pub mod isa;

pub use engine::{Engine, EngineSlot, GenOutput, Registry, StreamEvent};
