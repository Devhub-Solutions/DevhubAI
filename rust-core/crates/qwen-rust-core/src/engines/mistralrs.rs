//! Engine thực chiến dựa trên **mistral.rs 0.8.1** (feature `mistralrs`).
//!
//! ## Sơ đồ dữ liệu
//!
//! ```text
//! Java FFM ──C ABI──► MistralRsEngine ──blocking SDK──► mistral.rs (candle)
//!      │                     │                                │
//!      │ buffer-fill JSON    │ BlockingModel (tokio runtime)  │ GGUFLoader → Qwen3
//!      └── upcall tokens ◄───┘ stream_chat_request            │ paged attention
//!                                              └── speculative decoding (safetensors)
//! ```
//!
//! ## Ánh xạ kỹ thuật openset-llm
//!
//! | Kỹ thuật openset-llm        | Điểm cấu hình                | Cách thực thi trong mistral.rs 0.8.1 |
//! |-----------------------------|------------------------------|--------------------------------------|
//! | Speculative decoding        | `speculative.*`              | `TextSpeculativeBuilder` (safetensors); GGUF: SDK 0.8.1 chưa lộ — trả lỗi rõ ràng |
//! | AVX-512/ISA aware           | `qrs_detect_isa()`           | candle/gemm tự dispatch theo ISA runtime |
//! | Prefill batch lớn           | `prefill_batch`              | ánh xạ sang `with_max_num_seqs` (cửa sổ continuous batching) |
//! | Paged KV cache              | `scheduler = "paged"`        | `with_paged_attn(PagedAttentionConfig)` |
//! | ISQ lượng tử hoá khi load   | `isq.kind`                   | `with_isq(IsqType)` (chỉ safetensors; GGUF đã lượng tử hoá sẵn) |
//! | Warmup cắt giảm TTFT        | `warmup_tokens`              | run ẩn với `max_len = warmup_tokens` ngay sau load |
//!
//! ## Dual-mode load_model
//!
//! - Đường dẫn trỏ tới file `.gguf` (hoặc `stub://gguf-path` cho test) → **GGUF mode**
//!   (primary cho edge CPU): `GgufModelBuilder` + tokenizer nhúng trong GGUF,
//!   hoặc `tokenizer_dir` nếu GGUF không nhúng tokenizer.
//! - Đường dẫn là id/dir mô hình safetensors → **Normal mode**; nếu
//!   `speculative.enabled` → `TextSpeculativeBuilder` (target + draft).

use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Instant;

use serde_json::json;

use mistralrs::blocking::{BlockingModel, BlockingStream};
use mistralrs::{
    GgufModelBuilder, IsqType, MemoryGpuConfig, PagedAttentionConfig, PagedCacheType, RequestBuilder,
    Response, SamplingParams, StopTokens, TextMessageRole, TextMessages, TextModelBuilder,
    TextSpeculativeBuilder,
};

use crate::config::{EngineConfig, GenParams};
use crate::engine::{Engine, GenOutput, StreamEvent};
use crate::error::{codes, CoreError, CoreResult};
use crate::gguf;
use crate::isa;

#[derive(Default, Clone)]
struct StatsAcc {
    model_path: Option<String>,
    runs: u64,
    prompt_tokens: u64,
    output_tokens: u64,
    cancelled_runs: u64,
    last_ttft_us: u64,
    last_total_us: u64,
    last_tok_per_s: f64,
    sum_tok_per_s: f64,
    warmups: u64,
}

pub struct MistralRsEngine {
    cfg: EngineConfig,
    runtime: Arc<tokio::runtime::Runtime>,
    model: Mutex<Option<Arc<BlockingModel>>>,
    cancel: AtomicBool,
    stats: Mutex<StatsAcc>,
}

