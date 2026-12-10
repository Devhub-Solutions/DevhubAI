//! Các cài đặt `Engine` cụ thể.
//!
//! - [`reference`]: engine xác định (deterministic), giả lập TTFT/độ trễ token để
//!   test streaming/cancel/busy mà không cần model thật hay GPU/CPU mạnh.
//! - [`mistralrs`]: engine thực chiến dựa trên mistral.rs 0.8.x (feature `mistralrs`).

#[cfg(feature = "engine-reference")]
pub mod reference;

#[cfg(feature = "mistralrs")]
pub mod mistralrs;
