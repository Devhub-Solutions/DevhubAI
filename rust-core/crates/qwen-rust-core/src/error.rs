//! Mã lỗi + kho lỗi per-thread cho lớp ABI.
//!
//! Quy ước: mọi lỗi phát sinh trong `extern "C"` đều được ghi vào TLS *ngay trước
//! khi trả mã lỗi về*. Java đọc lại bằng `qrs_last_error` / `qrs_last_error_code`
//! **trên cùng thread ngay sau lời gọi lỗi**.

// qrs_last_error*/set_error ghi vào `*mut c_char`/`buf` của caller Java — hợp đồng C ABI
// (xem docs/ABI-SPI.md), không thể đánh dấu unsafe ở signature mà không phá FFI.
#![allow(clippy::not_unsafe_ptr_arg_deref)]

use std::cell::RefCell;
use std::ffi::CString;

/// Mã lỗi chuẩn của ABI v1. Giá trị âm; mã không bao giờ đổi khi ABI version giữ nguyên.
pub mod codes {
    pub const OK: i32 = 0;
    pub const ERR_NULL_ARG: i32 = -1;
    pub const ERR_BAD_UTF8: i32 = -2;
    pub const ERR_BAD_JSON: i32 = -3;
    pub const ERR_CONFIG_INVALID: i32 = -4;
    pub const ERR_STALE_HANDLE: i32 = -5;
    pub const ERR_MODEL_NOT_LOADED: i32 = -6;
    pub const ERR_MODEL_LOAD_FAILED: i32 = -7;
    pub const ERR_GENERATION_FAILED: i32 = -8;
    pub const ERR_BUFFER_TOO_SMALL: i32 = -9;
    pub const ERR_BUSY: i32 = -10;
    pub const ERR_CANCELLED: i32 = -11;
    pub const ERR_ENGINE_INTERNAL: i32 = -12;

    /// Độ dài tối đa của thông điệp lỗi (giới hạn để caller cấp buffer cố định 4KB).
    pub const MAX_MESSAGE_LEN: usize = 2048;
}

/// Tên không đổi của từng mã lỗi (dùng cho log/thông báo).
pub fn code_name(code: i32) -> &'static str {
    match code {
        codes::OK => "OK",
        codes::ERR_NULL_ARG => "ERR_NULL_ARG",
        codes::ERR_BAD_UTF8 => "ERR_BAD_UTF8",
        codes::ERR_BAD_JSON => "ERR_BAD_JSON",
        codes::ERR_CONFIG_INVALID => "ERR_CONFIG_INVALID",
        codes::ERR_STALE_HANDLE => "ERR_STALE_HANDLE",
        codes::ERR_MODEL_NOT_LOADED => "ERR_MODEL_NOT_LOADED",
        codes::ERR_MODEL_LOAD_FAILED => "ERR_MODEL_LOAD_FAILED",
        codes::ERR_GENERATION_FAILED => "ERR_GENERATION_FAILED",
        codes::ERR_BUFFER_TOO_SMALL => "ERR_BUFFER_TOO_SMALL",
        codes::ERR_BUSY => "ERR_BUSY",
        codes::ERR_CANCELLED => "ERR_CANCELLED",
        codes::ERR_ENGINE_INTERNAL => "ERR_ENGINE_INTERNAL",
        _ => "UNKNOWN",
    }
}

/// Lỗi chuẩn nội bộ (giữ `code` thuộc bảng `codes`).
#[derive(Debug, Clone)]
pub struct CoreError {
    pub code: i32,
    pub message: String,
}

impl CoreError {
    pub fn new(code: i32, message: impl Into<String>) -> Self {
        Self { code, message: message.into() }
    }
}

pub type CoreResult<T> = Result<T, CoreError>;

/// Cho phép dùng `?` trực tiếp trong các hàm ABI trả `Result<_, i32>`:
/// lỗi được ghi vào TLS rồi nén thành mã lỗi.
impl From<CoreError> for i32 {
    fn from(e: CoreError) -> Self {
        set_error(e.code, e.message);
        e.code
    }
}

struct ThreadError {
    code: i32,
    message: Option<CString>,
}

thread_local! {
    static LAST_ERROR: RefCell<ThreadError> = const {
        RefCell::new(ThreadError { code: codes::OK, message: None })
    };
}

/// Ghi lỗi vào TLS của thread hiện tại. Chuỗi bị cắt ở `MAX_MESSAGE_LEN` ký tự.
pub fn set_error(code: i32, message: impl AsRef<str>) {
    debug_assert!(code != codes::OK, "dùng set_ok() để xoá lỗi, đừng set_error(0, ..)");
    let mut text = message.as_ref().to_string();
    if text.len() > codes::MAX_MESSAGE_LEN {
        text.truncate(codes::MAX_MESSAGE_LEN);
    }
    let cstr = CString::new(text)
        .unwrap_or_else(|_| CString::new("<error message contained interior NUL>").unwrap());
    LAST_ERROR.with(|slot| {
        let mut slot = slot.borrow_mut();
        slot.code = code;
        slot.message = Some(cstr);
    });
}

/// Xoá lỗi (đặt trạng thái OK) — được gọi ở đầu mỗi entry point ABI.
pub fn set_ok() {
    LAST_ERROR.with(|slot| {
        let mut slot = slot.borrow_mut();
        slot.code = codes::OK;
        slot.message = None;
    });
}

pub fn last_code() -> i32 {
    LAST_ERROR.with(|slot| slot.borrow().code)
}

/// Sao chép thông điệp lỗi cuối cùng vào buffer của caller.
///
/// Trả về: độ dài đã sao chép (>= 0, không tính NUL) nếu đủ chỗ;
/// `ERR_BUFFER_TOO_SMALL` nếu buffer nhỏ hơn thông điệp + NUL (không đụng tới TLS,
/// caller gọi lại với buffer to hơn là đọc được — giá trị lỗi vẫn còn nguyên).
pub fn copy_last_error(buf: *mut u8, cap: usize) -> i32 {
    LAST_ERROR.with(|slot| {
        let slot = slot.borrow();
        let bytes: &[u8] = slot.message.as_ref().map(|m| m.as_bytes()).unwrap_or(&[]);
        if bytes.len() + 1 > cap {
            return codes::ERR_BUFFER_TOO_SMALL;
        }
        if !bytes.is_empty() {
            // SAFETY: caller cam kết `buf` ghi được tối thiểu `cap` byte khi cap > 0;
            // ta đã kiểm chứng `cap >= bytes.len() + 1` phía trên.
            unsafe {
                std::ptr::copy_nonoverlapping(bytes.as_ptr(), buf, bytes.len());
                *buf.add(bytes.len()) = 0;
            }
        }
        bytes.len() as i32
    })
}