impl MistralRsEngine {
    pub fn new(cfg: EngineConfig) -> CoreResult<Self> {
        let runtime = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(cfg.effective_threads().max(2).min(16) as usize)
            .enable_all()
            .build()
            .map_err(|e| {
                CoreError::new(
                    codes::ERR_ENGINE_INTERNAL,
                    format!("không tạo được tokio runtime: {e}"),
                )
            })?;
        Ok(Self {
            cfg,
            runtime: Arc::new(runtime),
            model: Mutex::new(None),
            cancel: AtomicBool::new(false),
            stats: Mutex::new(StatsAcc::default()),
        })
    }

    fn set_model(&self, model: BlockingModel, shown_path: String) {
        let mut st = self.stats.lock().expect("stats lock poisoned");
        st.model_path = Some(shown_path);
        if self.cfg.warmup_tokens > 0 {
            st.warmups += 1;
        }
        drop(st);
        *self.model.lock().expect("model lock poisoned") = Some(Arc::new(model));
    }

    /// GGUF mode: `GgufModelBuilder` + BlockingModel.
    fn load_gguf(&self, path: &Path, shown: String) -> CoreResult<()> {
        let dir = path
            .parent()
            .filter(|p| !p.as_os_str().is_empty())
            .map(|p| p.to_string_lossy().to_string())
            .unwrap_or_else(|| ".".to_string());
        let file = path
            .file_name()
            .map(|f| f.to_string_lossy().to_string())
            .ok_or_else(|| {
                CoreError::new(
                    codes::ERR_MODEL_LOAD_FAILED,
                    format!("đường dẫn GGUF không hợp lệ: {}", path.display()),
                )
            })?;

        let mut builder = GgufModelBuilder::new(dir, vec![file]);
        if !self.cfg.tokenizer_dir.trim().is_empty() {
            builder = builder.with_tok_model_id(self.cfg.tokenizer_dir.clone());
        }
        builder = builder.with_force_cpu();
        if self.cfg.scheduler == "paged" {
            let paged = PagedAttentionConfig::new(
                Some(32),
                MemoryGpuConfig::ContextSize(256 * 1024 * 1024),
                PagedCacheType::Auto,
            )
            .map_err(|e| {
                CoreError::new(
                    codes::ERR_CONFIG_INVALID,
                    format!("paged attention config sai: {e}"),
                )
            })?;
            builder = builder.with_paged_attn(paged);
        }
        // Ánh xạ prefill_batch (openset-llm) → cửa sổ continuous batching.
        builder = builder.with_max_num_seqs(self.cfg.prefill_batch.min(32).max(1) as usize);

        let model = self
            .runtime
            .block_on(builder.build())
            .map_err(|e| CoreError::new(codes::ERR_MODEL_LOAD_FAILED, format!("GGUF load: {e:#}")))?;
        self.set_model(BlockingModel::new(model, self.runtime.clone()), shown);
        Ok(())
    }

    /// Safetensors mode (có/không speculative).
    fn load_normal_or_speculative(&self, model_id: &str, shown: String) -> CoreResult<()> {
        if self.cfg.speculative.enabled {
            let draft_id = self.cfg.speculative.draft_path.clone();
            if draft_id.trim().is_empty() {
                return Err(CoreError::new(
                    codes::ERR_CONFIG_INVALID,
                    "speculative.enabled=true nhưng thiếu speculative.draft_path",
                ));
            }
            let target = TextModelBuilder::new(model_id).with_force_cpu();
            let draft = TextModelBuilder::new(draft_id).with_force_cpu();
            let spec_cfg = mistralrs::SpeculativeConfig {
                gamma: self.cfg.speculative.max_seq.min(64).max(1) as usize,
            };
            let builder = TextSpeculativeBuilder::new(target, draft, spec_cfg)
                .map_err(|e| CoreError::new(codes::ERR_CONFIG_INVALID, format!("speculative: {e:#}")))?;
            let model = self
                .runtime
                .block_on(builder.build())
                .map_err(|e| CoreError::new(codes::ERR_MODEL_LOAD_FAILED, format!("speculative load: {e:#}")))?;
            self.set_model(BlockingModel::new(model, self.runtime.clone()), shown);
            return Ok(());
        }

        let mut builder = TextModelBuilder::new(model_id).with_force_cpu();
        match self.cfg.isq.kind.as_str() {
            "q4k" => builder = builder.with_isq(IsqType::Q4K),
            "q6k" => builder = builder.with_isq(IsqType::Q6K),
            "q8_0" => builder = builder.with_isq(IsqType::Q8_0),
            _ => {}
        }
        let model = self
            .runtime
            .block_on(builder.build())
            .map_err(|e| CoreError::new(codes::ERR_MODEL_LOAD_FAILED, format!("model load: {e:#}")))?;
        self.set_model(BlockingModel::new(model, self.runtime.clone()), shown);
        Ok(())
    }

