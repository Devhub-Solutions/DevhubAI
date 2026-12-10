//! Cấu hình engine + tham số sinh văn bản, trao đổi qua **JSON** (chính sách ABI
//! ổn định: thêm field mới không phá vỡ ABI cũ; field lạ được bỏ qua có chủ đích).

use serde::Deserialize;

use crate::error::{codes, CoreError, CoreResult};

/// Cấu hình tạo engine (`qrs_engine_new`). Tất cả field có default.
#[derive(Debug, Clone, Deserialize)]
#[serde(default)]
pub struct EngineConfig {
    /// "auto" (mặc định: mistralrs nếu build kèm feature, ngược lại reference),
    /// "reference" (deterministic, cho CI/test), "mistralrs" (thực chiến).
    pub engine: String,
    /// Số thread CPU cho tính toán; 0 = tự chọn theo số lõi (mặc định).
    pub n_threads: u32,
    /// Độ dài ngữ cảnh tối đa (token). Mặc định 4096 — hợp cho Qwen3 0.6B/1.7B.
    pub context_len: u32,
    /// Kích thước batch prefill (openset-llm: prefill batch lớn giảm TTFT).
    pub prefill_batch: u32,
    /// "paged" (paged attention + continuous batching của mistral.rs) | "vanilla".
    pub scheduler: String,
    /// Số token warmup sau khi load model để làm nóng cache/allocator (0 = tắt).
    pub warmup_tokens: u32,
    /// Speculative decoding (openset-llm + mistral.rs native).
    pub speculative: SpeculativeConfig,
    /// In-situ quantization khi load (mistral.rs ISQ); rỗng = tắt (GGUF đã lượng tử hoá).
    pub isq: IsqConfig,
    /// Ghi đè bitmask ISA (xem isa.rs); 0 = tự dò. Mặc định 0.
    pub isa_override: u32,
    /// Thư mục/id chứa tokenizer khi GGUF không nhúng tokenizer
    /// (VD: dir có tokenizer.json + tokenizer_config.json). Rỗng = bỏ qua.
    pub tokenizer_dir: String,
    /// Bật thinking mode của Qwen3 (đưa reasoning vào `reasoning_content`).
    pub enable_thinking: bool,
    /// Thông số mô phỏng — CHỈ engine `reference` dùng (CI/test nhanh).
    pub sim: SimConfig,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default)]
pub struct SpeculativeConfig {
    pub enabled: bool,
    /// Đường dẫn draft GGUF (VD: Qwen3-0.6B khi draft cho Qwen3-1.7B).
    pub draft_path: String,
    /// Số ứng viên draft mỗi vòng (top-k). Mặc định 4.
    pub top_k: u32,
    /// Số token lookahead tối đa. Mặc định 8.
    pub max_seq: u32,
}

impl Default for SpeculativeConfig {
    fn default() -> Self {
        Self { enabled: false, draft_path: String::new(), top_k: 4, max_seq: 8 }
    }
}

#[derive(Debug, Clone, Deserialize, Default)]
#[serde(default)]
pub struct IsqConfig {
    /// "q4k" | "q6k" | "q8_0" | "" (tắt).
    pub kind: String,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(default)]
pub struct SimConfig {
    /// Thời gian prefill mô phỏng (ms) trước token đầu tiên.
    pub ttft_ms: u64,
    /// Độ trễ mô phỏng mỗi token (ms).
    pub token_delay_ms: u64,
    /// Giới hạn số token mỗi run của engine tham chiếu.
    pub tokens_per_run: u32,
}

impl Default for SimConfig {
    fn default() -> Self {
        Self { ttft_ms: 20, token_delay_ms: 2, tokens_per_run: 24 }
    }
}

impl Default for EngineConfig {
    fn default() -> Self {
        Self {
            engine: "auto".to_string(),
            n_threads: 0,
            context_len: 4096,
            prefill_batch: 512,
            scheduler: "paged".to_string(),
            warmup_tokens: 4,
            speculative: SpeculativeConfig::default(),
            isq: IsqConfig::default(),
            isa_override: 0,
            tokenizer_dir: String::new(),
            enable_thinking: false,
            sim: SimConfig::default(),
        }
    }
}

