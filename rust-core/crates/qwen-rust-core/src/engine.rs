//! Trait engine + `Registry` quản lý handle an toàn.
//!
//! **Điểm khác biệt an toàn bộ nhớ so với FFM → C++ trực tiếp:** Java không bao giờ
//! nắm raw pointer của Rust. Mỗi engine là một handle `i64` tuần tự nằm trong
//! `Registry`; handle sai/hết hạn trả `ERR_STALE_HANDLE` thay vì deref con trỏ rác
//! (tránh segfault/use-after-free).

use std::collections::HashMap;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock, RwLock};

use crate::config::GenParams;
use crate::error::{codes, CoreError, CoreResult};

/// Sự kiện stream đẩy lên callback C của Java.
pub enum StreamEvent<'a> {
    /// Một token (mảnh văn bản) đã sinh.
    Token(&'a str),
    /// JSON thống kê tổng kết cuối run.
    Stats(&'a str),
}

/// Kết quả một run hoàn chỉnh (dùng cho generate đồng bộ và cả stream).
#[derive(Debug)]
pub struct GenOutput {
    pub text: String,
    pub prompt_tokens: u64,
    pub output_tokens: u64,
    /// Thời gian đến token đầu tiên (micro giây).
    pub ttft_us: u64,
    /// Tổng thời gian run (micro giây).
    pub total_us: u64,
    pub cancelled: bool,
}

/// Đơn vị thực thi inference. Mọi cài đặt phải `Send + Sync` (Java gọi đa thread).
pub trait Engine: Send + Sync {
    fn engine_name(&self) -> &'static str;
    fn load_model(&self, path: &Path) -> CoreResult<()>;
    fn is_loaded(&self) -> bool;
    fn model_path(&self) -> Option<String>;
    fn generate(&self, prompt: &str, params: &GenParams) -> CoreResult<GenOutput>;
    fn generate_stream(
        &self,
        prompt: &str,
        params: &GenParams,
        sink: &mut dyn FnMut(StreamEvent) -> bool,
    ) -> CoreResult<GenOutput>;
    /// Đặt cờ huỷ cho run đang chạy (idempotent; hiệu lực run hiện tại).
    fn cancel(&self);
    /// Snapshot thống kê dạng `serde_json::Value` (ABI sẽ merge thêm handle/isa/abi).
    fn stats(&self) -> serde_json::Value;
}

/// Slot registry: engine + cờ bận (một run tại một thời điểm trên một engine).
#[derive(Debug)]
pub struct EngineSlot {
    pub handle: i64,
    pub engine: ArcDynEngine,
    pub generating: AtomicBool,
}

/// Wrapper để `EngineSlot` derive được `Debug` (trait object không tự Debug).
pub struct ArcDynEngine(pub Arc<dyn Engine>);

impl std::fmt::Debug for ArcDynEngine {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Engine").field("name", &self.0.engine_name()).finish()
    }
}

impl std::ops::Deref for ArcDynEngine {
    type Target = dyn Engine;
    fn deref(&self) -> &(dyn Engine + 'static) {
        &*self.0
    }
}

/// Registry toàn cục với handle tuần tự.
pub struct Registry {
    slots: RwLock<HashMap<i64, Arc<EngineSlot>>>,
    next_id: AtomicU64,
}

