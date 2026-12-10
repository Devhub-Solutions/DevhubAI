//! Lớp C ABI `qrs_*` — hợp đồng ổn định cho Java FFM (JEP 454).
//!
//! Quy ước (định nghĩa đầy đủ trong `docs/ABI-SPI.md`):
//! - Chuỗi cấu hình/tham số: `*const c_char` NUL-terminated UTF-8, caller sở hữu.
//! - Prompt: cặp `(ptr, len)` byte UTF-8, caller sở hữu.
//! - Kết quả JSON: ghi vào bộ ba `(buf, cap, out_len)` của caller; nếu thiếu chỗ
//!   trả `ERR_BUFFER_TOO_SMALL` và `*out_len = số byte cần thiết`.
//! - Callback stream: `QrsTokenCb(user_data, token_ptr, len, kind) -> i32`;
//!   trả 1 tiếp tục, 0 dừng; payload chỉ hợp lệ trong lúc callback chạy.
//! - Handle engine: `i64` tuần tự từ `Registry`; giá trị <= 0 từ
//!   `qrs_engine_new` là mã lỗi.
//!
//! Mọi entry point: set_ok() đầu tiên → `ffi_guard` (chặn panic) → map lỗi vào TLS.

// C ABI v1: MỌI entry point nhận raw pointer từ Java FFM (handle, buf, cb, ptr/len).
// Rust không thể chứng minh an toàn cho pointer do caller khác ngôn ngữ cấp — hợp đồng
// sở hữu/độ dài được ghi chép trong docs/ABI-SPI.md và tự thi hành bằng ffi_guard +
// kiểm null/UTF-8/edge. Allow có chủ đích cho lint signature (không phải loạn deref).
#![allow(clippy::not_unsafe_ptr_arg_deref)]

use std::ffi::{c_char, c_void, CStr, CString};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::slice;
use std::sync::Arc;

use serde_json::json;

use crate::config::{EngineConfig, GenParams};
use crate::engine::{BusyGuard, Engine, Registry, StreamEvent};
use crate::engines::reference::ReferenceEngine;
use crate::error::{self, codes, CoreResult};
use crate::isa;

#[cfg(feature = "mistralrs")]
use crate::engines::mistralrs::MistralRsEngine;

/// Phiên bản hợp đồng ABI. Tăng chỉ khi đổi chữ ký/ý nghĩa hàm hiện có.
pub const ABI_VERSION: u32 = 1;

/// Loại callback stream mà Java FFM cấp qua `upcallStub`.
pub type QrsTokenCb = unsafe extern "C" fn(
    user_data: *mut c_void,
    token_ptr: *const u8,
    token_len: usize,
    kind: u32,
) -> i32;

pub const EVENT_TOKEN: u32 = 0;
pub const EVENT_STATS: u32 = 1;
pub const EVENT_DONE: u32 = 2;

// ---------------------------------------------------------------------------
// Tiện ích nội bộ (mọi unsafe đều có comment SAFETY)
// ---------------------------------------------------------------------------

fn map_core<T>(res: CoreResult<T>) -> Result<T, i32> {
    res.map_err(|e| {
        error::set_error(e.code, e.message);
        e.code
    })
}

/// Chặn panic để không bao giờ unwind qua biên FFI (unwind qua C = UB).
fn ffi_guard<R>(site: &'static str, f: impl FnOnce() -> Result<R, i32>) -> Result<R, i32> {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(r) => r,
        Err(payload) => {
            let detail = if let Some(s) = payload.downcast_ref::<&str>() {
                (*s).to_string()
            } else if let Some(s) = payload.downcast_ref::<String>() {
                s.clone()
            } else {
                "opaque panic payload".to_string()
            };
            error::set_error(
                codes::ERR_ENGINE_INTERNAL,
                format!("panic tại {site} đã được chặn bên Rust (không unwind qua FFI): {detail}"),
            );
            Err(codes::ERR_ENGINE_INTERNAL)
        }
    }
}

/// # Safety
/// Caller cam kết `p` trỏ tới chuỗi C hợp lệ, NUL-terminated, UTF-8,
/// có hiệu lực trong suốt lời gọi hiện tại.
unsafe fn cstr_to_string(p: *const c_char, what: &str) -> Result<String, i32> {
    if p.is_null() {
        error::set_error(codes::ERR_NULL_ARG, format!("{what}: con trỏ NULL"));
        return Err(codes::ERR_NULL_ARG);
    }
    // SAFETY: điều kiện nêu trong mục Safety phía trên.
    let cstr = unsafe { CStr::from_ptr(p) };
    match cstr.to_str() {
        Ok(s) => Ok(s.to_string()),
        Err(_) => {
            error::set_error(
                codes::ERR_BAD_UTF8,
                format!("{what}: chuỗi không phải UTF-8 hợp lệ"),
            );
            Err(codes::ERR_BAD_UTF8)
        }
    }
}