impl EngineConfig {
    pub fn from_json(s: &str) -> CoreResult<EngineConfig> {
        serde_json::from_str(s)
            .map_err(|e| CoreError::new(codes::ERR_BAD_JSON, format!("config JSON: {e}")))
    }

    /// Kiểm tra ràng buộc nghiệp vụ; trả `ERR_CONFIG_INVALID` kèm lý do cụ thể.
    pub fn validate(&self) -> CoreResult<()> {
        let check = |ok: bool, msg: &str| -> CoreResult<()> {
            if ok { Ok(()) } else { Err(CoreError::new(codes::ERR_CONFIG_INVALID, msg.to_string())) }
        };
        check(
            matches!(self.engine.as_str(), "auto" | "reference" | "mistralrs"),
            "engine phải là auto|reference|mistralrs",
        )?;
        check(self.n_threads <= 1024, "n_threads > 1024 là phi lý")?;
        check(
            (64..=131072).contains(&self.context_len),
            "context_len phải trong [64, 131072]",
        )?;
        check(
            (16..=8192).contains(&self.prefill_batch),
            "prefill_batch phải trong [16, 8192]",
        )?;
        check(
            matches!(self.scheduler.as_str(), "paged" | "vanilla"),
            "scheduler phải là paged|vanilla",
        )?;
        check(self.warmup_tokens <= 512, "warmup_tokens <= 512")?;
        if self.speculative.enabled {
            check(
                !self.speculative.draft_path.trim().is_empty(),
                "speculative.enabled=true nhưng thiếu speculative.draft_path",
            )?;
            check(
                (1..=64).contains(&self.speculative.top_k),
                "speculative.top_k phải trong [1, 64]",
            )?;
            check(
                (1..=64).contains(&self.speculative.max_seq),
                "speculative.max_seq phải trong [1, 64]",
            )?;
        }
        check(
            matches!(self.isq.kind.as_str(), "" | "q4k" | "q6k" | "q8_0"),
            "isq.kind phải rỗng|q4k|q6k|q8_0",
        )?;
        Ok(())
    }

    /// Số thread hiệu lực (0 nghĩa là tự chọn).
    pub fn effective_threads(&self) -> u32 {
        if self.n_threads > 0 {
            return self.n_threads;
        }
        std::thread::available_parallelism()
            .map(|n| n.get() as u32)
            .unwrap_or(4)
    }
}

/// Tham số cho từng lần sinh văn bản (`qrs_generate` / `qrs_generate_stream`).
#[derive(Debug, Clone, Deserialize)]
#[serde(default)]
pub struct GenParams {
    pub max_tokens: u32,
    pub temperature: f32,
    pub top_p: f32,
    pub top_k: u32,
    /// 0 = dẫn xuất từ hash(prompt) (deterministic cho test).
    pub seed: u64,
    /// Chèn lại prompt vào đầu kết quả (mặc định false).
    pub echo_prompt: bool,
    /// Chuỗi dừng (stop sequences): dừng sinh khi output chứa chuỗi này;
    /// phần chuỗi dừng bị cắt khỏi kết quả (đối ứng `stop_toks` của SDK
    /// mistral.rs — `StopTokens::Seqs`, so khớp theo chuỗi con). Rỗng = tắt.
    pub stop: Vec<String>,
}

impl Default for GenParams {
    fn default() -> Self {
        Self {
            max_tokens: 256,
            temperature: 0.7,
            top_p: 0.95,
            top_k: 40,
            seed: 0,
            echo_prompt: false,
            stop: Vec::new(),
        }
    }
}

impl GenParams {
    pub fn from_json(s: &str) -> CoreResult<GenParams> {
        serde_json::from_str(s)
            .map_err(|e| CoreError::new(codes::ERR_BAD_JSON, format!("params JSON: {e}")))
    }