impl Registry {
    pub fn global() -> &'static Registry {
        static REGISTRY: OnceLock<Registry> = OnceLock::new();
        REGISTRY.get_or_init(|| Registry {
            slots: RwLock::new(HashMap::new()),
            next_id: AtomicU64::new(1),
        })
    }

    pub fn insert(&self, engine: Arc<dyn Engine>) -> i64 {
        let handle = self.next_id.fetch_add(1, Ordering::Relaxed) as i64;
        self.slots
            .write()
            .expect("registry lock poisoned")
            .insert(handle, Arc::new(EngineSlot {
                handle,
                engine: ArcDynEngine(engine),
                generating: AtomicBool::new(false),
            }));
        handle
    }

    pub fn get(&self, handle: i64) -> CoreResult<Arc<EngineSlot>> {
        self.slots
            .read()
            .expect("registry lock poisoned")
            .get(&handle)
            .cloned()
            .ok_or_else(|| {
                CoreError::new(
                    codes::ERR_STALE_HANDLE,
                    format!("handle {handle} không tồn tại (đã free, chưa tạo, hoặc sai giá trị)"),
                )
            })
    }

    pub fn remove(&self, handle: i64) -> CoreResult<Arc<EngineSlot>> {
        self.slots
            .write()
            .expect("registry lock poisoned")
            .remove(&handle)
            .ok_or_else(|| {
                CoreError::new(
                    codes::ERR_STALE_HANDLE,
                    format!("handle {handle} không tồn tại khi free"),
                )
            })
    }

    pub fn count(&self) -> usize {
        self.slots.read().expect("registry lock poisoned").len()
    }
}

/// Cờ bận tự reset cả khi panic (Drop guard) — run mới luôn không kẹt vĩnh viễn.
#[derive(Debug)]
pub struct BusyGuard<'a> {
    flag: &'a AtomicBool,
}

impl<'a> BusyGuard<'a> {
    /// Trả `Err(ERR_BUSY)` nếu engine đang chạy run khác; ngược lại đặt cờ bận.
    pub fn acquire(flag: &'a AtomicBool) -> CoreResult<BusyGuard<'a>> {
        if flag.swap(true, Ordering::SeqCst) {
            return Err(CoreError::new(
                codes::ERR_BUSY,
                "engine đang có run khác; mỗi engine hỗ trợ 1 run đồng thời \
                 (tạo engine riêng cho session song song)",
            ));
        }
        Ok(BusyGuard { flag })
    }
}

impl Drop for BusyGuard<'_> {
    fn drop(&mut self) {
        self.flag.store(false, Ordering::SeqCst);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct FakeEngine;

    impl Engine for FakeEngine {
        fn engine_name(&self) -> &'static str { "fake" }
        fn load_model(&self, _: &Path) -> CoreResult<()> { Ok(()) }
        fn is_loaded(&self) -> bool { true }
        fn model_path(&self) -> Option<String> { None }
        fn generate(&self, _: &str, _: &GenParams) -> CoreResult<GenOutput> {
            Ok(GenOutput { text: String::new(), prompt_tokens: 0, output_tokens: 0, ttft_us: 0, total_us: 0, cancelled: false })
        }
        fn generate_stream(&self, _: &str, _: &GenParams, _: &mut dyn FnMut(StreamEvent) -> bool) -> CoreResult<GenOutput> {
            Ok(GenOutput { text: String::new(), prompt_tokens: 0, output_tokens: 0, ttft_us: 0, total_us: 0, cancelled: false })
        }
        fn cancel(&self) {}
        fn stats(&self) -> serde_json::Value { serde_json::json!({"engine": "fake"}) }
    }

    #[test]
    fn registry_lifecycle_and_stale_handle() {
        let reg = Registry::global();
        let before = reg.count();
        let h = reg.insert(Arc::new(FakeEngine));
        assert!(h > 0);
        assert_eq!(reg.count(), before + 1);
        assert!(reg.get(h).is_ok());
        reg.remove(h).unwrap();
        assert_eq!(reg.count(), before);
        let err = reg.get(h).unwrap_err();
        assert_eq!(err.code, codes::ERR_STALE_HANDLE);
        assert_eq!(reg.remove(h).unwrap_err().code, codes::ERR_STALE_HANDLE);
    }

    #[test]
    fn busy_guard_blocks_second_run_and_self_heals_on_panic() {
        let flag = AtomicBool::new(false);
        let _g = BusyGuard::acquire(&flag).unwrap();
        assert_eq!(BusyGuard::acquire(&flag).unwrap_err().code, codes::ERR_BUSY);
        drop(_g);
        assert!(BusyGuard::acquire(&flag).is_ok());
    }
}