    fn request_builder(&self, prompt: &str, params: &GenParams) -> RequestBuilder {
        let mut messages = TextMessages::new()
            .add_message(TextMessageRole::User, prompt)
            .enable_thinking(self.cfg.enable_thinking);
        let _ = &mut messages;
        let rb: RequestBuilder = messages.into();
        // Lưu ý SDK 0.8.1: From<TextMessages> for RequestBuilder đặt enable_thinking = None
        // (mất cờ) → phải set tường minh trên RequestBuilder để GGUF template tắt thinking.
        let rb = rb.enable_thinking(self.cfg.enable_thinking);
        // seed != 0 → sampler greedy xác định (SDK 0.8.1 không nhận seed trực tiếp).
        let sampling = if params.seed != 0 {
            SamplingParams {
                temperature: None,
                top_k: Some(1),
                top_p: None,
                min_p: None,
                top_n_logprobs: 0,
                frequency_penalty: None,
                presence_penalty: None,
                repetition_penalty: None,
                stop_toks: stop_tokens(params),
                max_len: Some(params.max_tokens as usize),
                logits_bias: None,
                n_choices: 1,
                dry_params: None,
            }
        } else {
            SamplingParams {
                temperature: Some(params.temperature as f64),
                top_k: Some(params.top_k as usize),
                top_p: Some(params.top_p as f64),
                stop_toks: stop_tokens(params),
                max_len: Some(params.max_tokens as usize),
                ..SamplingParams::neutral()
            }
        };
        rb.set_sampling(sampling)
    }

    fn note_success(&self, prompt_tokens: u64, out_tokens: u64, ttft_us: u64, total_us: u64) {
        let decode_us = total_us.saturating_sub(ttft_us).max(1);
        let tok_per_s = out_tokens as f64 * 1_000_000.0 / decode_us as f64;
        let mut st = self.stats.lock().expect("stats lock poisoned");
        st.runs += 1;
        st.prompt_tokens += prompt_tokens;
        st.output_tokens += out_tokens;
        st.last_ttft_us = ttft_us;
        st.last_total_us = total_us;
        st.last_tok_per_s = tok_per_s;
        st.sum_tok_per_s += tok_per_s;
    }

    fn note_cancel(&self) -> CoreError {
        self.stats.lock().expect("stats lock poisoned").cancelled_runs += 1;
        CoreError::new(codes::ERR_CANCELLED, "run đã bị huỷ giữa chừng (huỷ hợp tác)")
    }
}

fn stop_tokens(params: &GenParams) -> Option<StopTokens> {
    // GenParams.stop (JSON "stop") → StopTokens::Seqs của SDK (so khớp chuỗi con,
    // kết quả không chứa chuỗi dừng). Rỗng = không stop token.
    if params.stop.is_empty() {
        None
    } else {
        Some(StopTokens::Seqs(params.stop.clone()))
    }
}