    pub fn validate(&self) -> CoreResult<()> {
        let check = |ok: bool, msg: &str| -> CoreResult<()> {
            if ok { Ok(()) } else { Err(CoreError::new(codes::ERR_CONFIG_INVALID, msg.to_string())) }
        };
        check((1..=32768).contains(&self.max_tokens), "max_tokens phải trong [1, 32768]")?;
        check(self.temperature <= 2.0, "temperature <= 2.0")?;
        check(self.top_p > 0.0 && self.top_p <= 1.0, "top_p phải trong (0, 1]")?;
        check((1..=256).contains(&self.top_k), "top_k phải trong [1, 256]")?;
        check(
            self.stop.len() <= 8,
            "stop tối đa 8 chuỗi (mistral.rs stop_toks có hạn chế thực tế)",
        )?;
        check(
            self.stop.iter().all(|s| !s.trim().is_empty() && s.len() <= 256),
            "mỗi chuỗi stop phải khác rỗng (sau trim) và ≤ 256 ký tự",
        )?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_config_passes_validation() {
        EngineConfig::default().validate().unwrap();
    }

    #[test]
    fn unknown_fields_are_ignored_forward_compatible() {
        let cfg = EngineConfig::from_json(r#"{"engine":"reference","future_field":123}"#).unwrap();
        assert_eq!(cfg.engine, "reference");
    }

    #[test]
    fn bad_json_maps_to_bad_json_code() {
        let err = EngineConfig::from_json("{oops").unwrap_err();
        assert_eq!(err.code, codes::ERR_BAD_JSON);
    }

    #[test]
    fn out_of_range_context_fails_validation() {
        let cfg = EngineConfig::from_json(r#"{"context_len":8}"#).unwrap();
        assert_eq!(cfg.validate().unwrap_err().code, codes::ERR_CONFIG_INVALID);
    }

    #[test]
    fn speculative_requires_draft_path() {
        let cfg = EngineConfig::from_json(r#"{"speculative":{"enabled":true}}"#).unwrap();
        assert_eq!(cfg.validate().unwrap_err().code, codes::ERR_CONFIG_INVALID);
        let ok = EngineConfig::from_json(
            r#"{"speculative":{"enabled":true,"draft_path":"/models/draft.gguf"}}"#,
        )
        .unwrap();
        ok.validate().unwrap();
    }

    #[test]
    fn params_validation_bounds() {
        assert!(GenParams::from_json(r#"{"max_tokens":0}"#).unwrap().validate().is_err());
        assert!(GenParams::from_json(r#"{"top_p":1.4}"#).unwrap().validate().is_err());
        assert!(GenParams::from_json(r#"{"top_k":0}"#).unwrap().validate().is_err());
        assert!(GenParams::default().validate().is_ok());
    }

    #[test]
    fn stop_sequences_parse_and_validate() {
        let p = GenParams::from_json(r#"{"stop":["</s>","<|end|>"]}"#).unwrap();
        assert_eq!(p.stop, vec!["</s>".to_string(), "<|end|>".to_string()]);
        p.validate().unwrap();
        // Field lạ từ phía Java khác (forward-compatible) vẫn bỏ qua.
        let p2 = GenParams::from_json(r#"{"stop":["END"],"stop_sequences":["OLD"]}"#).unwrap();
        assert_eq!(p2.stop, vec!["END".to_string()]);
    }

    #[test]
    fn stop_sequences_reject_invalid() {
        let err = GenParams::from_json(r#"{"stop":["   "]}"#)
            .unwrap()
            .validate()
            .unwrap_err();
        assert_eq!(err.code, codes::ERR_CONFIG_INVALID);
        let many: Vec<String> = (0..9).map(|i| format!("S{i}")) .collect();
        let err = GenParams::from_json(&format!(r#"{{"stop":{}}}"#, serde_json::json!(many)))
            .unwrap()
            .validate()
            .unwrap_err();
        assert_eq!(err.code, codes::ERR_CONFIG_INVALID);
    }
}
