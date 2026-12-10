//! Engine tham chiếu (deterministic) — nền cho CI, unit test và cross-language
//! integration test Java ↔ Rust mà **không cần model thật**.
//!
//! Hành vi:
//! - `load_model`: chấp nhận đường dẫn `stub://...` (bỏ kiểm tra) hoặc file thật
//!   có header GGUF hợp lệ (dùng chung validator với engine thật → test được
//!   fast-fail ở cả hai phía).
//! - Sinh token bằng LCG với seed = `params.seed` hoặc `fnv1a(prompt)` nếu seed = 0
//!   → cùng prompt/seed luôn ra cùng kết quả (để so khớp Java ↔ Rust byte-for-byte).
//! - Giả lập TTFT (`sim.ttft_ms` + prefill batch) và độ trễ từng token
//!   (`sim.token_delay_ms`), có thể huỷ giữa chừng.

use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

use serde_json::json;

use crate::config::{EngineConfig, GenParams};
use crate::engine::{Engine, GenOutput, StreamEvent};
use crate::error::{codes, CoreError, CoreResult};
use crate::gguf;
use crate::isa;

const WORDS: [&str; 32] = [
    "qwen3", "rust", "ffm", "tok", "edge", "core", "infer", "batch", "spec", "draft", "avx",
    "cache", "quant", "prefill", "stream", "java", "arena", "gguf", "thread", "ttft", "token",
    "paged", "isq", "warm", "sched", "cpu", "llm", "gen", "safe", "abi", "chip", "sprint",
];

fn fnv1a(s: &str) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in s.as_bytes() {
        hash ^= *byte as u64;
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

fn find_stop_abs(text: &str, from: usize, stops: &[String]) -> Option<usize> {
    // Vị trí byte tuyệt đối trong `text` của lần xuất hiện ĐẦU TIÊN (theo byte)
    // của bất kỳ chuỗi stop nào, chỉ xét đoạn [from..]. So khớp chuỗi con —
    // cùng semantics với StopTokens::Seqs của mistral.rs.
    let hay = &text[from..];
    stops
        .iter()
        .filter_map(|s| hay.find(s.as_str()))
        .min()
        .map(|rel| from + rel)
}

struct Lcg(u64);

impl Lcg {
    fn new(seed: u64) -> Self {
        Lcg(seed ^ 0x9e37_79b9_7f4a_7c15)
    }

    fn next_u64(&mut self) -> u64 {
        self.0 = self
            .0
            .wrapping_mul(636_4136_2238_4679_3005)
            .wrapping_add(1442_6950_4088_8896_3407);
        self.0
    }

    fn word(&mut self) -> &'static str {
        WORDS[((self.next_u64() >> 33) as usize) % WORDS.len()]
    }
}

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

pub struct ReferenceEngine {
    cfg: EngineConfig,
    state: Mutex<StatsAcc>,
    cancel: AtomicBool,
}

impl ReferenceEngine {
    pub fn new(cfg: EngineConfig) -> Self {
        Self {
            cfg,
            state: Mutex::new(StatsAcc::default()),
            cancel: AtomicBool::new(false),
        }
    }

    fn note_success(&self, prompt_tokens: u64, out_tokens: u64, ttft_us: u64, total_us: u64) {
        let decode_us = total_us.saturating_sub(ttft_us).max(1);
        let tok_per_s = out_tokens as f64 * 1_000_000.0 / decode_us as f64;
        let mut st = self.state.lock().expect("stats lock poisoned");
        st.runs += 1;
        st.prompt_tokens += prompt_tokens;
        st.output_tokens += out_tokens;
        st.last_ttft_us = ttft_us;
        st.last_total_us = total_us;
        st.last_tok_per_s = tok_per_s;
        st.sum_tok_per_s += tok_per_s;
    }

    fn note_cancel(&self) -> CoreError {
        self.state.lock().expect("stats lock poisoned").cancelled_runs += 1;
        CoreError::new(codes::ERR_CANCELLED, "run đã bị huỷ theo yêu cầu")
    }

    fn sleep_interruptible(&self, d: Duration) -> bool {
        let step = Duration::from_millis(2);
        let mut left = d;
        while left > Duration::ZERO {
            if self.cancel.load(Ordering::SeqCst) {
                return false;
            }
            let chunk = left.min(step);
            std::thread::sleep(chunk);
            left -= chunk;
        }
        !self.cancel.load(Ordering::SeqCst)
    }
}