/// # Safety
/// Caller cam kết `[p, p+len)` đọc được trong suốt lời gọi hiện tại
/// (Java cấp trong Arena và không đóng Arena giữa call).
unsafe fn read_bytes<'a>(p: *const u8, len: usize, what: &str) -> Result<&'a [u8], i32> {
    if len == 0 {
        return Ok(&[]);
    }
    if p.is_null() {
        error::set_error(
            codes::ERR_NULL_ARG,
            format!("{what}: buffer NULL với len={len}"),
        );
        return Err(codes::ERR_NULL_ARG);
    }
    // SAFETY: điều kiện nêu trong mục Safety phía trên.
    Ok(unsafe { slice::from_raw_parts(p, len) })
}

/// Ghi `data` (+ NUL) vào buffer caller. `*out_len` luôn = số byte cần thiết.
fn write_out(buf: *mut u8, cap: usize, out_len: *mut usize, data: &[u8]) -> i32 {
    if out_len.is_null() {
        error::set_error(codes::ERR_NULL_ARG, "out_len là NULL");
        return codes::ERR_NULL_ARG;
    }
    let needed = data.len() + 1; // + NUL để native debug dễ hơn
    // SAFETY: out_len cam kết hợp lệ theo hợp đồng FFI (Java cấp segment trong Arena).
    unsafe { *out_len = needed; }
    if needed > cap {
        error::set_error(
            codes::ERR_BUFFER_TOO_SMALL,
            format!("buffer {cap} byte < {needed} byte cần thiết; cấp phát lại rồi gọi lại"),
        );
        return codes::ERR_BUFFER_TOO_SMALL;
    }
    if buf.is_null() {
        error::set_error(codes::ERR_NULL_ARG, "buf là NULL");
        return codes::ERR_NULL_ARG;
    }
    // SAFETY: caller cam kết buf ghi được `cap` byte và đã kiểm chứng needed <= cap.
    unsafe {
        if !data.is_empty() {
            std::ptr::copy_nonoverlapping(data.as_ptr(), buf, data.len());
        }
        *buf.add(data.len()) = 0;
        // THÀNH CÔNG: out_len = số byte dữ liệu thực (KHÔNG tính NUL).
        *out_len = data.len();
    }
    error::set_ok();
    codes::OK
}

fn emit_done(cb: QrsTokenCb, user_data: *mut c_void) {
    // SAFETY: callback do Java cấp qua upcallStub; payload DONE là con trỏ NULL
    // (không đọc gì) — hợp đồng đã ghi rõ trong ABI spec.
    unsafe { cb(user_data, std::ptr::null(), 0, EVENT_DONE) };
}

fn engine_name_of_build() -> &'static str {
    if cfg!(feature = "mistralrs") {
        "reference+mistralrs"
    } else {
        "reference"
    }
}

// ---------------------------------------------------------------------------
// ABI: phiên bản / thông tin môi trường
// ---------------------------------------------------------------------------

/// Phiên bản ABI (hiện tại 1). Java kiểm tra lúc bind để fail-fast khi lệch hợp đồng.
#[no_mangle]
pub extern "C" fn qrs_abi_version() -> u32 {
    ABI_VERSION
}

/// Chuỗi phiên bản tĩnh: "qwen-rust-core <ver> (engine=<engine>) abi=<n>".
/// Con trỏ có hiệu lực suốt tiến trình, KHÔNG cần free.
#[no_mangle]
pub extern "C" fn qrs_version() -> *const c_char {
    static VERSION: std::sync::OnceLock<CString> = std::sync::OnceLock::new();
    VERSION
        .get_or_init(|| {
            CString::new(format!(
                "qwen-rust-core {} (engine={}) abi={ABI_VERSION}",
                env!("CARGO_PKG_VERSION"),
                engine_name_of_build()
            ))
            .unwrap()
        })
        .as_ptr()
}

/// Bitmask ISA runtime (openset-llm-style). Xem `isa.rs` cho ý nghĩa từng bit.
#[no_mangle]
pub extern "C" fn qrs_detect_isa() -> u32 {
    isa::detect()
}

/// Số engine đang sống trong registry (dùng cho test phát hiện leak handle).
#[no_mangle]
pub extern "C" fn qrs_active_engines() -> u32 {
    Registry::global().count() as u32
}