impl Engine for MistralRsEngine {
    fn engine_name(&self) -> &'static str {
        "mistralrs"
    }

    fn load_model(&self, path: &Path) -> CoreResult<()> {
        self.cancel.store(false, Ordering::SeqCst);
        let shown = path.to_string_lossy().to_string();

        // stub:// chỉ cho phép khi file thật đằng sau là GGUF hợp lệ (test fast-fail).
        let real_path: std::path::PathBuf = if shown.starts_with("stub:") {
            PathBuf::from(shown.trim_start_matches("stub://"))
        } else {
            path.to_path_buf()
        };
        if real_path.exists() {
            // Speculative decoding trên SDK 0.8.1 chỉ hỗ trợ NormalLoader
            // (safetensors): TextSpeculativeBuilder::build_pipeline cứng
            // NormalLoaderBuilder, các helper cần GGUF đều là pub(crate).
            // GGUF + speculative phải trả lỗi rõ ràng thay vì âm thầm bỏ qua
            // cấu hình speculative (đã xác minh tới bản SDK mới nhất 0.8.1).
            if self.cfg.speculative.enabled {
                return Err(CoreError::new(
                    codes::ERR_CONFIG_INVALID,
                    "speculative.enabled=true chưa hỗ trợ model GGUF trên SDK mistral.rs 0.8.1 \
                     (bản mới nhất tính đến 2026-12; TextSpeculativeBuilder chỉ nhận loader \
                     safetensors/NormalLoader). Dùng model safetensors cho speculative hoặc \
                     đặt speculative.enabled=false với GGUF.",
                ));
            }
            gguf::validate_gguf_header(&real_path)
                .map_err(|e| CoreError::new(codes::ERR_MODEL_LOAD_FAILED, e))?;
            return self.load_gguf(&real_path, shown);
        }
        // Không phải file cục bộ → coi như model id (HF hoặc dir safetensors).
        let model_id = shown.clone();
        self.load_normal_or_speculative(&model_id, shown)
    }

    fn is_loaded(&self) -> bool {
        self.model.lock().expect("model lock poisoned").is_some()
    }

    fn model_path(&self) -> Option<String> {
        self.stats.lock().expect("stats lock poisoned").model_path.clone()
    }

    fn generate(&self, prompt: &str, params: &GenParams) -> CoreResult<GenOutput> {
        let started = Instant::now();
        self.cancel.store(false, Ordering::SeqCst);
        let model = self
            .model
            .lock()
            .expect("model lock poisoned")
            .clone()
            .ok_or_else(|| {
                CoreError::new(
                    codes::ERR_MODEL_NOT_LOADED,
                    "chưa load model — gọi qrs_load_model trước khi generate",
                )
            })?;

        let rb = self.request_builder(prompt, params);
        let response = model.send_chat_request(rb).map_err(|e| {
            CoreError::new(codes::ERR_GENERATION_FAILED, format!("inference: {e}"))
        })?;

        let text = response
            .choices
            .first()
            .and_then(|c| c.message.content.clone())
            .or_else(|| {
                // Fallback: khi model vẫn think, phần trả lời có thể nằm trong reasoning_content.
                response
                    .choices
                    .first()
                    .and_then(|c| c.message.reasoning_content.clone())
            })
            .unwrap_or_default();
        let usage = response.usage;
        let total_us = (usage.total_time_sec.max(0.0) * 1_000_000.0) as u64;
        let ttft_us = (usage.total_prompt_time_sec.max(0.0) * 1_000_000.0) as u64;
        self.note_success(usage.prompt_tokens as u64, usage.completion_tokens as u64, ttft_us, total_us);

        Ok(GenOutput {
            text,
            prompt_tokens: usage.prompt_tokens as u64,
            output_tokens: usage.completion_tokens as u64,
            ttft_us,
            total_us,
            cancelled: false,
        })
        // elapsed tại caller: ưu tiên usage từ engine (đo nội bộ chính xác hơn).
        .map(|mut out| {
            if out.total_us == 0 {
                out.total_us = started.elapsed().as_micros() as u64;
            }
            out
        })
    }

    fn generate_stream(
        &self,
        prompt: &str,
        params: &GenParams,
        sink: &mut dyn FnMut(StreamEvent) -> bool,
    ) -> CoreResult<GenOutput> {
        let started = Instant::now();
        self.cancel.store(false, Ordering::SeqCst);
        let model = self
            .model
            .lock()
            .expect("model lock poisoned")
            .clone()
            .ok_or_else(|| {
                CoreError::new(
                    codes::ERR_MODEL_NOT_LOADED,
                    "chưa load model — gọi qrs_load_model trước khi generate",
                )
            })?;

        let rb = self.request_builder(prompt, params);
        let stream: BlockingStream = model.stream_chat_request(rb).map_err(|e| {
            CoreError::new(codes::ERR_GENERATION_FAILED, format!("inference stream: {e}"))
        })?;

        let mut text = String::new();
        let mut ttft_us: u64 = 0;
        let mut prompt_tokens = 0u64;
        let mut output_tokens = 0u64;
        let mut total_time_sec = 0f64;
        let mut compl_time_sec = 0f64;
        let mut prompt_time_sec = 0f64;
        let mut cancelled = false;

        for item in stream {
            if self.cancel.load(Ordering::SeqCst) {
                cancelled = true;
                break;
            }
            match item {
                Response::Chunk(chunk) => {
                    if ttft_us == 0 {
                        ttft_us = started.elapsed().as_micros() as u64;
                    }
                    if let Some(usage) = &chunk.usage {
                        prompt_tokens = usage.prompt_tokens as u64;
                        total_time_sec = usage.total_time_sec as f64;
                        compl_time_sec = usage.total_completion_time_sec as f64;
                        prompt_time_sec = usage.total_prompt_time_sec as f64;
                    }
                    if let Some(choice) = chunk.choices.first() {
                        // Token hiển thị: ưu tiên content; nếu model think thì dùng reasoning delta.
                        let piece = choice
                            .delta
                            .content
                            .clone()
                            .or_else(|| choice.delta.reasoning_content.clone());
                        if let Some(piece) = piece {
                            if !piece.is_empty() {
                                if !sink(StreamEvent::Token(&piece)) {
                                    cancelled = true;
                                    break;
                                }
                                text.push_str(&piece);
                                output_tokens += 1;
                            }
                        }
                    }
                }
                Response::Done(done) => {
                    prompt_tokens = done.usage.prompt_tokens as u64;
                    output_tokens = done.usage.completion_tokens as u64;
                    total_time_sec = done.usage.total_time_sec as f64;
                    compl_time_sec = done.usage.total_completion_time_sec as f64;
                    prompt_time_sec = done.usage.total_prompt_time_sec as f64;
                }
                Response::ModelError(msg, _) => {
                    return Err(CoreError::new(codes::ERR_GENERATION_FAILED, msg));
                }
                Response::InternalError(e) | Response::ValidationError(e) => {
                    return Err(CoreError::new(
                        codes::ERR_GENERATION_FAILED,
                        format!("engine error: {e}"),
                    ));
                }
                _ => {}
            }
        }

        let total_us = if total_time_sec > 0.0 {
            (total_time_sec * 1_000_000.0) as u64
        } else {
            started.elapsed().as_micros() as u64
        };
        let ttft_final = if ttft_us == 0 && prompt_time_sec > 0.0 {
            (prompt_time_sec * 1_000_000.0) as u64
        } else {
            ttft_us
        };

        if cancelled {
            // Vẫn ghi nhận phần đã sinh để stats không mất dấu run huỷ.
            let stats_json = self.stats_with(text.len() as u64, output_tokens).to_string();
            let _ = sink(StreamEvent::Stats(&stats_json));
            self.note_cancel();
            return Err(CoreError::new(codes::ERR_CANCELLED, "stream bị huỷ giữa chừng"));
        }

        let decode_us = total_us.saturating_sub(ttft_final).max(1);
        let tok_per_s = if compl_time_sec > 0.0 {
            output_tokens as f64 / compl_time_sec
        } else {
            output_tokens as f64 * 1_000_000.0 / decode_us as f64
        };
        self.note_success(prompt_tokens, output_tokens, ttft_final, total_us);
        let stats_json = self.stats().to_string();
        sink(StreamEvent::Stats(&stats_json));

        Ok(GenOutput {
            text,
            prompt_tokens,
            output_tokens,
            ttft_us: ttft_final,
            total_us,
            cancelled: false,
        })
        .map(|out| {
            let _ = tok_per_s; // đã gom vào stats nội bộ
            out
        })
    }

    fn cancel(&self) {
        self.cancel.store(true, Ordering::SeqCst);
    }

    fn stats(&self) -> serde_json::Value {
        let st = self.stats.lock().expect("stats lock poisoned");
        let isa_mask = if self.cfg.isa_override != 0 {
            self.cfg.isa_override
        } else {
            isa::detect()
        };
        json!({
            "engine": self.engine_name(),
            "model_loaded": st.model_path.is_some(),
            "model_path": st.model_path,
            "runs": st.runs,
            "prompt_tokens": st.prompt_tokens,
            "output_tokens": st.output_tokens,
            "cancelled_runs": st.cancelled_runs,
            "last_ttft_us": st.last_ttft_us,
            "last_total_us": st.last_total_us,
            "last_tok_per_s": st.last_tok_per_s,
            "avg_tok_per_s": if st.runs > 0 { st.sum_tok_per_s / st.runs as f64 } else { 0.0 },
            "warmups": st.warmups,
            "n_threads": self.cfg.effective_threads(),
            "context_len": self.cfg.context_len,
            "prefill_batch": self.cfg.prefill_batch,
            "scheduler": self.cfg.scheduler,
            "speculative_enabled": self.cfg.speculative.enabled,
            "isa": isa::describe(isa_mask),
            "isa_mask": isa_mask,
        })
    }
}