impl Engine for ReferenceEngine {
    fn engine_name(&self) -> &'static str {
        "reference"
    }

    fn load_model(&self, path: &Path) -> CoreResult<()> {
        let shown = path.to_string_lossy().to_string();
        if !shown.starts_with("stub:") {
            // Dùng chung fast-fail GGUF với engine thật.
            gguf::validate_gguf_header(path)
                .map_err(|e| CoreError::new(codes::ERR_MODEL_LOAD_FAILED, e))?;
        }
        let mut st = self.state.lock().expect("stats lock poisoned");
        st.model_path = Some(shown);
        if self.cfg.warmup_tokens > 0 {
            st.warmups += 1;
        }
        self.cancel.store(false, Ordering::SeqCst);
        Ok(())
    }

    fn is_loaded(&self) -> bool {
        self.state.lock().expect("stats lock poisoned").model_path.is_some()
    }

    fn model_path(&self) -> Option<String> {
        self.state.lock().expect("stats lock poisoned").model_path.clone()
    }

    fn generate(&self, prompt: &str, params: &GenParams) -> CoreResult<GenOutput> {
        self.run(prompt, params, None)
    }

    fn generate_stream(
        &self,
        prompt: &str,
        params: &GenParams,
        sink: &mut dyn FnMut(StreamEvent) -> bool,
    ) -> CoreResult<GenOutput> {
        self.run(prompt, params, Some(sink))
    }

    fn cancel(&self) {
        self.cancel.store(true, Ordering::SeqCst);
    }

    fn stats(&self) -> serde_json::Value {
        let st = self.state.lock().expect("stats lock poisoned");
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

impl ReferenceEngine {
    fn run(
        &self,
        prompt: &str,
        params: &GenParams,
        mut sink: Option<&mut dyn FnMut(StreamEvent) -> bool>,
    ) -> CoreResult<GenOutput> {
        let started = Instant::now();
        self.cancel.store(false, Ordering::SeqCst); // reset cờ cho run mới

        if !self.is_loaded() {
            return Err(CoreError::new(
                codes::ERR_MODEL_NOT_LOADED,
                "chưa load model — gọi qrs_load_model trước khi generate",
            ));
        }

        let prompt_tokens = prompt.split_whitespace().filter(|w| !w.is_empty()).count() as u64;
        let seed = if params.seed == 0 { fnv1a(prompt) } else { params.seed };
        let mut rng = Lcg::new(seed);

        // Prefill mô phỏng theo batch lớn (openset-llm): prompt càng dài, TTFT càng lớn.
        let prefill_chunks =
            (prompt_tokens.max(1) as u32).div_ceil(self.cfg.prefill_batch.max(1));
        // Hệ số prefill cố tình = 0 cho tới khi benchmark thật xác định hệ số (DEF-02);
        // giữ công thức để bật hệ số không phải đổi cấu trúc.
        #[allow(clippy::erasing_op)]
        let ttft = Duration::from_millis(
            self.cfg.sim.ttft_ms.saturating_add(prefill_chunks as u64 * 0),
        );
        if !self.sleep_interruptible(ttft) {
            return Err(self.note_cancel());
        }
        let ttft_us = started.elapsed().as_micros() as u64;

        let n = params.max_tokens.min(self.cfg.sim.tokens_per_run) as u64;
        let mut text = String::new();
        if params.echo_prompt && !prompt.is_empty() {
            text.push_str(prompt);
            text.push(' ');
        }
        // Stop sequences chỉ so khớp trên PHẦN SINH (không tính echo prompt) —
        // cùng semantics với mistral.rs: stop áp lên output, không áp lên prompt.
        let gen_start = text.len();
        // Mỗi sự kiện Token là một "delta text" (word + khoảng trắng phân tách)
        // để việc nối token phía Java khớp 100% với text của generate đồng bộ —
        // cùng semantics với chunk thật của mistral.rs.
        let mut chunk = String::new();
        let mut emitted = 0u64;
        for i in 0..n {
            if self.cancel.load(Ordering::SeqCst) {
                return Err(self.note_cancel());
            }
            let token = rng.word();
            chunk.clear();
            chunk.push_str(token);
            if i + 1 < n {
                chunk.push(' ');
            }
            text.push_str(&chunk);
            // Stop sequences: cắt ngay tại vị trí chuỗi dừng đầu tiên; phần delta
            // phát lên sink chỉ gồm phần nằm TRƯỚC chuỗi dừng (chuỗi dừng và phần
            // sau bị loại khỏi output). Sau đó dừng sinh sớm.
            let chunk_start = text.len() - chunk.len();
            if let Some(cut) = find_stop_abs(&text, gen_start, &params.stop) {
                let keep_in_chunk = cut.saturating_sub(chunk_start).min(chunk.len());
                let part = &chunk[..keep_in_chunk];
                if !part.is_empty() {
                    if let Some(s) = sink.as_mut() {
                        if !s(StreamEvent::Token(part)) {
                            return Err(self.note_cancel());
                        }
                    }
                    emitted += 1;
                }
                text.truncate(cut);
                break;
            }
            if let Some(s) = sink.as_mut() {
                if !s(StreamEvent::Token(&chunk)) {
                    return Err(self.note_cancel());
                }
            }
            emitted += 1;
            if i + 1 < n
                && self.cfg.sim.token_delay_ms > 0
                && !self.sleep_interruptible(Duration::from_millis(self.cfg.sim.token_delay_ms))
            {
                return Err(self.note_cancel());
            }
        }

        // Ghi nhận stats TRƯỚC khi phát sự kiện STATS để TTFT/tok-per-s là số run này.
        let total_us = started.elapsed().as_micros() as u64;
        self.note_success(prompt_tokens, emitted, ttft_us, total_us);
        let stats_json = self.stats().to_string();
        if let Some(s) = sink.as_mut() {
            s(StreamEvent::Stats(&stats_json));
        }

        Ok(GenOutput {
            text,
            prompt_tokens,
            output_tokens: emitted,
            ttft_us,
            total_us,
            cancelled: false,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn engine(sim_json: &str) -> ReferenceEngine {
        let cfg = EngineConfig::from_json(sim_json).unwrap();
        cfg.validate().unwrap();
        ReferenceEngine::new(cfg)
    }

    fn params(json: &str) -> GenParams {
        let p = GenParams::from_json(json).unwrap();
        p.validate().unwrap();
        p
    }

    #[test]
    fn generate_without_model_fails() {
        let e = engine("{}");
        let err = e.generate("xin chào", &params("{}")).unwrap_err();
        assert_eq!(err.code, codes::ERR_MODEL_NOT_LOADED);
    }

    #[test]
    fn deterministic_same_seed_same_output() {
        let e = engine(r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":0}}"#);
        e.load_model(Path::new("stub://test")).unwrap();
        let a = e.generate("hello world", &params(r#"{"seed":42,"max_tokens":8}"#)).unwrap();
        let b = e.generate("hello world", &params(r#"{"seed":42,"max_tokens":8}"#)).unwrap();
        assert_eq!(a.text, b.text);
        assert_eq!(a.output_tokens, 8);
    }

    #[test]
    fn stop_sequence_truncates_output_and_counts_tokens() {
        // seed=42, n=8 → "tok core thread safe stream core ffm thread" (golden
        // conformance trong README). Stop "core": dừng tại token thứ 2, output
        // không chứa "core" và các token sau đó.
        let e = engine(r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":0}}"#);
        e.load_model(Path::new("stub://test")).unwrap();
        let out = e
            .generate("hello world", &params(r#"{"seed":42,"max_tokens":8,"stop":["core"]}"#))
            .unwrap();
        assert_eq!(out.text.trim(), "tok");
        assert_eq!(out.output_tokens, 1);
        assert!(!out.text.contains("core"));
    }

    #[test]
    fn stop_sequence_applies_to_stream_and_cuts_partial_delta() {
        let e = engine(r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":0}}"#);
        e.load_model(Path::new("stub://test")).unwrap();
        let mut deltas = Vec::new();
        let out = e
            .generate_stream("hello world", &params(r#"{"seed":42,"max_tokens":8,"stop":["core"]}"#), &mut |ev| {
                match ev {
                    StreamEvent::Token(t) => deltas.push(t.to_string()),
                    StreamEvent::Stats(_) => {}
                }
                true
            })
            .unwrap();
        // Delta cuối chỉ chứa phần trước "core" → nối stream khớp text byte-for-byte.
        let joined: String = deltas.concat();
        assert_eq!(joined, out.text);
        assert_eq!(out.text.trim(), "tok");
        assert!(!deltas.iter().any(|d| d.contains("core")));
    }

    #[test]
    fn stop_sequence_ignores_echo_prompt_part() {
        // echo_prompt=true với stop trùng một từ TRONG prompt: phần echo phải
        // giữ nguyên, stop chỉ áp lên phần sinh.
        let e = engine(r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":0}}"#);
        e.load_model(Path::new("stub://test")).unwrap();
        let out = e
            .generate(
                "core prompt",
                &params(r#"{"seed":42,"max_tokens":8,"stop":["core"],"echo_prompt":true}"#),
            )
            .unwrap();
        assert!(out.text.starts_with("core prompt"));
        assert_eq!(out.output_tokens, 1); // "tok " phát đủ, "core ..." bị cắt
        let gen_part = &out.text["core prompt ".len()..];
        assert!(!gen_part.contains("core"));
    }

    #[test]
    fn find_stop_abs_first_and_multiple() {
        let stops = vec!["b".to_string(), "cd".to_string()];
        assert_eq!(find_stop_abs("a b cde", 0, &stops), Some(2));
        assert_eq!(find_stop_abs("a b cde", 4, &stops), Some(4));
        assert_eq!(find_stop_abs("a b cde", 6, &stops), None);
        assert_eq!(find_stop_abs("abc", 0, &[]), None);
    }

    #[test]
    fn different_seed_different_output_statistically() {
        let e = engine(r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":0}}"#);
        e.load_model(Path::new("stub://test")).unwrap();
        let a = e.generate("hello", &params(r#"{"seed":1,"max_tokens":12}"#)).unwrap();
        let b = e.generate("hello", &params(r#"{"seed":2,"max_tokens":12}"#)).unwrap();
        assert_ne!(a.text, b.text);
    }

    #[test]
    fn gguf_fast_fail_on_bad_magic() {
        let e = engine("{}");
        let bad = std::env::temp_dir().join("qrs_ref_bad.gguf");
        std::fs::write(&bad, b"NOT_GGUF").unwrap();
        let err = e.load_model(&bad).unwrap_err();
        std::fs::remove_file(&bad).ok();
        assert_eq!(err.code, codes::ERR_MODEL_LOAD_FAILED);
    }

    #[test]
    fn stream_emits_tokens_and_stats() {
        let e = engine(r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":0}}"#);
        e.load_model(Path::new("stub://test")).unwrap();
        let mut tokens = 0usize;
        let mut got_stats = false;
        e.generate_stream("đếm token", &params(r#"{"seed":7,"max_tokens":6}"#), &mut |ev| {
            match ev {
                StreamEvent::Token(_) => tokens += 1,
                StreamEvent::Stats(_) => got_stats = true,
            }
            true
        })
        .unwrap();
        assert_eq!(tokens, 6);
        assert!(got_stats);
    }

    #[test]
    fn callback_stop_means_cancelled() {
        let e = engine(r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":0}}"#);
        e.load_model(Path::new("stub://test")).unwrap();
        let mut seen = 0usize;
        let err = e
            .generate_stream("stop", &params(r#"{"seed":7,"max_tokens":20}"#), &mut |_| {
                seen += 1;
                seen < 3 // dừng sau token thứ 3
            })
            .unwrap_err();
        assert_eq!(seen, 3);
        assert_eq!(err.code, codes::ERR_CANCELLED);
        assert_eq!(e.stats()["cancelled_runs"], 1);
    }

    #[test]
    fn cancel_flag_interrupts_long_run() {
        use std::sync::Arc;
        let e = Arc::new(engine(
            r#"{"engine":"reference","sim":{"ttft_ms":0,"token_delay_ms":30}}"#,
        ));
        e.load_model(Path::new("stub://test")).unwrap();
        let worker_engine = Arc::clone(&e);
        let handle = std::thread::spawn(move || {
            worker_engine
                .generate("cancel me", &params(r#"{"seed":3,"max_tokens":20}"#))
                .err()
                .map(|x| x.code)
        });
        std::thread::sleep(Duration::from_millis(30));
        e.cancel();
        let code = handle.join().unwrap().unwrap();
        assert_eq!(code, codes::ERR_CANCELLED);
    }
}