/// Hàm rác dùng đo FFI overhead (nan giây/lời gọi) từ phía Java.
#[no_mangle]
pub extern "C" fn qrs_noop(x: i32) -> i32 {
    x.wrapping_add(1)
}

// ---------------------------------------------------------------------------
// ABI: vòng đời engine
// ---------------------------------------------------------------------------

/// Tạo engine từ config JSON. Trả handle > 0, hoặc mã lỗi âm.
#[no_mangle]
pub extern "C" fn qrs_engine_new(cfg_json: *const c_char) -> i64 {
    error::set_ok();
    ffi_guard("qrs_engine_new", || {
        let raw = if cfg_json.is_null() {
            "{}".to_string()
        } else {
            unsafe { cstr_to_string(cfg_json, "cfg_json") }?
        };
        let cfg = if raw.trim().is_empty() {
            EngineConfig::default()
        } else {
            EngineConfig::from_json(&raw)?
        };
        cfg.validate()?;

        let engine: Arc<dyn Engine> = match cfg.engine.as_str() {
            "reference" => Arc::new(ReferenceEngine::new(cfg.clone())),
            "mistralrs" => {
                #[cfg(feature = "mistralrs")]
                {
                    Arc::new(MistralRsEngine::new(cfg.clone())?)
                }
                #[cfg(not(feature = "mistralrs"))]
                {
                    error::set_error(
                        codes::ERR_CONFIG_INVALID,
                        "engine=mistralrs nhưng thư viện được build không có \
                         --features mistralrs; hãy rebuild hoặc dùng engine=auto",
                    );
                    return Err(codes::ERR_CONFIG_INVALID);
                }
            }
            _ => {
                // "auto": dùng engine mạnh nhất mà binary hiện có hỗ trợ.
                #[cfg(feature = "mistralrs")]
                {
                    Arc::new(MistralRsEngine::new(cfg.clone())?)
                }
                #[cfg(not(feature = "mistralrs"))]
                {
                    Arc::new(ReferenceEngine::new(cfg.clone()))
                }
            }
        };
        Ok(Registry::global().insert(engine))
    })
    .unwrap_or_else(|code| code as i64)
}

/// Giải phóng engine. An toàn gọi nhiều lần (lần sau trả ERR_STALE_HANDLE).
#[no_mangle]
pub extern "C" fn qrs_engine_free(handle: i64) -> i32 {
    error::set_ok();
    ffi_guard("qrs_engine_free", || {
        map_core(Registry::global().remove(handle))?;
        Ok(codes::OK)
    })
    .unwrap_or_else(|code| code)
}

/// Đặt cờ huỷ cho run đang chạy (hiệu lực run hiện tại; idempotent).
#[no_mangle]
pub extern "C" fn qrs_engine_cancel(handle: i64) -> i32 {
    error::set_ok();
    ffi_guard("qrs_engine_cancel", || {
        let slot = map_core(Registry::global().get(handle))?;
        slot.engine.cancel();
        Ok(codes::OK)
    })
    .unwrap_or_else(|code| code)
}

// ---------------------------------------------------------------------------
// ABI: model + inference
// ---------------------------------------------------------------------------

/// Nạp model GGUF. `load_cfg` hiện reserved (truyền NULL hoặc "{}").
/// Fast-fail: header GGUF sai → `ERR_MODEL_LOAD_FAILED` trong vài ms.
#[no_mangle]
pub extern "C" fn qrs_load_model(handle: i64, path: *const c_char, load_cfg: *const c_char) -> i32 {
    error::set_ok();
    ffi_guard("qrs_load_model", || {
        let _ = load_cfg; // reserved cho ABI v1
        let slot = map_core(Registry::global().get(handle))?;
        let path = unsafe { cstr_to_string(path, "path") }?;
        map_core(slot.engine.load_model(Path::new(&path)))?;
        Ok(codes::OK)
    })
    .unwrap_or_else(|code| code)
}