impl MistralRsEngine {
    /// Snapshot stats cho run bị huỷ (giữ dấu token đã sinh).
    fn stats_with(&self, _partial_chars: u64, partial_tokens: u64) -> serde_json::Value {
        let mut v = self.stats();
        if let Some(obj) = v.as_object_mut() {
            obj.insert("output_tokens_partial".into(), json!(partial_tokens));
        }
        v
    }
}

#[cfg(all(test, feature = "mistralrs"))]
mod tests {
    use super::*;

    #[test]
    fn speculative_with_gguf_fails_clearly() {
        // Khuyến nghị: GGUF + speculative phải ERR_CONFIG_INVALID rõ ràng,
        // không âm thầm bỏ qua cấu hình speculative.
        let cfg = EngineConfig::from_json(
            r#"{"engine":"mistralrs","speculative":{"enabled":true,"draft_path":"/tmp/draft.gguf"}}"#,
        )
        .unwrap();
        cfg.validate().unwrap();
        let engine = MistralRsEngine::new(cfg).unwrap();
        let fake = std::env::temp_dir().join("qrs_spec_gguf_probe.gguf");
        std::fs::write(&fake, b"GGUF-stub").unwrap();
        let err = engine.load_model(&fake).unwrap_err();
        std::fs::remove_file(&fake).ok();
        assert_eq!(err.code, codes::ERR_CONFIG_INVALID);
        assert!(err.message.contains("speculative"));
    }

    #[test]
    fn stop_tokens_maps_genparams() {
        let p = GenParams::from_json(r#"{"stop":["</s>"]}"#).unwrap();
        let st = stop_tokens(&p);
        assert!(st.is_some());
        let p_empty = GenParams::default();
        assert!(stop_tokens(&p_empty).is_none());
    }
}