/// Sinh văn bản đồng bộ; kết quả JSON ghi vào (out_buf, out_cap, out_len).
/// JSON: {"text","prompt_tokens","output_tokens","ttft_us","total_us","cancelled"}
#[no_mangle]
pub extern "C" fn qrs_generate(
    handle: i64,
    prompt_ptr: *const u8,
    prompt_len: usize,
    params_json: *const c_char,
    out_buf: *mut u8,
    out_cap: usize,
    out_len: *mut usize,
) -> i32 {
    error::set_ok();
    ffi_guard("qrs_generate", || {
        let slot = map_core(Registry::global().get(handle))?;
        let prompt_bytes = unsafe { read_bytes(prompt_ptr, prompt_len, "prompt") }?;
        let prompt = match std::str::from_utf8(prompt_bytes) {
            Ok(s) => s.to_string(),
            Err(_) => {
                error::set_error(codes::ERR_BAD_UTF8, "prompt không phải UTF-8 hợp lệ");
                return Err(codes::ERR_BAD_UTF8);
            }
        };
        let params = parse_params(params_json)?;

        let _busy = map_core(BusyGuard::acquire(&slot.generating))?;
        let out = map_core(slot.engine.generate(&prompt, &params))?;

        let payload = json!({
            "text": out.text,
            "prompt_tokens": out.prompt_tokens,
            "output_tokens": out.output_tokens,
            "ttft_us": out.ttft_us,
            "total_us": out.total_us,
            "cancelled": out.cancelled,
        })
        .to_string();
        Ok(write_out(out_buf, out_cap, out_len, payload.as_bytes()))
    })
    .unwrap_or_else(|code| code)
}

/// Sinh văn bản stream: mỗi token đẩy qua `cb` (kind=EVENT_TOKEN), tổng kết
/// thống kê (kind=EVENT_STATS), và ALWAYS kết thúc bằng EVENT_DONE.
/// Callback trả 0 → huỷ hợp tác → trả `ERR_CANCELLED`.
#[no_mangle]
pub extern "C" fn qrs_generate_stream(
    handle: i64,
    prompt_ptr: *const u8,
    prompt_len: usize,
    params_json: *const c_char,
    cb: Option<QrsTokenCb>,
    user_data: *mut c_void,
) -> i32 {
    error::set_ok();
    ffi_guard("qrs_generate_stream", || {
        let slot = map_core(Registry::global().get(handle))?;
        let cb = match cb {
            Some(cb) => cb,
            None => {
                error::set_error(codes::ERR_NULL_ARG, "callback stream là NULL");
                return Err(codes::ERR_NULL_ARG);
            }
        };
        let prompt_bytes = unsafe { read_bytes(prompt_ptr, prompt_len, "prompt") }?;
        let prompt = match std::str::from_utf8(prompt_bytes) {
            Ok(s) => s.to_string(),
            Err(_) => {
                error::set_error(codes::ERR_BAD_UTF8, "prompt không phải UTF-8 hợp lệ");
                return Err(codes::ERR_BAD_UTF8);
            }
        };
        let params = parse_params(params_json)?;

        let _busy = map_core(BusyGuard::acquire(&slot.generating))?;

        let mut sink = |event: StreamEvent| -> bool {
            let (payload, kind) = match event {
                StreamEvent::Token(t) => (t.as_bytes(), EVENT_TOKEN),
                StreamEvent::Stats(s) => (s.as_bytes(), EVENT_STATS),
            };
            // SAFETY: cb là upcall stub Java cấp; payload chỉ hợp lệ trong lúc
            // callback chạy — phía Java cam kết copy ngay trước khi trả về.
            let keep_going = unsafe { cb(user_data, payload.as_ptr(), payload.len(), kind) };
            keep_going != 0
        };

        let result = map_core(slot.engine.generate_stream(&prompt, &params, &mut sink));
        emit_done(cb, user_data); // luôn phát DONE dù thành công hay huỷ
        result.map(|_| codes::OK)
    })
    .unwrap_or_else(|code| code)
}

/// Snapshot thống kê JSON của engine (+ handle, abi_version, registry_active).
#[no_mangle]
pub extern "C" fn qrs_stats_json(handle: i64, buf: *mut u8, cap: usize, out_len: *mut usize) -> i32 {
    error::set_ok();
    ffi_guard("qrs_stats_json", || {
        let slot = map_core(Registry::global().get(handle))?;
        let mut stats = slot.engine.stats();
        if let Some(obj) = stats.as_object_mut() {
            obj.insert("handle".into(), json!(handle));
            obj.insert("abi_version".into(), json!(ABI_VERSION));
            obj.insert(
                "registry_active".into(),
                json!(Registry::global().count()),
            );
        }
        Ok(write_out(buf, cap, out_len, stats.to_string().as_bytes()))
    })
    .unwrap_or_else(|code| code)
}

// ---------------------------------------------------------------------------
// ABI: lỗi TLS
// ---------------------------------------------------------------------------

/// Đọc thông điệp lỗi cuối cùng của thread hiện tại. Trả độ dài đã copy (>=0),
/// hoặc `ERR_BUFFER_TOO_SMALL` nếu buffer thiếu (TLS KHÔNG bị ghi đè —
/// gọi lại với buffer lớn hơn vẫn đọc được lỗi cũ).
#[no_mangle]
pub extern "C" fn qrs_last_error(buf: *mut u8, cap: usize) -> i32 {
    error::copy_last_error(buf, cap)
}

/// Mã lỗi cuối cùng của thread hiện tại.
#[no_mangle]
pub extern "C" fn qrs_last_error_code() -> i32 {
    error::last_code()
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

fn parse_params(params_json: *const c_char) -> Result<GenParams, i32> {
    if params_json.is_null() {
        return Ok(GenParams::default());
    }
    let raw = unsafe { cstr_to_string(params_json, "params_json") }?;
    if raw.trim().is_empty() {
        return Ok(GenParams::default());
    }
    let params = GenParams::from_json(&raw)?;
    params.validate()?;
    Ok(params)
}

// ---------------------------------------------------------------------------
// Tests: tự kiểm tra ABI bằng cách gọi chính các hàm extern "C" trong Rust
// (tương đương hành vi Java sẽ có — nền cho cross-language conformance test).
// ---------------------------------------------------------------------------

#[cfg(test)]
mod tests {
    use super::*;
    use std::ffi::CString;

    fn new_engine(cfg: &str) -> i64 {
        let cfg = CString::new(cfg).unwrap();
        qrs_engine_new(cfg.as_ptr())
    }

    fn load(h: i64, path: &str) -> i32 {
        let p = CString::new(path).unwrap();
        qrs_load_model(h, p.as_ptr(), std::ptr::null())
    }

    fn gen(h: i64, prompt: &str, params_json: Option<&str>, cap: usize) -> (i32, String, usize) {
        let params_c = params_json.map(|s| CString::new(s).unwrap());
        let params_ptr = params_c
            .as_ref()
            .map(|c| c.as_ptr())
            .unwrap_or(std::ptr::null());
        let mut out_len: usize = 0;
        let mut buf = vec![0u8; cap.max(1)];
        let rc = qrs_generate(
            h,
            prompt.as_ptr(),
            prompt.len(),
            params_ptr,
            buf.as_mut_ptr(),
            cap.max(1),
            &mut out_len,
        );
        let text = if rc == 0 {
            String::from_utf8_lossy(&buf[..out_len]).to_string()
        } else {
            String::new()
        };
        (rc, text, out_len)
    }

    fn fast_cfg() -> String {
        r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":0}}"#.to_string()
    }

    struct CbState {
        calls: usize,
        kinds: Vec<u32>,
        tokens: Vec<String>,
        stop_after: Option<usize>,
    }

    impl CbState {
        fn new() -> Self {
            CbState { calls: 0, kinds: Vec::new(), tokens: Vec::new(), stop_after: None }
        }
    }

    unsafe extern "C" fn collect_cb(
        user_data: *mut c_void,
        token_ptr: *const u8,
        token_len: usize,
        kind: u32,
    ) -> i32 {
        // SAFETY: test cấp con trỏ tới CbState sống qua toàn bộ lời gọi stream.
        unsafe {
            let state = &mut *(user_data as *mut CbState);
            state.calls += 1;
            state.kinds.push(kind);
            if kind == EVENT_TOKEN && !token_ptr.is_null() && token_len > 0 {
                let bytes = slice::from_raw_parts(token_ptr, token_len);
                state.tokens.push(String::from_utf8_lossy(bytes).to_string());
            }
            match state.stop_after {
                Some(n) if state.tokens.len() >= n => 0,
                _ => 1,
            }
        }
    }

    #[test]
    fn abi_version_and_version_string() {
        assert_eq!(qrs_abi_version(), ABI_VERSION);
        let v = unsafe { CStr::from_ptr(qrs_version()) }
            .to_string_lossy()
            .to_string();
        assert!(v.starts_with("qwen-rust-core"), "{v}");
        assert!(v.contains("abi=1"), "{v}");
    }

    #[test]
    fn noop_is_increment() {
        assert_eq!(qrs_noop(41), 42);
    }

    #[test]
    fn isa_mask_is_never_zero() {
        assert!(qrs_detect_isa() & isa::ISA_SCALAR != 0);
    }

    #[test]
    fn engine_lifecycle_and_active_count() {
        let before = qrs_active_engines();
        let h = new_engine(&fast_cfg());
        assert!(h > 0, "handle phải > 0");
        assert_eq!(qrs_active_engines(), before + 1);
        assert_eq!(qrs_engine_free(h), codes::OK);
        assert_eq!(qrs_active_engines(), before);
    }

    #[test]
    fn stale_handle_returns_clean_error_not_crash() {
        let before = qrs_active_engines();
        let h = new_engine(&fast_cfg());
        qrs_engine_free(h);
        // Sau free, mọi thao tác trên handle cũ phải trả lỗi sạch (không segfault).
        assert_eq!(qrs_engine_free(h), codes::ERR_STALE_HANDLE);
        assert_eq!(qrs_engine_cancel(h), codes::ERR_STALE_HANDLE);
        let (rc, _, _) = gen(h, "x", None, 4096);
        assert_eq!(rc, codes::ERR_STALE_HANDLE);
        assert_eq!(qrs_last_error_code(), codes::ERR_STALE_HANDLE);
        // Garbage handle tuyệt đối cũng chỉ là lỗi sạch.
        assert_eq!(qrs_engine_free(999_999_999), codes::ERR_STALE_HANDLE);
        assert_eq!(qrs_active_engines(), before);
    }

    #[test]
    fn invalid_config_json() {
        let bad = CString::new("{oops").unwrap();
        assert_eq!(qrs_engine_new(bad.as_ptr()), codes::ERR_BAD_JSON as i64);
        assert_eq!(qrs_last_error_code(), codes::ERR_BAD_JSON);
    }

    #[test]
    fn invalid_config_value() {
        assert_eq!(
            new_engine(r#"{"context_len":8}"#),
            codes::ERR_CONFIG_INVALID as i64
        );
        assert_eq!(
            new_engine(r#"{"engine":"unknown"}"#),
            codes::ERR_CONFIG_INVALID as i64
        );
        // speculative bật nhưng thiếu draft_path
        assert_eq!(
            new_engine(r#"{"speculative":{"enabled":true}}"#),
            codes::ERR_CONFIG_INVALID as i64
        );
    }

    #[test]
    fn generate_requires_loaded_model() {
        let h = new_engine(&fast_cfg());
        let (rc, _, _) = gen(h, "hello", None, 4096);
        assert_eq!(rc, codes::ERR_MODEL_NOT_LOADED);
        qrs_engine_free(h);
    }

    #[test]
    fn bad_gguf_is_rejected_fast() {
        let h = new_engine(&fast_cfg());
        let bad = std::env::temp_dir().join("qrs_abi_bad.gguf");
        std::fs::write(&bad, b"NOT_GGUF_AT_ALL").unwrap();
        let rc = load(h, bad.to_str().unwrap());
        std::fs::remove_file(&bad).ok();
        assert_eq!(rc, codes::ERR_MODEL_LOAD_FAILED);
        // Thư mục không tồn tại cũng vậy.
        assert_eq!(load(h, "/nonexistent/path/qwen.gguf"), codes::ERR_MODEL_LOAD_FAILED);
        qrs_engine_free(h);
    }

    #[test]
    fn generate_is_deterministic_and_json_complete() {
        let before = qrs_active_engines();
        let h = new_engine(&fast_cfg());
        load(h, "stub://abi");
        let (rc1, json1, _) =
            gen(h, "hello world", Some(r#"{"seed":42,"max_tokens":8}"#), 4096);
        let (rc2, json2, _) =
            gen(h, "hello world", Some(r#"{"seed":42,"max_tokens":8}"#), 4096);
        assert_eq!(rc1, codes::OK);
        assert_eq!(rc2, codes::OK);
        // Timing (ttft_us/total_us) tất nhiên khác giữa hai run — so sánh phần text.
        let v1: serde_json::Value = serde_json::from_str(&json1).unwrap();
        let v2: serde_json::Value = serde_json::from_str(&json2).unwrap();
        assert_eq!(v1["text"], v2["text"], "cùng seed phải ra cùng kết quả");
        let v = v1;
        assert!(v["text"].as_str().unwrap().split_whitespace().count() >= 8);
        assert_eq!(v["prompt_tokens"], 2);
        assert_eq!(v["output_tokens"], 8);
        assert!(v["ttft_us"].as_u64().is_some());
        assert!(v["total_us"].as_u64().is_some());
        assert_eq!(v["cancelled"], false);
        println!("GOLDEN(hello world, seed=42, n=8) = {}", v["text"]);
        qrs_engine_free(h);
    }

    #[test]
    fn empty_prompt_is_accepted() {
        let h = new_engine(&fast_cfg());
        load(h, "stub://abi");
        let (rc, json, _) = gen(h, "", Some(r#"{"seed":1,"max_tokens":2}"#), 4096);
        assert_eq!(rc, codes::OK);
        let v: serde_json::Value = serde_json::from_str(&json).unwrap();
        assert_eq!(v["prompt_tokens"], 0);
        qrs_engine_free(h);
    }

    #[test]
    fn bad_utf8_prompt_maps_to_clean_error() {
        let h = new_engine(&fast_cfg());
        load(h, "stub://abi");
        let garbage: [u8; 3] = [0xFF, 0xFE, 0x00];
        let mut out_len: usize = 0;
        let mut buf = vec![0u8; 1024];
        let rc = qrs_generate(
            h,
            garbage.as_ptr(),
            2,
            std::ptr::null(),
            buf.as_mut_ptr(),
            1024,
            &mut out_len,
        );
        assert_eq!(rc, codes::ERR_BAD_UTF8);
        qrs_engine_free(h);
    }

    #[test]
    fn buffer_too_small_then_resize() {
        let h = new_engine(&fast_cfg());
        load(h, "stub://abi");
        let mut out_len: usize = 0;
        let rc = gen(h, "resize me", Some(r#"{"seed":5,"max_tokens":8}"#), 4).0;
        assert_eq!(rc, codes::ERR_BUFFER_TOO_SMALL);
        // Pattern chuẩn phía Java: đọc *out_len (đã set) rồi cấp buffer to hơn.
        let mut probe: usize = 0;
        let mut small = vec![0u8; 4];
        let params = CString::new(r#"{"seed":5,"max_tokens":8}"#).unwrap();
        let rc = qrs_generate(
            h,
            "resize me".as_ptr(),
            9,
            params.as_ptr(),
            small.as_mut_ptr(),
            4,
            &mut probe,
        );
        assert_eq!(rc, codes::ERR_BUFFER_TOO_SMALL);
        assert!(probe > 4, "out_len phải chứa kích thước cần thiết: {probe}");
        let (rc2, json, len) =
            gen(h, "resize me", Some(r#"{"seed":5,"max_tokens":8}"#), probe);
        assert_eq!(rc2, codes::OK);
        assert!(probe >= len + 1, "probe={probe} len={len}");
        assert!(serde_json::from_str::<serde_json::Value>(&json).is_ok());
        qrs_engine_free(h);
    }

    #[test]
    fn stream_collects_tokens_stats_and_done() {
        let h = new_engine(&fast_cfg());
        load(h, "stub://abi");
        let mut state = CbState::new();
        let params = CString::new(r#"{"seed":7,"max_tokens":6}"#).unwrap();
        let rc = qrs_generate_stream(
            h,
            "stream me".as_ptr(),
            9,
            params.as_ptr(),
            Some(collect_cb),
            &mut state as *mut CbState as *mut c_void,
        );
        assert_eq!(rc, codes::OK);
        assert_eq!(state.tokens.len(), 6);
        assert!(state.kinds.contains(&EVENT_STATS), "phải có sự kiện STATS");
        assert_eq!(*state.kinds.last().unwrap(), EVENT_DONE, "luôn kết thúc DONE");
        // Đúng thứ tự: token... -> STATS -> DONE
        assert_eq!(state.kinds[0], EVENT_TOKEN);
        assert_eq!(state.kinds[state.kinds.len() - 2], EVENT_STATS);
        qrs_engine_free(h);
    }

    #[test]
    fn callback_returning_zero_cancels_stream() {
        let h = new_engine(&fast_cfg());
        load(h, "stub://abi");
        let mut state = CbState { stop_after: Some(3), ..CbState::new() };
        let params = CString::new(r#"{"seed":7,"max_tokens":20}"#).unwrap();
        let rc = qrs_generate_stream(
            h,
            "stop early".as_ptr(),
            10,
            params.as_ptr(),
            Some(collect_cb),
            &mut state as *mut CbState as *mut c_void,
        );
        assert_eq!(rc, codes::ERR_CANCELLED);
        assert_eq!(state.tokens.len(), 3);
        assert_eq!(qrs_last_error_code(), codes::ERR_CANCELLED);
        qrs_engine_free(h);
    }

    #[test]
    fn cancel_from_other_thread_interrupts_stream() {
        use std::sync::atomic::{AtomicUsize, Ordering};
        static CANCEL_TEST_TOKENS: AtomicUsize = AtomicUsize::new(0);
        unsafe extern "C" fn counting_cb(
            _user_data: *mut c_void,
            _token_ptr: *const u8,
            _token_len: usize,
            kind: u32,
        ) -> i32 {
            if kind == EVENT_TOKEN {
                CANCEL_TEST_TOKENS.fetch_add(1, Ordering::SeqCst);
            }
            1 // chỉ đếm, không dừng bằng callback — huỷ qua qrs_engine_cancel
        }

        let h = new_engine(
            r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":25}}"#,
        );
        load(h, "stub://abi");
        CANCEL_TEST_TOKENS.store(0, Ordering::SeqCst);
        let worker = std::thread::spawn(move || {
            let params = CString::new(r#"{"seed":9,"max_tokens":50}"#).unwrap();
            qrs_generate_stream(
                h,
                "long running".as_ptr(),
                12,
                params.as_ptr(),
                Some(counting_cb),
                std::ptr::null_mut(),
            )
        });
        std::thread::sleep(std::time::Duration::from_millis(30));
        assert_eq!(qrs_engine_cancel(h), codes::OK);
        let rc = worker.join().unwrap();
        let tokens = CANCEL_TEST_TOKENS.load(Ordering::SeqCst);
        assert_eq!(rc, codes::ERR_CANCELLED);
        assert!(tokens < 50, "tokens={tokens}");
        qrs_engine_free(h);
    }

    #[test]
    fn second_run_while_busy_returns_busy() {
        let h = new_engine(
            r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":15}}"#,
        );
        load(h, "stub://abi");
        let worker = std::thread::spawn(move || {
            let (rc, _, _) = gen(h, "slow run", Some(r#"{"seed":1,"max_tokens":20}"#), 4096);
            rc
        });
        std::thread::sleep(std::time::Duration::from_millis(20));
        let (busy_rc, _, _) = gen(h, "second", None, 4096);
        assert_eq!(busy_rc, codes::ERR_BUSY);
        let first = worker.join().unwrap();
        assert_eq!(first, codes::OK);
        // Hết run, engine dùng lại được ngay.
        let (again, _, _) = gen(h, "third", None, 4096);
        assert_eq!(again, codes::OK);
        qrs_engine_free(h);
    }

    #[test]
    fn stats_json_has_merged_fields() {
        let h = new_engine(&fast_cfg());
        load(h, "stub://stats");
        let mut out_len: usize = 0;
        let mut buf = vec![0u8; 4096];
        let rc = qrs_stats_json(h, buf.as_mut_ptr(), 4096, &mut out_len);
        assert_eq!(rc, codes::OK);
        let json = String::from_utf8_lossy(&buf[..out_len]).to_string();
        let v: serde_json::Value = serde_json::from_str(&json).unwrap();
        assert_eq!(v["handle"], h);
        assert_eq!(v["abi_version"], ABI_VERSION);
        assert_eq!(v["engine"], "reference");
        assert_eq!(v["model_loaded"], true);
        assert!(v["isa"].as_str().is_some());
        assert_eq!(v["registry_active"], qrs_active_engines());
        qrs_engine_free(h);
    }

    #[test]
    fn last_error_survives_small_buffer_retry() {
        let h = new_engine(&fast_cfg());
        // gây lỗi
        let (rc, _, _) = gen(h, "x", None, 4096);
        assert_eq!(rc, codes::ERR_MODEL_NOT_LOADED);
        // đọc bằng buffer quá nhỏ -> BUFFER_TOO_SMALL, lỗi KHÔNG bị xoá
        let mut tiny = vec![0u8; 2];
        let rc_read = qrs_last_error(tiny.as_mut_ptr(), 2);
        assert_eq!(rc_read, codes::ERR_BUFFER_TOO_SMALL);
        assert_eq!(qrs_last_error_code(), codes::ERR_MODEL_NOT_LOADED);
        // đọc lại với buffer đủ lớn -> vẫn còn nguyên lỗi
        let mut big = vec![0u8; 4096];
        let n = qrs_last_error(big.as_mut_ptr(), 4096);
        assert!(n > 0);
        let msg = String::from_utf8_lossy(&big[..n as usize]).to_string();
        assert!(msg.contains("load model"), "{msg}");
        qrs_engine_free(h);
    }

    #[test]
    fn null_args_map_to_null_arg_code() {
        // callback NULL trong stream
        let h = new_engine(&fast_cfg());
        load(h, "stub://abi");
        let params = CString::new(r#"{"seed":1,"max_tokens":2}"#).unwrap();
        let rc = qrs_generate_stream(
            h,
            "p".as_ptr(),
            1,
            params.as_ptr(),
            None,
            std::ptr::null_mut(),
        );
        assert_eq!(rc, codes::ERR_NULL_ARG);
        // prompt NULL với len > 0
        let mut out_len: usize = 0;
        let mut buf = vec![0u8; 1024];
        let rc = qrs_generate(
            h,
            std::ptr::null(),
            5,
            std::ptr::null(),
            buf.as_mut_ptr(),
            1024,
            &mut out_len,
        );
        assert_eq!(rc, codes::ERR_NULL_ARG);
        qrs_engine_free(h);
    }
}
